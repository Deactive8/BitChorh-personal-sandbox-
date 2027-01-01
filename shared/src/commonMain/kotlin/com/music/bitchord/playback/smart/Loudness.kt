package com.music.bitchord.playback.smart

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * Integrated loudness after ITU-R BS.1770: the K-weighting filter pair, 400 ms
 * blocks overlapping by three quarters, and the absolute and relative gates.
 *
 * Fed the analyzer's mono downmix, so the figure runs a few LU under a stereo
 * meter's. Astral Mix only ever compares one song's with another's, both
 * measured this way.
 */
object Loudness {

    private const val BLOCK_SECONDS = 0.4
    private const val STEPS_PER_BLOCK = 4
    private const val ABSOLUTE_GATE = -70.0
    private const val RELATIVE_GATE = -10.0

    /** Null for silence, or for audio shorter than one block. */
    fun integratedLufs(samples: FloatArray, sampleRate: Double): Double? {
        if (sampleRate <= 0) return null
        val step = (sampleRate * BLOCK_SECONDS / STEPS_PER_BLOCK).toInt()
        if (step <= 0 || samples.size < step * STEPS_PER_BLOCK) return null
        val shelf = shelf(sampleRate)
        val highPass = highPass(sampleRate)
        val steps = DoubleArray(samples.size / step)
        for (i in steps.indices) {
            var sum = 0.0
            for (n in i * step until (i + 1) * step) {
                val y = highPass.process(shelf.process(samples[n].toDouble()))
                sum += y * y
            }
            steps[i] = sum / step
        }
        val blocks = DoubleArray(steps.size - STEPS_PER_BLOCK + 1) { i ->
            (0 until STEPS_PER_BLOCK).sumOf { steps[i + it] } / STEPS_PER_BLOCK
        }
        val audible = blocks.filter { it > 0 && lufs(it) > ABSOLUTE_GATE }
        if (audible.isEmpty()) return null
        val gate = lufs(audible.average()) + RELATIVE_GATE
        val counted = audible.filter { lufs(it) > gate }
        return if (counted.isEmpty()) null else lufs(counted.average())
    }

    private fun lufs(meanSquare: Double): Double = -0.691 + 10 * log10(meanSquare)

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    /** The head's high shelf, +4 dB above about 1.7 kHz, at any sample rate. */
    private fun shelf(rate: Double): Biquad {
        val k = tan(PI * 1681.974450955533 / rate)
        val q = 0.7071752369554196
        val high = 10.0.pow(3.999843853973347 / 20)
        val band = high.pow(0.4996667741545416)
        val a0 = 1 + k / q + k * k
        return Biquad(
            (high + band * k / q + k * k) / a0,
            2 * (k * k - high) / a0,
            (high - band * k / q + k * k) / a0,
            2 * (k * k - 1) / a0,
            (1 - k / q + k * k) / a0,
        )
    }

    /** The second stage: a high-pass at about 38 Hz. */
    private fun highPass(rate: Double): Biquad {
        val k = tan(PI * 38.13547087602444 / rate)
        val q = 0.5003270373238773
        val a0 = 1 + k / q + k * k
        return Biquad(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }
}
