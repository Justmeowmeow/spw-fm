package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtworkLoaderTest {
    private fun pngBytes(width: Int, height: Int, rgb: Int): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color(rgb)
        g.fillRect(0, 0, width, height)
        g.dispose()
        return ByteArrayOutputStream().use { baos ->
            ImageIO.write(img, "png", baos)
            baos.toByteArray()
        }
    }

    @Test
    fun `peek returns cached image immediately and caches null covers without refetch`() = runBlocking {
        val calls = AtomicInteger(0)
        val smallPng = pngBytes(96, 96, 0x3366CC)
        val loader = FmArtworkLoader { id ->
            calls.incrementAndGet()
            when (id) {
                "ok" -> smallPng
                "missing" -> null
                else -> null
            }
        }

        assertNull(loader.peek("ok"))
        assertFalse(loader.isCached("ok"))

        val first = assertNotNull(loader.load("ok"))
        assertEquals(96, first.image.width)
        assertEquals(96, first.image.height)
        assertEquals(1, calls.get())
        assertTrue(loader.isCached("ok"))
        assertNotNull(loader.peek("ok"))

        // Second load hits cache synchronously without provider call
        assertNotNull(loader.load("ok"))
        assertEquals(1, calls.get())

        // Empty/missing cover is cached as null
        assertNull(loader.load("missing"))
        assertEquals(2, calls.get())
        assertTrue(loader.isCached("missing"))
        assertNull(loader.load("missing"))
        assertEquals(2, calls.get())
    }

    @Test
    fun `concurrent load and prefetch deduplicate to single provider call`() = runBlocking {
        val calls = AtomicInteger(0)
        val future = CompletableFuture<ByteArray?>()
        val loader = FmArtworkLoader(coverProvider = {
            calls.incrementAndGet()
            future
        })

        loader.prefetch("dup")
        val d1 = async { loader.load("dup") }
        val d2 = async { loader.load("dup") }

        future.complete(pngBytes(128, 128, 0x44AA55))
        val r1 = d1.await()
        val r2 = d2.await()
        assertNotNull(r1)
        assertNotNull(r2)
        assertEquals(1, calls.get())
    }

    @Test
    fun `slow fetch on trackA does not block fast fetch on trackB or peek`(): Unit = runBlocking {
        val slowFuture = CompletableFuture<ByteArray?>()
        val fastPng = pngBytes(100, 100, 0xDD4444)
        val exec = Executors.newFixedThreadPool(2)
        try {
            val loader = FmArtworkLoader(
                coverProvider = { id ->
                    if (id == "slow") slowFuture else CompletableFuture.completedFuture(fastPng)
                },
                decodeExecutor = exec
            )

            loader.prefetch("slow")
            val b = assertNotNull(loader.load("fast"))
            assertEquals(100, b.image.width)
            assertNotNull(loader.peek("fast"))

            slowFuture.complete(fastPng)
            assertNotNull(loader.load("slow"))
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun `decodeFmArtwork keeps original resolution and caps oversized images`() {
        val original = decodeFmArtwork(pngBytes(600, 400, 0x112233))
        assertEquals(600, original.image.width)
        assertEquals(400, original.image.height)

        val oversized = decodeFmArtwork(pngBytes(2400, 1200, 0x445566))
        assertEquals(FmArtworkLoader.MAX_ORIGINAL_PX, oversized.image.width)
        assertEquals(1024, oversized.image.height)
    }
}
