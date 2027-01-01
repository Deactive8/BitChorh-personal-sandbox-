package com.music.bitchord

import com.music.bitchord.playback.TransitionFilterProcessor
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.smart.Loudness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** The audio stages Astral Mix adds: the loop, the true-peak ceiling and the loudness meter. */
class AstralMixDspTest {

    private val rate = 1_000
    private val block = AudioBlock(channelCount = 1, capacityFrames = 100)

    private fun processor() = TransitionFilterProcessor().apply { configure(rate, 1) }

    /** Feeds [input] through in 100-frame blocks, stamping each with its track time. */
    private fun run(input: FloatArray, filter: TransitionFilterProcessor, ceiling: Boolean = false): FloatArray {
        val out = FloatArray(input.size)
        var at = 0
        while (at < input.size) {
            val frames = minOf(100, input.size - at)
            input.copyInto(block.samples, 0, at, at + frames)
            block.setFrameCount(frames)
            filter.blockTrackUs = at * 1_000_000L / rate
            if (ceiling) filter.finish(block) else filter.process(block)
            block.samples.copyInto(out, at, 0, frames)
            at += frames
        }
        return out
    }

    @Test
    fun `a loop starts on its bar line and repeats what follows`() {
        val filter = processor()
        // A 250 ms loop on a grid anchored at 0.1 s; every sample says where it came from.
        filter.setLoop(seconds = 0.25f, anchorUs = 100_000)
        val input = FloatArray(1_000) { it.toFloat() }
        val out = run(input, filter)
        assertEquals("untouched before and through the first pass", 340f, out[340], 0f)
        // Past the 10 ms seam, the second and third passes replay frames 100..349.
        assertEquals(150f, out[400], 0f)
        assertEquals(150f, out[650], 0f)
    }

    @Test
    fun `a loop set late waits for the next bar line`() {
        val filter = processor()
        filter.setLoop(seconds = 0.25f, anchorUs = -100_000)
        val out = run(FloatArray(1_000) { it.toFloat() }, filter)
        // The next line after 0 is at 150 ms, so the replay begins at frame 400.
        assertEquals(399f, out[399], 0f)
        assertEquals(170f, out[420], 0f)
    }

    @Test
    fun `the ceiling catches a peak that falls between samples`() {
        val filter = processor()
        filter.setTrim(gain = 1f, ceiling = true)
        // A quarter-rate sine at 45 degrees: samples reach 0.707, the wave reaches 1.0.
        val input = FloatArray(1_000) { sin(PI / 2 * it + PI / 4).toFloat() }
        val loudest = run(input, filter, ceiling = true).drop(200).maxOf { abs(it) }
        assertTrue("turned down though no sample was over: $loudest", loudest < 0.66f)
        assertTrue("but not crushed: $loudest", loudest > 0.6f)
    }

    @Test
    fun `an idle final stage leaves every sample untouched`() {
        val input = FloatArray(500) { (it % 7) / 7f - 0.4f }
        val out = run(input, processor(), ceiling = true)
        assertTrue(input.indices.all { input[it] == out[it] })
    }

    @Test
    fun `a full-scale 997 Hz tone measures the standard -3 LUFS`() {
        val rate = 48_000.0
        val tone = FloatArray(96_000) { sin(2 * PI * 997 * it / rate).toFloat() }
        assertEquals(-3.01, Loudness.integratedLufs(tone, rate)!!, 0.1)
        assertNull(Loudness.integratedLufs(FloatArray(96_000), rate))
    }
}
