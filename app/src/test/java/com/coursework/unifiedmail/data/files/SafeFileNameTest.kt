package com.coursework.unifiedmail.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafeFileNameTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `ordinary names pass through unchanged`() {
        assertEquals("report.pdf", safeFileName("report.pdf"))
        assertEquals("Résumé 2026 (final).docx", safeFileName("Résumé 2026 (final).docx"))
    }

    @Test fun `parent traversal is reduced to the last segment`() {
        assertEquals("evil.xml", safeFileName("../../shared_prefs/evil.xml"))
        assertEquals("evil.db", safeFileName("..\\..\\databases\\evil.db"))
        assertEquals("passwd", safeFileName("/etc/passwd"))
    }

    @Test fun `dot-only and empty names fall back`() {
        assertEquals("attachment", safeFileName(".."))
        assertEquals("attachment", safeFileName("."))
        assertEquals("attachment", safeFileName("../"))
        assertEquals("attachment", safeFileName("   "))
        assertEquals("attachment", safeFileName(null))
        assertEquals("x", safeFileName("", fallback = "x"))
    }

    @Test fun `leading dots are stripped so no hidden files`() {
        assertEquals("bashrc", safeFileName(".bashrc"))
        assertEquals("hidden.txt", safeFileName("...hidden.txt"))
    }

    @Test fun `control and reserved characters are replaced`() {
        assertEquals("a_b_c.txt", safeFileName("a\u0000b\nc.txt"))
        assertEquals("what_ _now_.txt", safeFileName("what? \"now\".txt"))
    }

    @Test fun `overlong names are truncated keeping the extension`() {
        val result = safeFileName("a".repeat(500) + ".pdf")
        assertTrue(result.endsWith(".pdf"))
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 200)
    }

    @Test fun `truncation never splits a multi-byte character`() {
        val result = safeFileName("😀".repeat(100) + ".png")
        assertTrue(result.endsWith(".png"))
        assertFalse(result.contains('�'))
        assertEquals(0, result.removeSuffix(".png").length % 2) // whole surrogate pairs only
    }

    @Test fun `childFileWithin accepts a plain child`() {
        val dir = tmp.newFolder("cache")
        assertEquals(File(dir, "a.txt"), childFileWithin(dir, "a.txt"))
    }

    @Test fun `childFileWithin rejects anything escaping the directory`() {
        val dir = tmp.newFolder("cache2")
        assertThrows(IllegalArgumentException::class.java) { childFileWithin(dir, "../escape.txt") }
        assertThrows(IllegalArgumentException::class.java) { childFileWithin(dir, "sub/nested.txt") }
    }
}
