package com.music.bitchord.playback

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.FloatAudioProcessor
import com.music.bitchord.playback.audio.PcmBoundary
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.tan

/**
 * The filter a track rides through a Automix transition: a low-pass that can
 * close over the outgoing track, and a high-pass that can lift the low end out
 * of one side of a blend.
 *
 * ## The filter
 *
 * A topology-preserving (trapezoidal-integrator) state-variable filter, two
 * second-order sections cascaded to a 24 dB/octave Butterworth response.
 */
@UnstableApi
class TransitionFilterProcessor : BaseAudioProcessor() {

    @Volatile
    private var targetLowPassHz: Float = OPEN_HZ

    @Volatile
    private var targetHighPassHz: Float = OFF_HZ

    private var channelCount = 0
    private var sampleRate = 0

    private var currentLowPassHz = OPEN_HZ
    private var currentHighPassHz = OFF_HZ

    /** Two integrator states per second-order section, per channel. */
    private var lowState = FloatArray(0)
    private var highState = FloatArray(0)

    private val lowA1 = FloatArray(STAGES)
    private val lowA2 = FloatArray(STAGES)
    private val lowA3 = FloatArray(STAGES)
    private val highA1 = FloatArray(STAGES)
    private val highA2 = FloatArray(STAGES)
    private val highA3 = FloatArray(STAGES)
    private val highK = FloatArray(STAGES)

    /** Whether the integrators hold anything since they were last cleared. */
    private var filterStateDirty = false

    /**
     * How far ahead of the speaker this filter is running, in media
     * microseconds; written by the sink, 0 when it has nothing to say.
     *
     * The filter runs where audio is *written*, not where it is heard, and on a
     * float route the output buffer behind it holds about four seconds — Media3
     * sizes it for 8x playback once the AudioTrack is doing the speed. A cutoff
     * set now is therefore heard seconds from now, while a fader set now is
     * heard at once. [CrossfadeController] reads this to aim each filter at the
     * point in the blend its audio will actually be played.
     */
    @Volatile
    var leadUs: Long = 0L

    /**
     * This sink's side of the Automix loop mix. Carried here, on the processor
     * that already trades roles with its player at every handoff, so the
     * controller reaches the right sink by the same route as the filters.
     */
    val loop = com.music.bitchord.playback.loopmix.LoopMixPort()

    // ---- Echo out ------------------------------------------------------------
    //
    // A feedback delay after the filters, for Advanced Automix's echo out: the
    // outgoing track's last beat keeps repeating, darker and thinner each
    // time, after its dry signal is gone. Everything here is idle — not one
    // sample touched — until [setEcho] engages it, and the ring is only ever
    // allocated at the size a transition actually asks for.

    /** Written by the controller; read once per block on the audio thread. */
    @Volatile private var echoEngaged = false
    @Volatile private var echoTargetSend = 0f
    @Volatile private var echoTargetDry = 1f
    @Volatile private var echoSeconds = 0f

    /** Bumped for every new echo; the audio thread clears its ring when it sees a new one. */
    @Volatile private var echoGeneration = 0

    /** A ring allocated off the audio thread, waiting to be adopted by it. */
    @Volatile private var pendingEchoRing: FloatArray? = null

    /** The format as last configured, readable from the controller's thread for sizing the ring. */
    @Volatile private var echoFormatRate = 0
    @Volatile private var echoFormatChannels = 0

    private var echoRing = FloatArray(0)
    private var echoSeenGeneration = 0
    private var echoDelayFrames = 0
    private var echoPosition = 0
    private var echoSend = 0f
    private var echoDry = 1f
    private var echoLow = FloatArray(0)
    private var echoHigh = FloatArray(0)
    private var echoLowCoefficient = 0f
    private var echoHighCoefficient = 0f

    /** How much reverb is sent alongside the echo, 0..1; only Astral Mix asks for any. */
    @Volatile private var echoWash = 0f

    /** A reverb allocated off the audio thread, waiting to be adopted by it. */
    @Volatile private var pendingReverb: WashReverb? = null
    private var reverb: WashReverb? = null

    // ---- Loop (Astral Mix) ----------------------------------------------------

    /** The track time of the block about to be processed, set by the sink; [NO_TIME] if unknown. */
    var blockTrackUs: Long = NO_TIME

