package com.music.bitchord.data.custom

import com.music.bitchord.data.lyrics.LrcLib
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.TtmlLyrics
import com.music.bitchord.data.lyrics.withBackgroundVocals

/**
 * Lyrics the listener brought themselves: LRC (line- or word-timed) or TTML,
 * from a file or pasted in.
 */
object UserLyrics {

    /** Far above any real lyric file; stops a wrong pick being read into memory. */
    const val MAX_BYTES = 2 * 1024 * 1024

    /** Desktop editors save UTF-16 often enough to matter; the BOM says which. */
    fun decode(bytes: ByteArray): String {
        fun startsWith(vararg mark: Int) =
            bytes.size >= mark.size && mark.indices.all { bytes[it] == mark[it].toByte() }
        return when {
            startsWith(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            startsWith(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            startsWith(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> String(bytes, Charsets.UTF_8)
        }
    }

    /** The timed lines in [raw], or null when it has no timing to follow. */
    fun parse(raw: String): List<LyricLine>? {
        val text = raw.removePrefix("\uFEFF").trim()
        val lines = if (text.startsWith("<?xml") || text.startsWith("<tt")) {
            TtmlLyrics.parse(text)
        } else {
            parseLrc(text)
        }
        val timed = lines.any { it.text.isNotBlank() } && lines.any { it.timeMs > 0L }
        return if (timed) lines.withBackgroundVocals() else null
    }

    private fun parseLrc(text: String): List<LyricLine> {
        // Hand-written files leave the hundredths off or give one digit, which
        // the parser for the online sources doesn't accept.
        val stamped = LOOSE_STAMP.replace(text) { match ->
            val (minutes, seconds, fraction) = match.destructured
            val padded = when (fraction.length) {
                0 -> "00"
                1 -> "${fraction}0"
                else -> fraction
            }
            "[$minutes:${seconds.padStart(2, '0')}.$padded]"
        }
        val lines = LrcLib.parseLrc(stamped)
        // `[offset:+500]` shows every line that much sooner.
        val offset = OFFSET.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return if (offset == 0L) lines else lines.map { it.shifted(-offset) }
    }

    private fun LyricLine.shifted(by: Long): LyricLine = copy(
        timeMs = (timeMs + by).coerceAtLeast(0L),
        words = words.map { word ->
            word.copy(
                startMs = (word.startMs + by).coerceAtLeast(0L),
                endMs = (word.endMs + by).coerceAtLeast(0L),
                syllables = word.syllables.map {
                    it.copy(
                        startMs = (it.startMs + by).coerceAtLeast(0L),
                        endMs = (it.endMs + by).coerceAtLeast(0L),
                    )
                },
            )
        },
        sungUntilMs = sungUntilMs?.let { (it + by).coerceAtLeast(0L) },
        background = background?.shifted(by),
    )

    private val LOOSE_STAMP = Regex("""\[(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET = Regex("""(?im)^\s*\[offset:\s*([+-]?\d+)\s*]""")
}
