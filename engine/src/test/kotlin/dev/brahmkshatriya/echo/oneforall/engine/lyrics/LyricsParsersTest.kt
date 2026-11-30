package dev.brahmkshatriya.echo.oneforall.engine.lyrics

import dev.brahmkshatriya.echo.common.models.Lyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsParsersTest {

    @Test
    fun parsesStandardLrcIntoTimedItems() {
        val raw = """
            [ti:Test Song]
            [00:12.50] First line
            [00:15.00] Second line
            [00:20.250] Third line
        """.trimIndent()
        val parsed = LyricsParsers.parseLrc(raw)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.list.size)
        assertEquals("First line", parsed.list[0].text)
        assertEquals(12_500L, parsed.list[0].startTime)
        assertEquals(15_000L, parsed.list[0].endTime)
        assertEquals(20_250L, parsed.list[2].startTime)
    }

    @Test
    fun parsesTtmlIntoTimedItems() {
        val ttml = """
            <tt><body><div>
              <p begin="00:01.500" end="00:04.000"><span>Hello</span> <span>world</span></p>
              <p begin="5.2" end="8.0">Next line</p>
            </div></body></tt>
        """.trimIndent()
        val parsed = LyricsParsers.parseTtml(ttml)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.list.size)
        assertEquals("Hello world", parsed.list[0].text)
        assertEquals(1_500L, parsed.list[0].startTime)
        assertEquals(4_000L, parsed.list[0].endTime)
        assertEquals(5_200L, parsed.list[1].startTime)
    }

    @Test
    fun cleansTitleAndHtmlBlocks() {
        assertEquals("Instant Crush", LyricsParsers.cleanTitle("Instant Crush (feat. Julian Casablancas)"))
        val text = LyricsParsers.htmlBlockToText("Line 1<br/>Line 2 &amp; More")
        assertTrue(text.contains("Line 1\nLine 2 & More"))
    }
}