    @Volatile private var loopEngaged = false
    @Volatile private var loopSeconds = 0f
    @Volatile private var loopAnchorUs = 0L
    @Volatile private var loopGeneration = 0
    @Volatile private var pendingLoopBuffer: FloatArray? = null

    private var loopBuffer = FloatArray(0)
    private var loopSeenGeneration = 0
    private var loopFrames = 0
    private var loopFade = 0

    /** Frames since the loop began recording; -1 while waiting for its bar line. */
    private var loopPosition = -1L

    /**
     * Repeats [seconds] of this track, starting on the first whole multiple of
     * [seconds] from [anchorUs] that hasn't been processed yet, so the loop
     * sits on the bar grid however far ahead of the speaker the sink has run.
     * Zero seconds ends it.
     */
    fun setLoop(seconds: Float, anchorUs: Long) {
        if (seconds <= 0f) {
            loopEngaged = false
            return
        }
        if (loopEngaged && seconds == loopSeconds && anchorUs == loopAnchorUs) return
        val rate = echoFormatRate
        if (rate <= 0) return
        val length = seconds.coerceAtMost(MAX_LOOP_SECONDS)
        val needed = (((length + LOOP_FADE_SECONDS) * rate).toInt() + 2) * echoFormatChannels
        if (needed > loopBuffer.size) pendingLoopBuffer = FloatArray(needed)
        loopSeconds = length
        loopAnchorUs = anchorUs
        loopGeneration++
        loopEngaged = true
    }

    // ---- Level and ceiling (Astral Mix) ----------------------------------------

    @Volatile private var trimGain = 1f
    @Volatile private var ceilingOn = false
    private val peakStage = TruePeakStage()
    private var trimNow = 1f

    /** A level for this side of a blend, and whether to hold its true peaks under -1 dB. */
    fun setTrim(gain: Float, ceiling: Boolean) {
        trimGain = gain.coerceIn(MIN_TRIM_GAIN, 1f)
        ceilingOn = ceiling
    }

    /** The last stage of the chain, after loudness normalization has had its say. */
    fun finish(block: AudioBlock) {
        val channels = channelCount
        if (block.frameCount == 0 || channels < 1 || sampleRate <= 0) return
        val target = trimGain
        val limiting = ceilingOn
        if (!limiting) peakStage.reset()
        if (!limiting && target == 1f && trimNow > 1f - TRIM_SETTLED) {
            trimNow = 1f
            return
        }
        val glideBy = onePole(TRIM_GLIDE_HZ, sampleRate)
        if (limiting) peakStage.configure(sampleRate, channels)
        val samples = block.samples
        for (frame in 0 until block.frameCount) {
            trimNow += (target - trimNow) * glideBy
            val base = frame * channels
            for (c in 0 until channels) samples[base + c] *= trimNow
            if (limiting) peakStage.process(samples, base)
        }
    }

    /**
     * Aims the filter. [lowPassHz] at or above [OPEN_HZ] and [highPassHz] at or
     * below [OFF_HZ] mean "not filtering", which is the state this returns to
     * between transitions.
     */
    fun setCutoffs(lowPassHz: Float, highPassHz: Float) {
        targetLowPassHz = lowPassHz.coerceIn(MIN_HZ, OPEN_HZ)
        targetHighPassHz = highPassHz.coerceIn(OFF_HZ, MAX_HIGH_PASS_HZ)
    }

    /** Parks both filters. Glided, not snapped. */
    fun open() = setCutoffs(OPEN_HZ, OFF_HZ)

    /** Whether the feedback delay is currently adding wet signal. */
    val isEchoing: Boolean get() = echoEngaged

    val isFiltering: Boolean
        get() = targetLowPassHz < OPEN_HZ || targetHighPassHz > OFF_HZ ||
            currentLowPassHz < OPEN_HZ - SETTLED_HZ || currentHighPassHz > OFF_HZ + SETTLED_HZ

