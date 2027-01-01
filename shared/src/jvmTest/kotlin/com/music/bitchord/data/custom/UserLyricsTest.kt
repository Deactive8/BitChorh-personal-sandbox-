package com.music.bitchord.data.custom

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserLyricsTest {

    private fun words(raw: String) = UserLyrics.parse(raw).orEmpty().filter { it.text.isNotEmpty() }

    @Test
    fun `line timed LRC is read`() {
        val lines = words("[ar:Me]\n[00:01.50]first\n[00:04.00]second")
        assertEquals(listOf(1_500L to "first", 4_000L to "second"), lines.map { it.timeMs to it.text })
    }

    @Test
    fun `hand written stamps without hundredths are accepted`() {
        val lines = words("[0:01]first\n[00:04.5]second\n[01:02:25]third")
        assertEquals(listOf(1_000L, 4_500L, 62_250L), lines.map { it.timeMs })
    }

    @Test
    fun `a positive offset shows lines sooner, words included`() {
        val line = words("[offset:+500]\n[00:02.00]<00:02.00>one <00:03.00>two<00:04.00>").single()
        assertEquals(1_500L, line.timeMs)
        assertEquals(listOf(1_500L, 2_500L), line.words.map { it.startMs })
        assertEquals(3_500L, line.words.last().endMs)
    }

    @Test
    fun `words without timing are refused`() {
        assertNull(UserLyrics.parse("just some words\nand some more"))
        assertNull(UserLyrics.parse("[ar:Me]\n[ti:Song]"))
        assertNull(UserLyrics.parse(""))
    }

    @Test
    fun `TTML is recognised`() {
        val ttml = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
            <p begin="00:01.000" end="00:03.000">hello there</p>
            </div></body></tt>"""
        val lines = assertNotNull(UserLyrics.parse(ttml))
        assertTrue(lines.any { it.text == "hello there" && it.timeMs == 1_000L })
    }

    @Test
    fun `a UTF-16 file from a desktop editor decodes`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "[00:01.00]héllo".toByteArray(Charsets.UTF_16LE)
        assertEquals("héllo", words(UserLyrics.decode(bytes)).single().text)
    }
}
