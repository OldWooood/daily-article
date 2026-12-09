package com.deatrg.dailyarticle.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Http 纯逻辑回归：字符集解码（短文学 GBK 靠它）、重试延迟、gzip 兜底。 */
class HttpTest {

    @Test
    fun decodeUsesHeaderCharset() {
        val text = "中文测试段落"
        val bytes = text.toByteArray(charset("GBK"))
        assertEquals(text, Http.decodeBytes(bytes, "text/html; charset=GBK"))
        assertEquals(text, Http.decodeBytes(bytes, """text/html; charset="GBK""""))
    }

    @Test
    fun decodeFallsBackToMetaCharset() {
        val head = """<html><head><meta http-equiv="Content-Type" content="text/html; charset=GB2312"></head><body>"""
        val bytes = head.toByteArray(Charsets.ISO_8859_1) + "中文".toByteArray(charset("GBK"))
        val decoded = Http.decodeBytes(bytes, "text/html")
        assertTrue(decoded.contains("中文"))
    }

    @Test
    fun decodeUnknownCharsetFallsBackToUtf8() {
        val bytes = "abc".toByteArray(Charsets.UTF_8)
        assertEquals("abc", Http.decodeBytes(bytes, "text/html; charset=NO-SUCH-CHARSET"))
    }

    @Test
    fun charsetOfExtractsValues() {
        assertEquals("UTF-8", Http.charsetOf("text/html; charset=UTF-8"))
        assertEquals("GBK", Http.charsetOf("text/html;CHARSET=GBK"))
        assertEquals(null, Http.charsetOf("text/html"))
        assertEquals(null, Http.charsetOf(null))
    }

    @Test
    fun retryDelayRespectsHeaderAndCaps() {
        assertEquals(300L, Http.retryDelayMs(null))
        assertEquals(300L, Http.retryDelayMs("abc"))
        assertEquals(300L, Http.retryDelayMs("-5"))
        assertEquals(2000L, Http.retryDelayMs("2"))
        assertEquals(3000L, Http.retryDelayMs("100"))
    }

    @Test
    fun gunzipRoundTripsAndPassesPlainThrough() {
        val plain = "hello gzip world".toByteArray(Charsets.UTF_8)
        val compressed = ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { it.write(plain) }
            out.toByteArray()
        }
        assertEquals("hello gzip world", String(Http.gunzipIfNeeded(compressed), Charsets.UTF_8))
        assertTrue(plain.contentEquals(Http.gunzipIfNeeded(plain)))
    }
}