    /**
     * Engages the echo out, or moves it: [delaySeconds] between repeats, [send]
     * how much of the signal is fed into the delay, [dry] how much of it is
     * passed through. Both glide across the next block rather than stepping.
     *
     * A new [delaySeconds] starts a new echo. The ring for it is allocated
     * here, on the caller's thread, and only when the one already held is too
     * small — so the audio thread never allocates, and a phone that never
     * hears an echo out never holds one.
     */
    fun setEcho(delaySeconds: Float, send: Float, dry: Float, wash: Float = 0f) {
        echoWash = wash.coerceIn(0f, 1f)
        if (delaySeconds != echoSeconds || !echoEngaged) {
            if (echoWash > 0f && echoFormatRate > 0) pendingReverb = WashReverb(echoFormatRate)
            val frames = (delaySeconds.coerceIn(0f, MAX_ECHO_SECONDS) * echoFormatRate).toInt()
            val needed = frames * echoFormatChannels
            if (needed > echoRing.size) pendingEchoRing = FloatArray(needed)
            echoSeconds = delaySeconds
            echoGeneration++
        }
        echoTargetSend = send.coerceIn(0f, 1f)
        echoTargetDry = dry.coerceIn(0f, 1f)
        echoEngaged = true
    }

    /**
     * Drops the echo and puts the dry signal back. For the end of a
     * transition, when the track it belonged to is gone or going: a tail
     * still ringing is cut, not faded.
     */
    fun parkEcho() {
        echoEngaged = false
        echoTargetSend = 0f
        echoTargetDry = 1f
        echoWash = 0f
        loopEngaged = false
        trimGain = 1f
        ceilingOn = false
    }

