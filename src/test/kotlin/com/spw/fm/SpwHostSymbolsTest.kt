package com.spw.fm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SpwHostSymbolsTest {
    private class ExactHost {
        fun title(): String = "ok"
        fun album(): String = "other"
    }

    private class UniqueHost {
        fun renamed(): String = "fallback"
        fun index(): Int = 7
    }

    private class EmptyHost

    @Test
    fun `readGetter matches exact name first`() {
        val method = SpwHostSymbols.readGetter(ExactHost::class.java, "title", String::class.java)
        assertEquals("title", method.name)
        assertEquals("ok", method.invoke(ExactHost()))
    }

    @Test
    fun `readGetter falls back to unique return type when unambiguous`() {
        val method = SpwHostSymbols.readGetter(UniqueHost::class.java, "oldName", String::class.java)
        assertEquals("renamed", method.name)
        assertEquals("fallback", method.invoke(UniqueHost()))
    }

    @Test
    fun `readGetter throws when zero or ambiguous candidates exist`() {
        assertFailsWith<NoSuchMethodException> {
            SpwHostSymbols.readGetter(EmptyHost::class.java, "missing", String::class.java)
        }
        assertFailsWith<NoSuchMethodException> {
            SpwHostSymbols.readGetter(ExactHost::class.java, "renamed", String::class.java)
        }
    }
}
