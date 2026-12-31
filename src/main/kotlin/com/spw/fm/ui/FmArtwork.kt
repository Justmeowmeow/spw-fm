package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

internal data class FmArtwork(val image: ImageBitmap)

/**
 * 异步非阻塞内存 LRU 原图封面缓存（最多 12 张，不落盘，超过 2048px 的异常巨图等比限幅）。
 * - 缓存命中 O(1) 同步返回（[peek]），切歌首帧无占位闪烁。
 * - 按 trackId 对并发 [load] / [prefetch] 去重，避免重复拉取与解码。
 * - 解码并发受信号量限制，绝不阻塞异步 IO 或缓存命中。
 */
internal class FmArtworkLoader(
    private val coverProvider: (String) -> CompletionStage<ByteArray?>,
    private val decodeExecutor: ExecutorService? = null
) {
    constructor(syncCoverProvider: (String) -> ByteArray?) : this(
        coverProvider = { id -> CompletableFuture.completedFuture(syncCoverProvider(id)) }
    )

    private val cache = object : LinkedHashMap<String, FmArtwork?>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FmArtwork?>): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<FmArtwork?>>()
    private val decodeSemaphore = Semaphore(MAX_CONCURRENT_DECODES)
    private val generation = AtomicLong(0L)

    fun peek(trackId: String): FmArtwork? {
        if (trackId.isBlank()) return null
        return synchronized(cache) { cache[trackId] }
    }

    fun isCached(trackId: String): Boolean {
        if (trackId.isBlank()) return false
        return synchronized(cache) { cache.containsKey(trackId) }
    }

    suspend fun load(trackId: String): FmArtwork? {
        if (trackId.isBlank()) return null
        synchronized(cache) {
            if (cache.containsKey(trackId)) return cache[trackId]
        }
        val deferred = fetchOrJoin(trackId)
        return withTimeoutOrNull(COVER_FETCH_TIMEOUT_MS) {
            deferred.await()
        }
    }

    fun prefetch(trackId: String) {
        if (trackId.isBlank() || isCached(trackId) || inFlight.containsKey(trackId)) return
        fetchOrJoin(trackId)
    }

    private fun fetchOrJoin(trackId: String): CompletableDeferred<FmArtwork?> {
        inFlight[trackId]?.let { return it }
        val created = CompletableDeferred<FmArtwork?>()
        val existing = inFlight.putIfAbsent(trackId, created)
        if (existing != null) return existing

        val gen = generation.get()
        // 二次检查避免刚放入 inFlight 时已被另一线程完成写入
        synchronized(cache) {
            if (cache.containsKey(trackId)) {
                val hit = cache[trackId]
                inFlight.remove(trackId, created)
                created.complete(hit)
                return created
            }
        }

        val stage = try {
            coverProvider(trackId)
        } catch (error: Exception) {
            FmLog.warnOnce("fm-artwork-invoke", "发起封面读取失败，回退占位图", error)
            inFlight.remove(trackId, created)
            created.complete(null)
            return created
        }

        stage.whenComplete { bytes, error ->
            if (generation.get() != gen) {
                inFlight.remove(trackId, created)
                created.cancel()
                return@whenComplete
            }
            if (error != null) {
                FmLog.warnOnce("fm-artwork-fetch", "读取音乐封面失败，回退占位图", error)
                inFlight.remove(trackId, created)
                created.complete(null)
                return@whenComplete
            }
            if (bytes == null || bytes.isEmpty()) {
                synchronized(cache) {
                    if (generation.get() == gen) cache[trackId] = null
                }
                inFlight.remove(trackId, created)
                created.complete(null)
                return@whenComplete
            }

            val executor = decodeExecutor ?: ForkJoinPool.commonPool()
            try {
                executor.execute {
                    var decoded: FmArtwork? = null
                    var cacheResult = false
                    try {
                        if (generation.get() != gen) {
                            created.cancel()
                            return@execute
                        }
                        decodeSemaphore.acquire()
                        try {
                            decoded = decodeFmArtwork(bytes)
                            cacheResult = true
                        } finally {
                            decodeSemaphore.release()
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (decodeErr: Exception) {
                        FmLog.warnOnce("fm-artwork-decode", "解码音乐封面失败，回退占位图", decodeErr)
                        cacheResult = true
                    } finally {
                        if (cacheResult && generation.get() == gen) {
                            synchronized(cache) {
                                if (generation.get() == gen) cache[trackId] = decoded
                            }
                        }
                        inFlight.remove(trackId, created)
                        created.complete(decoded)
                    }
                }
            } catch (_: RejectedExecutionException) {
                inFlight.remove(trackId, created)
                created.complete(null)
            }
        }

        return created
    }

    fun clear() {
        generation.incrementAndGet()
        val pending = inFlight.values.toList()
        inFlight.clear()
        pending.forEach { it.cancel() }
        synchronized(cache) {
            cache.clear()
        }
    }

    companion object {
        const val MAX_CACHE_ENTRIES = 12
        const val MAX_ORIGINAL_PX = 2048
        const val MAX_CONCURRENT_DECODES = 2
        const val COVER_FETCH_TIMEOUT_MS = 8_000L
    }
}

internal fun decodeFmArtwork(bytes: ByteArray): FmArtwork {
    SkiaImage.makeFromEncoded(bytes).use { source ->
        val srcW = source.width
        val srcH = source.height
        val maxSide = maxOf(srcW, srcH)
        if (srcW > 0 && srcH > 0 && maxSide <= FmArtworkLoader.MAX_ORIGINAL_PX) {
            return FmArtwork(source.toComposeImageBitmap())
        }
        val scale = FmArtworkLoader.MAX_ORIGINAL_PX.toFloat() / maxSide.coerceAtLeast(1).toFloat()
        val dstW = (srcW * scale).toInt().coerceAtLeast(1)
        val dstH = (srcH * scale).toInt().coerceAtLeast(1)
        Surface.makeRasterN32Premul(dstW, dstH).use { surface ->
            surface.canvas.drawImageRect(
                source,
                Rect.makeWH(srcW.toFloat(), srcH.toFloat()),
                Rect.makeWH(dstW.toFloat(), dstH.toFloat()),
                SamplingMode.LINEAR,
                null,
                true
            )
            // ImageBitmap 持有快照，不随 surface 一起关闭
            return FmArtwork(surface.makeImageSnapshot().toComposeImageBitmap())
        }
    }
}

@Composable
internal fun FmCoverArtwork(
    trackId: String?,
    loader: FmArtworkLoader?,
    palette: FmPalette,
    size: Dp = 192.dp,
    modifier: Modifier = Modifier
) {
    var artwork by remember(trackId, loader) {
        mutableStateOf(if (!trackId.isNullOrBlank()) loader?.peek(trackId) else null)
    }
    LaunchedEffect(trackId, loader) {
        if (!trackId.isNullOrBlank() && loader != null && !loader.isCached(trackId)) {
            artwork = loader.load(trackId)
        }
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(16.dp))
            .background(palette.elevatedBg),
        contentAlignment = Alignment.Center
    ) {
        val current = artwork
        if (current == null) {
            FmRadioIcon(
                size = size * 0.34f,
                color = palette.textMuted,
                strokeWidthFactor = 1.5f / 24f
            )
        } else {
            Image(
                bitmap = current.image,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }
    }
}