    /**
     * Configures the Float32 DSP engine for [sampleRate] and [channelCount].
     */
    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        val requiredSize = channelCount * STAGES * 2
        if (lowState.size != requiredSize) {
            lowState = FloatArray(requiredSize)
            highState = FloatArray(requiredSize)
        }
        currentLowPassHz = targetLowPassHz
        currentHighPassHz = targetHighPassHz
        if (echoLow.size != channelCount) {
            echoLow = FloatArray(channelCount)
            echoHigh = FloatArray(channelCount)
        }
        echoLowCoefficient = onePole(ECHO_LOW_PASS_HZ, sampleRate)
        echoHighCoefficient = onePole(ECHO_HIGH_PASS_HZ, sampleRate)
        // A new format invalidates the ring's length in frames.
        echoFormatRate = sampleRate
        echoFormatChannels = channelCount
        echoSeenGeneration = echoGeneration - 1
        loopSeenGeneration = loopGeneration - 1
    }

    /**
     * Processes interleaved Float32 audio samples in [block] in-place.
     * Preserves dynamic headroom without clamping to [-1.0f, +1.0f].
     */
    fun process(block: AudioBlock) {
        val frameCount = block.frameCount
        if (frameCount == 0 || channelCount < 1 || sampleRate <= 0) return
        if (loopEngaged) loop(block, frameCount)
        filter(block, frameCount)
        if (echoEngaged) echo(block, frameCount)
    }

    private fun filter(block: AudioBlock, frameCount: Int) {
        val targetLow = targetLowPassHz
        val targetHigh = targetHighPassHz
        val parked = targetLow >= OPEN_HZ && targetHigh <= OFF_HZ &&
            currentLowPassHz >= OPEN_HZ - SETTLED_HZ && currentHighPassHz <= OFF_HZ + SETTLED_HZ
        if (parked) {
            clearStateIfNeeded()
            return
        }
        filterStateDirty = true

        var remaining = frameCount
        var frameOffset = 0
        while (remaining > 0) {
            val subBlock = min(remaining, GLIDE_FRAMES)
            currentLowPassHz = glide(currentLowPassHz, targetLow)
            currentHighPassHz = glide(currentHighPassHz, targetHigh)
            val lowOn = currentLowPassHz < OPEN_HZ - SETTLED_HZ
            val highOn = currentHighPassHz > OFF_HZ + SETTLED_HZ
            if (lowOn) updateLowCoefficients()
            if (highOn) updateHighCoefficients()

            for (f in 0 until subBlock) {
                val baseIdx = (frameOffset + f) * channelCount
                for (channel in 0 until channelCount) {
                    var sample = block.samples[baseIdx + channel]
                    if (lowOn) sample = lowPass(channel, sample)
                    if (highOn) sample = highPass(channel, sample)
                    // Headroom preserved: no clamping to [-1.0f, +1.0f]
                    block.samples[baseIdx + channel] = sample
                }
            }
            frameOffset += subBlock
            remaining -= subBlock
        }
    }

    /**
     * 16-bit PCM only.
     */
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount < 1) {
            Log.w(
                TAG,
                "Transition filtering inactive: encoding=${inputAudioFormat.encoding} " +
                    "channels=${inputAudioFormat.channelCount} is not 16-bit PCM",
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun onFlush() {
        lowState.fill(0f)
        highState.fill(0f)
        currentLowPassHz = targetLowPassHz
        currentHighPassHz = targetHighPassHz
        // Whatever the ring holds is from before the seek; start it clean.
        echoSeenGeneration = echoGeneration - 1
        loopSeenGeneration = loopGeneration - 1
        peakStage.reset()
    }

    override fun onReset() {
        parkEcho()
        echoSeenGeneration = echoGeneration - 1
        targetLowPassHz = OPEN_HZ
        targetHighPassHz = OFF_HZ
        lowState = FloatArray(0)
        highState = FloatArray(0)
        channelCount = 0
        sampleRate = 0
    }

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        val bytesPerFrame = BYTES_PER_SAMPLE * channelCount
        if (bytesPerFrame == 0) return
        val frameCount = inputBuffer.remaining() / bytesPerFrame
        if (frameCount == 0) return
        val outputBuffer = replaceOutputBuffer(frameCount * bytesPerFrame)

        val targetLow = targetLowPassHz
        val targetHigh = targetHighPassHz
        val parked = targetLow >= OPEN_HZ && targetHigh <= OFF_HZ &&
            currentLowPassHz >= OPEN_HZ - SETTLED_HZ && currentHighPassHz <= OFF_HZ + SETTLED_HZ
        if (parked) {
            clearStateIfNeeded()
            outputBuffer.put(inputBuffer)
            outputBuffer.flip()
            return
        }
        filterStateDirty = true

        inputBuffer.order(ByteOrder.nativeOrder())
        outputBuffer.order(ByteOrder.nativeOrder())

        val invScale = 1.0f / 32768.0f
        var remaining = frameCount
        while (remaining > 0) {
            val subBlock = min(remaining, GLIDE_FRAMES)
            currentLowPassHz = glide(currentLowPassHz, targetLow)
            currentHighPassHz = glide(currentHighPassHz, targetHigh)
            val lowOn = currentLowPassHz < OPEN_HZ - SETTLED_HZ
            val highOn = currentHighPassHz > OFF_HZ + SETTLED_HZ
            if (lowOn) updateLowCoefficients()
            if (highOn) updateHighCoefficients()

            repeat(subBlock) {
                for (channel in 0 until channelCount) {
                    var sample = inputBuffer.short.toFloat() * invScale
                    if (lowOn) sample = lowPass(channel, sample)
                    if (highOn) sample = highPass(channel, sample)
                    outputBuffer.putShort(PcmBoundary.clamp16FromFloat(sample))
                }
            }
            remaining -= subBlock
        }
        outputBuffer.flip()
    }

    /**
     * Forgets the integrators once the filter parks.
     *
     * Parking skips the filter without running it, so whatever the integrators
     * held when the last transition ended would otherwise sit there until the
     * next one — minutes later — and be the first thing that transition's
     * filter output: a step of stale signal at the head of the blend, heard as
     * a click. Zeroed state is a filter at rest, which is what an unused one is.
     */
    private fun clearStateIfNeeded() {
        if (!filterStateDirty) return
        lowState.fill(0f)
        highState.fill(0f)
        filterStateDirty = false
    }

    // ---- Loop ----------------------------------------------------------------

    /**
     * Records one loop's worth, plus a few milliseconds more, then plays the
     * recording round: at each seam the audio that followed the loop fades
     * into its start, so the repeat doesn't click.
     */
    private fun loop(block: AudioBlock, frameCount: Int) {
        val channels = channelCount
        if (loopSeenGeneration != loopGeneration) {
            loopSeenGeneration = loopGeneration
            pendingLoopBuffer?.let {
                loopBuffer = it
                pendingLoopBuffer = null
            }
            loopFrames = (loopSeconds * sampleRate).roundToInt()
            loopFade = (LOOP_FADE_SECONDS * sampleRate).toInt().coerceAtMost(loopFrames)
            if ((loopFrames + loopFade) * channels > loopBuffer.size) loopFrames = 0
            loopPosition = -1L
        }
        val length = loopFrames
        if (length <= 0) return
        var first = 0
        if (loopPosition < 0) {
            val now = blockTrackUs
            if (now != NO_TIME) {
                val lengthUs = loopSeconds * 1_000_000.0
                val bars = ceil((now - loopAnchorUs) / lengthUs).coerceAtLeast(0.0)
                val startUs = loopAnchorUs + bars * lengthUs
                val offset = ((startUs - now) * sampleRate / 1_000_000.0).roundToLong()
                if (offset >= frameCount) return
                first = offset.coerceAtLeast(0L).toInt()
            }
            loopPosition = 0
        }
        val samples = block.samples
        val buffer = loopBuffer
        var position = loopPosition
        for (frame in first until frameCount) {
            val base = frame * channels
            if (position < length + loopFade) {
                val at = position.toInt() * channels
                for (c in 0 until channels) buffer[at + c] = samples[base + c]
            }
            if (position >= length) {
                val into = ((position - length) % length).toInt()
                for (c in 0 until channels) {
                    var value = buffer[into * channels + c]
                    if (into < loopFade) {
                        val mix = into.toFloat() / loopFade
                        value = buffer[(length + into) * channels + c] * (1f - mix) + value * mix
                    }
                    samples[base + c] = value
                }
            }
            position++
        }
        loopPosition = position
    }

    // ---- Echo ----------------------------------------------------------------

    /**
     * Runs the echo over [block] in place: the input goes out at [echoDry] and
     * into the ring at [echoSend], and what comes back round is added at
     * [ECHO_WET] and fed in again at [ECHO_FEEDBACK] through a one-pole
     * low-pass and high-pass. Those two are what make each repeat darker and
     * thinner than the last — a tape echo, not a copy machine — and keep the
     * low end from piling up in the loop.
     *
     * One read, one write and two one-pole filters per sample, with the send
     * and dry gains ramped linearly across the block so a 30ms control tick is
     * never heard as a step.
     */
    private fun echo(block: AudioBlock, frameCount: Int) {
        if (echoSeenGeneration != echoGeneration) startEcho()
        val channels = channelCount
        val delay = echoDelayFrames
        val ring = echoRing
        val samples = block.samples
        val targetSend = echoTargetSend
        val targetDry = echoTargetDry
        val sendStep = (targetSend - echoSend) / frameCount
        val dryStep = (targetDry - echoDry) / frameCount
        var send = echoSend
        var dry = echoDry
        if (delay <= 0) {
            // No ring to run: honour the dry gain alone, so the track still leaves.
            for (f in 0 until frameCount) {
                dry += dryStep
                val base = f * channels
                for (c in 0 until channels) samples[base + c] *= dry
            }
            echoSend = targetSend
            echoDry = targetDry
            return
        }
        val lowCoefficient = echoLowCoefficient
        val highCoefficient = echoHighCoefficient
        val low = echoLow
        val high = echoHigh
        var position = echoPosition
        val wash = echoWash
        val room = if (wash > 0f) reverb?.takeIf { it.sampleRate == sampleRate } else null
        for (f in 0 until frameCount) {
            send += sendStep
            dry += dryStep
            val base = f * channels
            val ringBase = position * channels
            var wet = 0f
            if (room != null) {
                var mono = 0f
                for (c in 0 until channels) mono += samples[base + c]
                wet = room.process(mono / channels * send) * wash
            }
            for (c in 0 until channels) {
                val input = samples[base + c]
                val delayed = ring[ringBase + c]
                val darker = low[c] + lowCoefficient * (delayed - low[c])
                low[c] = darker
                val rumble = high[c] + highCoefficient * (darker - high[c])
                high[c] = rumble
                ring[ringBase + c] = input * send + (darker - rumble) * ECHO_FEEDBACK
                samples[base + c] = input * dry + delayed * ECHO_WET + wet
            }
            if (++position == delay) position = 0
        }
        echoPosition = position
        echoSend = targetSend
        echoDry = targetDry
    }

    /** A new echo, on the audio thread: adopt any ring waiting for it and clear what it will use. */
    private fun startEcho() {
        echoSeenGeneration = echoGeneration
        pendingEchoRing?.let {
            echoRing = it
            pendingEchoRing = null
        }
        pendingReverb?.let {
            reverb = it
            pendingReverb = null
        }
        reverb?.clear()
        val channels = channelCount.coerceAtLeast(1)
        echoDelayFrames = (echoSeconds * sampleRate).toInt().coerceIn(0, echoRing.size / channels)
        echoRing.fill(0f, 0, echoDelayFrames * channels)
        echoLow.fill(0f)
        echoHigh.fill(0f)
        echoPosition = 0
        echoSend = 0f
        echoDry = 1f
    }

    // ---- Filter ------------------------------------------------------------

    private fun glide(current: Float, target: Float): Float {
        val from = ln(current.coerceAtLeast(MIN_HZ))
        val to = ln(target.coerceAtLeast(MIN_HZ))
        return exp(from + (to - from) * GLIDE_RATE)
    }

    private fun usableCutoff(hz: Float): Float =
        hz.coerceIn(MIN_HZ, sampleRate * MAX_CUTOFF_FRACTION)

    private fun updateLowCoefficients() {
        if (sampleRate <= 0) return
        val g = tan(Math.PI * usableCutoff(currentLowPassHz) / sampleRate).toFloat()
        for (stage in 0 until STAGES) {
            val k = 1f / BUTTERWORTH_Q[stage]
            val a1 = 1f / (1f + g * (g + k))
            lowA1[stage] = a1
            lowA2[stage] = g * a1
            lowA3[stage] = g * (g * a1)
        }
    }

    private fun updateHighCoefficients() {
        if (sampleRate <= 0) return
        val g = tan(Math.PI * usableCutoff(currentHighPassHz) / sampleRate).toFloat()
        for (stage in 0 until STAGES) {
            val k = 1f / BUTTERWORTH_Q[stage]
            val a1 = 1f / (1f + g * (g + k))
            highA1[stage] = a1
            highA2[stage] = g * a1
            highA3[stage] = g * (g * a1)
            highK[stage] = k
        }
    }

    private fun lowPass(channel: Int, input: Float): Float {
        var value = input
        for (stage in 0 until STAGES) {
            val i = (channel * STAGES + stage) * 2
            val ic1 = lowState[i]
            val ic2 = lowState[i + 1]
            val v3 = value - ic2
            val v1 = lowA1[stage] * ic1 + lowA2[stage] * v3
            val v2 = ic2 + lowA2[stage] * ic1 + lowA3[stage] * v3
            lowState[i] = 2f * v1 - ic1
            lowState[i + 1] = 2f * v2 - ic2
            value = v2
        }
        return value
    }

    private fun highPass(channel: Int, input: Float): Float {
        var value = input
        for (stage in 0 until STAGES) {
            val i = (channel * STAGES + stage) * 2
            val ic1 = highState[i]
            val ic2 = highState[i + 1]
            val v3 = value - ic2
            val v1 = highA1[stage] * ic1 + highA2[stage] * v3
            val v2 = ic2 + highA2[stage] * ic1 + highA3[stage] * v3
            highState[i] = 2f * v1 - ic1
            highState[i + 1] = 2f * v2 - ic2
            value -= highK[stage] * v1 + v2
        }
        return value
    }

    companion object {
        private const val TAG = "BitChordTransitionFilter"

        /** [blockTrackUs] when the sink can't say where the block sits. */
        const val NO_TIME = Long.MIN_VALUE + 1

        /** A bar at the slowest tempo worth looping. */
        private const val MAX_LOOP_SECONDS = 4f
        private const val LOOP_FADE_SECONDS = 0.01f

        private const val MIN_TRIM_GAIN = 0.5f
        private const val TRIM_SETTLED = 1e-4f

        /** About a 40 ms glide, so a level change is never heard as a step. */
        private const val TRIM_GLIDE_HZ = 4f

        /** A low-pass at or above this is doing nothing audible, so it counts as off. */
        const val OPEN_HZ = 20_000f

        /** A high-pass at or below this is doing nothing audible, so it counts as off. */
        const val OFF_HZ = 20f

        /** Nothing musical wants the low end lifted above this, and a typo shouldn't be able to. */
        const val MAX_HIGH_PASS_HZ = 2_000f

        private const val MIN_HZ = 10f
        private const val BYTES_PER_SAMPLE = 2

        /** Two cascaded second-order sections: 24 dB/octave, the usual DJ-filter slope. */
        private const val STAGES = 2

        /** Section Qs for a maximally flat (Butterworth) fourth-order response. */
        private val BUTTERWORTH_Q = floatArrayOf(0.54120f, 1.30656f)

        /** Frames between coefficient updates. ~1.5 ms at 44.1 kHz. */
        private const val GLIDE_FRAMES = 64

        /** Per-sub-block glide fraction. ~30 ms time constant, just under one fade tick. */
        private const val GLIDE_RATE = 0.05f

        /** How close to a parked value counts as parked, so a glide terminates. */
        private const val SETTLED_HZ = 1f

        /** Keeps `tan` away from its pole at Nyquist. */
        private const val MAX_CUTOFF_FRACTION = 0.45f

        /**
         * Echo feedback: each repeat at 40% of the one before, so
         * [com.music.bitchord.playback.smart.ECHO_REPEATS] of them take it to
         * about -40 dB — the tail the planner reserves room for. Kept short on
         * purpose: a long run of repeats over the incoming song was heard as
         * the outgoing one glitching.
         */
        private const val ECHO_FEEDBACK = 0.4f

        /** How loud the repeats come back against the dry signal they echo. */
        private const val ECHO_WET = 0.5f

        /** Corners of the loop's one-pole filters: each repeat loses air above and rumble below. */
        private const val ECHO_LOW_PASS_HZ = 3_500f
        private const val ECHO_HIGH_PASS_HZ = 250f

        /** Mirrors [com.music.bitchord.playback.smart.MAX_ECHO_SECONDS]; bounds the ring. */
        private const val MAX_ECHO_SECONDS = 1f

        /** The coefficient of a one-pole smoother with its corner at [hz]. */
        private fun onePole(hz: Float, sampleRate: Int): Float =
            if (sampleRate <= 0) 0f else (1.0 - exp(-2.0 * Math.PI * hz / sampleRate)).toFloat()
    }
}

