package cn.trumpcard.jarvis.minilinux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class OutputLimiterTest {

    @Test
    fun `passes through chunks within 256KB limit`() {
        val limiter = OutputLimiter(maxBytes = 1024)
        assertEquals("hello ", limiter.consume("hello "))
        assertEquals("world", limiter.consume("world"))
        assertFalse(limiter.isTruncated())
    }

    @Test
    fun `truncates cleanly at limit and suppresses subsequent chunks`() {
        val limiter = OutputLimiter(maxBytes = 10)
        val first = limiter.consume("123456")
        assertEquals("123456", first)
        assertFalse(limiter.isTruncated())

        val second = limiter.consume("7890ABCDEF")
        assertEquals("7890" + OutputLimiter.TRUNCATION_NOTICE, second)
        assertTrue(limiter.isTruncated())

        assertNull(limiter.consume("more data"))
    }

    @Test
    fun `does not split multi-byte UTF-8 characters when truncating`() {
        // Each Chinese character is 3 bytes in UTF-8.
        val limiter = OutputLimiter(maxBytes = 5)
        val result = limiter.consume("你好世界")!!
        assertTrue(result.startsWith("你"))
        assertFalse(result.contains("\uFFFD"))
        assertTrue(result.endsWith(OutputLimiter.TRUNCATION_NOTICE))
        val prefixBytes = result.removeSuffix(OutputLimiter.TRUNCATION_NOTICE).toByteArray(StandardCharsets.UTF_8)
        assertTrue(prefixBytes.size <= 5)
    }

    @Test
    fun `default limit matches 256 KB`() {
        val limiter = OutputLimiter()
        val exact = "a".repeat(256 * 1024)
        assertEquals(exact, limiter.consume(exact))
        assertFalse(limiter.isTruncated())

        assertEquals(OutputLimiter.TRUNCATION_NOTICE, limiter.consume("overflow"))
        assertTrue(limiter.isTruncated())
    }
}
