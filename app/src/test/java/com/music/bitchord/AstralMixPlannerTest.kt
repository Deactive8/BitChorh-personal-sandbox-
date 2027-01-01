package com.music.bitchord

import com.music.bitchord.playback.smart.AstralStyle
import com.music.bitchord.playback.smart.CamelotMatch
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import com.music.bitchord.playback.smart.TransitionStyle
import com.music.bitchord.playback.smart.TransitionTrackInfo
import com.music.bitchord.playback.smart.camelotCode
import com.music.bitchord.playback.smart.camelotMatch
import com.music.bitchord.playback.smart.describeAstralMix
import com.music.bitchord.playback.smart.echoTailSeconds
import com.music.bitchord.playback.smart.planAstralMix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which transition Astral Mix picks for a pair, and where it puts it. */
class AstralMixPlannerTest {

    private val length = 200.0

    private fun analysis(bpm: Double, key: String = "C major") = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        duration = length,
        bpm = bpm,
        beatConfidence = 0.9,
        downbeats = generateSequence(0.0) { it + 240 / bpm }.takeWhile { it < length }.toList(),
        contentEndTime = length,
        key = key,
        keyConfidence = 0.9,
    )

    private fun track(id: String, album: String = "") =
        TransitionTrackInfo(id = id, durationMs = (length * 1000).toLong(), title = id, artist = id, album = album, albumId = album)

    private fun plan(
        from: TrackAnalysis,
        to: TrackAnalysis,
        album: String = "",
        albumSequential: Boolean = true,
    ) = planAstralMix(
        analysis = from,
        nextAnalysis = to,
        currentTrack = track("a", album),
        nextTrack = track("b", album),
        duration = length,
        albumSequential = albumSequential,
    )

    @Test
    fun `an album played in order is left to gapless playback`() {
        val result = plan(analysis(120.0), analysis(120.0), album = "LP")
        assertEquals(AstralStyle.GAPLESS, result.style)
        assertTrue(result.plan.blocked)
    }

    @Test
    fun `the same album shuffled is mixed like any other pair`() {
        val result = plan(analysis(120.0), analysis(120.0), album = "LP", albumSequential = false)
        assertEquals(AstralStyle.BASS_SWAP, result.style)
    }

    @Test
    fun `songs not yet analysed get a short fade`() {
        val result = plan(TrackAnalysis(), TrackAnalysis())
        assertEquals(AstralStyle.SHORT_FADE, result.style)
        assertEquals(length, result.plan.transitionEnd, 1e-9)
        assertEquals(length - 4, result.plan.transitionStart, 1e-9)
    }

    @Test
    fun `close tempos blend eight bars and swap the bass`() {
        val result = plan(analysis(120.0), analysis(122.0, "G major"))
        assertEquals(AstralStyle.BASS_SWAP, result.style)
        assertEquals(TransitionStyle.DJ_BLEND, result.plan.transitionStyle)
        assertTrue(result.plan.bassSwap)
        assertEquals(120.0 / 122.0, result.plan.incomingPlaybackRate, 1e-9)
        assertEquals(184.0, result.plan.transitionStart, 1e-6)
        assertEquals(length, result.plan.transitionEnd, 1e-6)
    }

    @Test
    fun `clashing keys keep the blend to four bars`() {
        val result = plan(analysis(120.0), analysis(120.0, "F♯ major"))
        assertEquals(AstralStyle.BASS_SWAP, result.style)
        assertEquals(8.0, result.plan.transitionEnd - result.plan.transitionStart, 1e-6)
    }

    @Test
    fun `tempos too far to stretch are echoed out with room for the tail`() {
        val result = plan(analysis(120.0), analysis(135.0))
        assertEquals(AstralStyle.ECHO_OUT, result.style)
        assertTrue(result.plan.echoSeconds > 0)
        assertTrue(result.plan.echoWash > 0)
        assertTrue(result.plan.transitionEnd <= length - echoTailSeconds(result.plan.echoSeconds) + 1e-9)
    }

    private fun withVocals(analysis: TrackAnalysis, vocal: Double) = analysis.copy(
        energyCurve = (0 until length.toInt()).map { EnergySample(it.toDouble(), 1.0) },
        vocalActivityMask = List(length.toInt()) { vocal },
    )

    @Test
    fun `an unsung ending is looped when tempos are too far to stretch`() {
        val result = plan(withVocals(analysis(120.0), 0.0), analysis(135.0))
        assertEquals(AstralStyle.LOOP_OUT, result.style)
        assertEquals("one bar", 2.0, result.plan.loopSeconds, 1e-9)
        assertEquals("four times through", 8.0, result.plan.transitionEnd - result.plan.transitionStart, 1e-6)
        assertTrue(result.plan.echoSeconds > 0)
    }

    @Test
    fun `a sung ending is echoed out rather than looped`() {
        val result = plan(withVocals(analysis(120.0), 0.9), analysis(135.0))
        assertEquals(AstralStyle.ECHO_OUT, result.style)
        assertEquals(0.0, result.plan.loopSeconds, 0.0)
    }

    @Test
    fun `measured loudness reaches the plan and blends fade at steady loudness`() {
        val result = plan(analysis(120.0).copy(loudnessLufs = -14.0), analysis(120.0).copy(loudnessLufs = -9.0))
        assertEquals(5.0, result.plan.loudnessDeltaDb!!, 1e-9)
        assertTrue(result.plan.constantPower)
        assertTrue(result.plan.peakCeiling)
    }

    @Test
    fun `tempos very far apart are cut`() {
        val result = plan(analysis(90.0), analysis(125.0))
        assertEquals(AstralStyle.CLEAN_CUT, result.style)
    }

    @Test
    fun `keys are read onto the Camelot wheel`() {
        assertEquals(8 to 'B', camelotCode("C major"))
        assertEquals(8 to 'A', camelotCode("A minor"))
        assertEquals(11 to 'A', camelotCode("F♯ minor"))
        assertEquals(CamelotMatch.ADJACENT, camelotMatch("C major", "G major"))
        assertEquals(CamelotMatch.RELATIVE, camelotMatch("C major", "A minor"))
        assertEquals(CamelotMatch.CLASH, camelotMatch("C major", "F♯ major"))
        assertEquals(CamelotMatch.UNKNOWN, camelotMatch("", "C major"))
    }

    @Test
    fun `stats count down to a bass swap and say how it is mixed`() {
        val result = plan(analysis(120.0), analysis(122.0, "G major"))
        assertEquals(
            "Astral Mix · bass swap in 34 s · 8 bars · next at 0.984× · neighbouring key · next turned down 2.1 dB",
            describeAstralMix(result.plan, inSeconds = 33.2, levelGapDb = 2.14),
        )
    }

    @Test
    fun `stats follow a running bass swap`() {
        val result = plan(analysis(120.0), analysis(120.0))
        assertEquals(
            "Astral Mix · bass swap now · bass changes over in 4 s",
            describeAstralMix(result.plan, progress = 0.25, spanSeconds = 16.0),
        )
        assertEquals(
            "Astral Mix · bass swap now · bass is now the next song's",
            describeAstralMix(result.plan, progress = 0.75, spanSeconds = 16.0),
        )
    }

    @Test
    fun `stats say why nothing is mixed`() {
        val gapless = plan(analysis(120.0), analysis(120.0), album = "LP")
        assertEquals("Astral Mix · gapless · same album, nothing to mix", describeAstralMix(gapless.plan))
        val cut = plan(analysis(90.0), analysis(125.0))
        assertEquals("Astral Mix · clean cut now · tempos too far apart", describeAstralMix(cut.plan, levelGapDb = 3.0))
    }

    @Test
    fun `stats leave another mixer's plan alone`() {
        assertNull(describeAstralMix(TransitionPlan(reason = "dj-blend")))
    }
}