/**
 * A limiter that looks between the samples: each gap is filled in at three
 * points by a windowed-sinc interpolator, so a peak the converter would
 * reconstruct above -1 dB is turned down even when no sample reaches it. The
 * audio runs six frames late while it is on.
 */
private class TruePeakStage {
    private var channels = 0
    private var history = FloatArray(0)
    private var at = 0
    private var primed = false
    private var reduction = 1f
    private var release = 1f

    fun configure(sampleRate: Int, channelCount: Int) {
        release = (1.0 - exp(-1.0 / (RELEASE_SECONDS * sampleRate))).toFloat()
        if (channelCount != channels) {
            channels = channelCount
            history = FloatArray(channelCount * TAPS)
            reset()
        }
    }

    fun reset() {
        primed = false
        reduction = 1f
        at = 0
    }

    fun process(samples: FloatArray, base: Int) {
        if (!primed) {
            for (c in 0 until channels) history.fill(samples[base + c], c * TAPS, (c + 1) * TAPS)
            primed = true
        }
        var peak = 0f
        for (c in 0 until channels) {
            val row = c * TAPS
            history[row + at] = samples[base + c]
            // Oldest first: at + 1 is the oldest sample held.
            val here = history[row + (at + 1 + CENTRE) % TAPS]
            val next = history[row + (at + 2 + CENTRE) % TAPS]
            peak = max(peak, max(abs(here), abs(next)))
            for (phase in PHASES) {
                var value = 0f
                for (k in 0 until TAPS) value += phase[k] * history[row + (at + 1 + k) % TAPS]
                peak = max(peak, abs(value))
            }
        }
        val wanted = if (peak > CEILING) CEILING / peak else 1f
        reduction = if (wanted < reduction) wanted else reduction + (wanted - reduction) * release
        for (c in 0 until channels) {
            samples[base + c] = history[c * TAPS + (at + 1 + CENTRE) % TAPS] * reduction
        }
        at = (at + 1) % TAPS
    }

    private companion object {
        const val TAPS = 12
        const val CENTRE = 5

        /** -1 dB. */
        const val CEILING = 0.891f
        const val RELEASE_SECONDS = 0.08

        val PHASES = listOf(0.25, 0.5, 0.75).map { t ->
            val raw = DoubleArray(TAPS) { k ->
                val x = CENTRE + t - k
                sin(PI * x) / (PI * x) * (0.5 + 0.5 * cos(PI * x / (TAPS / 2)))
            }
            val sum = raw.sum()
            FloatArray(TAPS) { (raw[it] / sum).toFloat() }
        }
    }
}

/**
 * A small mono reverb for the tail of an echo out: four damped comb filters
 * side by side, then two all-pass filters to smear their repeats together. It
 * rings for under a second, inside the room the planner leaves for the echo.
 */
private class WashReverb(val sampleRate: Int) {
    private val combs = COMB_SECONDS.map { FloatArray((it * sampleRate).toInt().coerceAtLeast(1)) }.toTypedArray()
    private val passes = PASS_SECONDS.map { FloatArray((it * sampleRate).toInt().coerceAtLeast(1)) }.toTypedArray()
    private val combAt = IntArray(combs.size)
    private val passAt = IntArray(passes.size)
    private val damped = FloatArray(combs.size)

    fun clear() {
        combs.forEach { it.fill(0f) }
        passes.forEach { it.fill(0f) }
        damped.fill(0f)
        combAt.fill(0)
        passAt.fill(0)
    }

    fun process(input: Float): Float {
        var out = 0f
        for (i in combs.indices) {
            val line = combs[i]
            val at = combAt[i]
            val delayed = line[at]
            damped[i] = delayed + DAMPING * (damped[i] - delayed)
            line[at] = input + damped[i] * FEEDBACK
            combAt[i] = if (at + 1 == line.size) 0 else at + 1
            out += delayed
        }
        out *= LEVEL
        for (i in passes.indices) {
            val line = passes[i]
            val at = passAt[i]
            val delayed = line[at]
            val fed = out + delayed * PASS_GAIN
            line[at] = fed
            passAt[i] = if (at + 1 == line.size) 0 else at + 1
            out = delayed - fed * PASS_GAIN
        }
        return out
    }

    private companion object {
        val COMB_SECONDS = listOf(0.0297f, 0.0371f, 0.0411f, 0.0437f)
        val PASS_SECONDS = listOf(0.0050f, 0.0017f)
        const val FEEDBACK = 0.72f
        const val DAMPING = 0.35f
        const val PASS_GAIN = 0.5f

        /** Keeps the four combs together well under the dry signal they were fed. */
        const val LEVEL = 0.12f
    }
}

/**
 * The two filters a transition rides: one over the track arriving, one over the
 * track leaving.
 *
 * An interface rather than the processors themselves so [CrossfadeController]
 * stays testable without an audio sink, and so it never has to know that
 * "incoming" and "outgoing" are two different ExoPlayers whose roles swap at the
 * lap.
 */
interface TransitionFilters {
    /** The track fading up — the session player, once the lap has handed the queue over. */
    fun incoming(lowPassHz: Float, highPassHz: Float)

    /** The track fading out — the ghost player. */
    fun outgoing(lowPassHz: Float, highPassHz: Float)

    /**
     * How far ahead of the speaker each side's filter is running, in that
     * track's media milliseconds — see [TransitionFilterProcessor.leadUs].
     * Zero, the default, means "applied as it is heard".
     */
    fun incomingLeadMs(): Long = 0L
    fun outgoingLeadMs(): Long = 0L

    /** Echo out on each side's sink — see [TransitionFilterProcessor.setEcho]. */
    fun incomingEcho(delaySeconds: Float, send: Float, dry: Float, wash: Float = 0f) = Unit
    fun outgoingEcho(delaySeconds: Float, send: Float, dry: Float, wash: Float = 0f) = Unit

    /** A loop on each side's sink — see [TransitionFilterProcessor.setLoop]. */
    fun incomingLoop(seconds: Float, anchorUs: Long) = Unit
    fun outgoingLoop(seconds: Float, anchorUs: Long) = Unit

    /** Each side's level and peak ceiling — see [TransitionFilterProcessor.setTrim]. */
    fun incomingTrim(gain: Float, ceiling: Boolean) = Unit
    fun outgoingTrim(gain: Float, ceiling: Boolean) = Unit

    /** Drops any echo, loop or trim on either sink. Called whenever a transition ends, however it ended. */
    fun parkEchoes() = Unit

    /** Parks both. Called whenever a transition ends, however it ended. */
    fun open() {
        incoming(TransitionFilterProcessor.OPEN_HZ, TransitionFilterProcessor.OFF_HZ)
        outgoing(TransitionFilterProcessor.OPEN_HZ, TransitionFilterProcessor.OFF_HZ)
    }

    /** For callers with no audio sink to filter — tests, and the default wiring. */
    object None : TransitionFilters {
        override fun incoming(lowPassHz: Float, highPassHz: Float) = Unit
        override fun outgoing(lowPassHz: Float, highPassHz: Float) = Unit
    }
}
