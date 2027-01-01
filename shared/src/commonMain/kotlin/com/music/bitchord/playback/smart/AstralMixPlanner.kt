package com.music.bitchord.playback.smart

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/*
 * Astral Mix (beta): a second transition planner, listed beside Automix.
 *
 * Where Automix sizes one adaptive overlap and then shapes it, Astral Mix first
 * picks one of a few named transition types for the pair and then lays that type
 * out on the songs' own bars. It reads the same on-device [TrackAnalysis] and
 * answers with the same [TransitionPlan], so the player renders both engines
 * with the same machinery. Nothing here touches audio or the network.
 */

/** The transition types Astral Mix chooses between, least mixing first. */
enum class AstralStyle {
    /** An album playing through: hand over without mixing. */
    GAPLESS,

    /** Drop the trailing silence and cut to the next song's first sound. */
    CLEAN_CUT,

    /** A short equal-power fade, for pairs whose beats can't be trusted. */
    SHORT_FADE,

    /** Beats matched, bars lined up, low end swapped at the halfway point. */
    BASS_SWAP,

    /** Tempos too far apart to match, ending unsung: loop a bar, sweep it and echo out. */
    LOOP_OUT,

    /** Tempos too far apart to match, ending sung: echo and reverb out. */
    ECHO_OUT,
}

data class AstralPlan(val style: AstralStyle, val plan: TransitionPlan)

/** The furthest the incoming song is stretched to share the outgoing beat. */
const val ASTRAL_MAX_STRETCH = 0.04

/** Past this tempo gap an echo only sounds like two songs arguing: cut instead. */
private const val ASTRAL_CUT_GAP = 0.25

private const val ASTRAL_SHORT_FADE_SECONDS = 4.0
private const val ASTRAL_CUT_SECONDS = 0.35
private const val ASTRAL_BEATS_PER_BAR = 4
private const val ASTRAL_SHORT_BARS = 4
private const val ASTRAL_BARS = 8
private const val ASTRAL_LONG_BARS = 16

/** A 16-bar blend longer than this overstays, so slow songs keep 8. */
private const val ASTRAL_MAX_BLEND_SECONDS = 30.0

/** How much simultaneous singing shortens a blend. */
private const val ASTRAL_VOCAL_LIMIT = 0.3

/** How far into the next song a first downbeat may be before the song is simply started from its first sound. */
private const val ASTRAL_MAX_INTRO_SKIP = 8.0

/** Bars whose length varies by more than this are not a grid to mix on. */
private const val ASTRAL_MAX_BAR_DRIFT = 0.04

private const val ASTRAL_WASH = 0.6

/** The most the louder song is turned down to match the quieter. */
const val ASTRAL_MAX_MATCH_DB = 6.0

/** Where in a loop out the dry loop is cut and the next song's downbeat lands. */
const val ASTRAL_LOOP_CUT_AT = 0.75

/** A loop out: one bar heard, then repeated three times. */
private const val ASTRAL_LOOP_BARS = 4

/** The most of an ending that can be sung for a bar of it to be looped. */
private const val ASTRAL_LOOP_VOCALS = 0.15

/** An ending this far below the song's loud end has already faded out. */
private const val ASTRAL_FADED_OUT = 0.3

/** How two keys sit on the Camelot wheel. */
enum class CamelotMatch { SAME, ADJACENT, RELATIVE, BOOST, CLASH, UNKNOWN }

/** "C major" to 8B, "A minor" to 8A; null for a key that can't be read. */
fun camelotCode(key: String): Pair<Int, Char>? {
    val (index, mode) = splitKey(key)
    if (index == null) return null
    return when (mode?.lowercase()) {
        "major" -> (index * 7 + 7) % 12 + 1 to 'B'
        "minor" -> ((index + 3) % 12 * 7 + 7) % 12 + 1 to 'A'
        else -> null
    }
}

fun camelotMatch(outgoing: String, incoming: String): CamelotMatch {
    val from = camelotCode(outgoing) ?: return CamelotMatch.UNKNOWN
    val to = camelotCode(incoming) ?: return CamelotMatch.UNKNOWN
    val step = (to.first - from.first + 12) % 12
    return when {
        from == to -> CamelotMatch.SAME
        from.first == to.first -> CamelotMatch.RELATIVE
        from.second != to.second -> CamelotMatch.CLASH
        step == 1 || step == 11 -> CamelotMatch.ADJACENT
        step == 2 -> CamelotMatch.BOOST
        else -> CamelotMatch.CLASH
    }
}

/** One side's beat grid where it is mixed: the outgoing song's end, or the incoming one's start. */
private data class AstralGrid(val bpm: Double, val downbeats: List<Double>) {
    val beatSeconds: Double get() = 60 / bpm
    val barSeconds: Double get() = ASTRAL_BEATS_PER_BAR * beatSeconds
}

/**
 * The grid to mix on, or null when it can't be trusted: low confidence, too few
 * bars, bars that drift, or bars that aren't four beats long.
 */
private fun astralGrid(analysis: TrackAnalysis, side: BeatSide?, fromEnd: Boolean): AstralGrid? {
    val useSide = side != null && side.confidence >= MIN_BEATMATCH_CONFIDENCE && side.downbeats.size >= 3
    val bpm = if (useSide) side!!.bpm else analysis.bpm.orZero()
    val confidence = if (useSide) side!!.confidence else analysis.beatConfidence.orZero()
    val downbeats = if (useSide) side!!.downbeats else analysis.downbeats
    if (bpm < MIN_BPM || bpm > MAX_BPM || confidence < MIN_BEATMATCH_CONFIDENCE) return null
    if (downbeats.size < 3) return null
    val near = if (fromEnd) downbeats.takeLast(9) else downbeats.take(9)
    val bars = near.zipWithNext { a, b -> b - a }.sorted()
    val bar = bars[bars.size / 2]
    if (bar <= 0) return null
    val expected = ASTRAL_BEATS_PER_BAR * 60 / bpm
    if (abs(bar / expected - 1) > ASTRAL_MAX_BAR_DRIFT * 2) return null
    // A missed downbeat leaves one double-length bar; only a mostly uneven grid is drift.
    val uneven = bars.count { abs(it / bar - 1) > ASTRAL_MAX_BAR_DRIFT }
    if (uneven * 3 > bars.size) return null
    return AstralGrid(bpm, downbeats)
}

/** Where the next song is started: its first sound. */
private fun astralFirstSound(analysis: TrackAnalysis): Double = audibleStartOf(analysis)

/** The next song's first downbeat, if it is close enough to its first sound not to skip anything. */
private fun astralEntry(analysis: TrackAnalysis, grid: AstralGrid): Double? {
    val sound = astralFirstSound(analysis)
    return grid.downbeats.firstOrNull { it >= sound - 0.05 }?.takeIf { it - sound <= ASTRAL_MAX_INTRO_SKIP }
}

private fun astralFadedOut(analysis: TrackAnalysis, end: Double): Boolean {
    val energies = analysis.energyCurve.map { it.energy }.filter { it.isFinite() && it >= 0 }.sorted()
    if (energies.size < 8) return false
    val reference = energies[((energies.size - 1) * 0.85).toInt()]
    if (reference <= 0) return false
    val tail = analysis.energyCurve.filter { it.time >= end - 6 && it.time <= end }.map { it.energy }
    return tail.isNotEmpty() && tail.average() / reference < ASTRAL_FADED_OUT
}

/**
 * Whether the outgoing song is free of singing between [start] and [end], where
 * a repeated bar would otherwise stutter a word. No mask is no evidence, and
 * answers no.
 */
private fun astralUnsung(analysis: TrackAnalysis, start: Double, end: Double): Boolean {
    val curve = analysis.energyCurve
    val mask = analysis.vocalActivityMask
    if (mask.isEmpty() || mask.size != curve.size) return false
    val window = curve.indices.filter { curve[it].time >= start && curve[it].time <= end }
    if (window.isEmpty()) return false
    return window.count { mask[it] >= VOCAL_ACTIVE_THRESHOLD } <= window.size * ASTRAL_LOOP_VOCALS
}

/**
 * Picks and lays out the transition from [currentTrack] into [nextTrack].
 * Called on every tick, like [planTransition]; times are outgoing seconds.
 */
fun planAstralMix(
    analysis: TrackAnalysis = TrackAnalysis(),
    nextAnalysis: TrackAnalysis = TrackAnalysis(),
    currentTrack: TransitionTrackInfo? = null,
    nextTrack: TransitionTrackInfo? = null,
    currentTime: Double = 0.0,
    duration: Double = 0.0,
    albumSequential: Boolean = true,
): AstralPlan {
    val length = max(duration.orZero(), trackDurationSeconds(currentTrack))
    val now = max(0.0, currentTime.orZero())
    fun refused(reason: String) = AstralPlan(
        AstralStyle.SHORT_FADE,
        TransitionPlan(blocked = true, reason = reason, transitionStart = length, transitionEnd = length),
    )
    if (length <= 0) return refused("no-duration")
    if (length < MIN_SMART_DURATION_SECONDS) return refused("short-duration-guard")

    fun finish(style: AstralStyle, plan: TransitionPlan): AstralPlan {
        val started = now >= plan.transitionStart
        val name = "astral-" + style.name.lowercase().replace('_', '-')
        val outgoingLoudness = analysis.loudnessLufs
        val incomingLoudness = nextAnalysis.loudnessLufs
        return AstralPlan(
            style,
            plan.copy(
                peakCeiling = true,
                loudnessDeltaDb = if (outgoingLoudness != null && incomingLoudness != null) {
                    incomingLoudness - outgoingLoudness
                } else {
                    null
                },
                shouldStart = started,
                markerVisible = true,
                fadeSeconds = plan.transitionEnd - plan.transitionStart,
                reason = if (started) name else "before-$name",
            ),
        )
    }

    // 1. An album keeps its own joins: nothing is mixed, so the player's own
    // gapless playback carries one track into the next.
    if (albumSequential && sameAlbum(currentTrack, nextTrack)) {
        return AstralPlan(
            AstralStyle.GAPLESS,
            TransitionPlan(
                blocked = true,
                reason = "astral-gapless",
                transitionStart = length,
                transitionEnd = length,
                transitionStyle = TransitionStyle.GAPLESS,
            ),
        )
    }
    val spoken = listOfNotNull(currentTrack, nextTrack).any { SPOKEN_TEXT.containsMatchIn(itemText(it)) }
    if (spoken) return refused("blocked-speech")

    val ready = analysis.isUsable && nextAnalysis.isUsable &&
        analysisReadyForTrack(analysis, currentTrack) && analysisReadyForTrack(nextAnalysis, nextTrack)
    val contentEnd = analysis.contentEndTime.orZero()
        .takeIf { ready && it > length * 0.5 && it <= length } ?: length
    val nextLength = max(nextAnalysis.duration.orZero(), trackDurationSeconds(nextTrack))
    val firstSound = if (ready) astralFirstSound(nextAnalysis) else 0.0

    fun vocals(start: Double, end: Double, cue: Double, rate: Double = 1.0) = if (ready) {
        plannedVocalOverlap(analysis, nextAnalysis, start, end, cue, rate)
    } else {
        0.0
    }

    fun shortFade(reason: String): AstralPlan {
        val start = max(0.0, contentEnd - ASTRAL_SHORT_FADE_SECONDS)
        return finish(
            AstralStyle.SHORT_FADE,
            TransitionPlan(
                transitionStart = start,
                transitionEnd = contentEnd,
                transitionStyle = TransitionStyle.EQUAL_POWER,
                constantPower = true,
                incomingCueTime = firstSound,
                incomingHandoffTime = firstSound,
                vocalOverlap = vocals(start, contentEnd, firstSound),
                policyReasons = listOf(reason),
            ),
        )
    }

    fun cleanCut(reason: String): AstralPlan = finish(
        AstralStyle.CLEAN_CUT,
        TransitionPlan(
            transitionStart = max(0.0, contentEnd - ASTRAL_CUT_SECONDS),
            transitionEnd = contentEnd,
            transitionStyle = TransitionStyle.EQUAL_POWER,
            incomingCueTime = firstSound,
            incomingHandoffTime = firstSound,
            policyReasons = listOf(reason),
        ),
    )

    if (!ready) return shortFade("analysis-not-ready")

    // 2. A live recording is cut where it ends rather than mixed.
    val live = listOfNotNull(currentTrack, nextTrack)
        .any { LIVE_TEXT.containsMatchIn(it.title) || LIVE_TEXT.containsMatchIn(it.album) }
    if (live) return cleanCut("live-recording")

    // 3. No grid to trust on one side.
    val outGrid = astralGrid(analysis, analysis.tailBeats, fromEnd = true) ?: return shortFade("outgoing-grid")
    val inGrid = astralGrid(nextAnalysis, nextAnalysis.headBeats, fromEnd = false)
        ?: return shortFade("incoming-grid")

    val rate = incomingRateBetween(outGrid.bpm, inGrid.bpm)
    if (!rate.isFinite()) return shortFade("tempo")
    val gap = abs(rate - 1)

    // 4. Close tempos: blend whole bars and swap the bass halfway.
    if (gap <= ASTRAL_MAX_STRETCH + 1e-9) {
        val anchor = resolveMixOutAnchor(analysis, contentEnd, length).time.coerceAtMost(contentEnd)
        val entry = astralEntry(nextAnalysis, inGrid) ?: return shortFade("no-incoming-downbeat")
        val match = camelotMatch(trustedKey(analysis), trustedKey(nextAnalysis))
        val bar = outGrid.barSeconds

        fun blend(bars: Int): TransitionPlan? {
            val seconds = bars * bar
            if (seconds > anchor * 0.4 || (nextLength > 0 && seconds * rate > nextLength * 0.4)) return null
            val latest = outGrid.downbeats.lastOrNull { it + seconds <= anchor + 0.1 } ?: return null
            // A grid that stops well short of the exit says nothing about the bars there.
            if (anchor - (latest + seconds) > 2 * bar) return null
            val phrase = analysis.phraseBoundaries.lastOrNull { it <= latest + 0.1 && latest - it <= 2 * bar }
            val start = phrase?.let { p -> outGrid.downbeats.minByOrNull { abs(it - p) } }
                ?.takeIf { abs(it - (phrase)) <= outGrid.beatSeconds }
                ?: latest
            val end = start + seconds
            return TransitionPlan(
                transitionStart = start,
                transitionEnd = end,
                handoffDuration = seconds,
                transitionStyle = TransitionStyle.DJ_BLEND,
                constantPower = true,
                incomingCueTime = entry,
                incomingHandoffTime = entry + seconds / 2 * rate,
                incomingPlaybackRate = rate,
                transitionBeats = bars * ASTRAL_BEATS_PER_BAR,
                bassSwap = true,
                bassSwapFraction = 0.5,
                beatSeconds = outGrid.beatSeconds,
                outgoingBpm = outGrid.bpm,
                incomingBpm = alignTempoOctave(outGrid.bpm, inGrid.bpm),
                vocalOverlap = vocals(start, end, entry, rate),
            )
        }

        val clash = match == CamelotMatch.CLASH
        var chosen = if (clash) blend(ASTRAL_SHORT_BARS) else blend(ASTRAL_BARS)
        if (!clash && ASTRAL_LONG_BARS * bar <= ASTRAL_MAX_BLEND_SECONDS &&
            (match == CamelotMatch.SAME || match == CamelotMatch.ADJACENT || match == CamelotMatch.RELATIVE)
        ) {
            blend(ASTRAL_LONG_BARS)?.takeIf { it.vocalOverlap <= 0.0 }?.let { chosen = it }
        }
        if ((chosen?.vocalOverlap ?: 0.0) > ASTRAL_VOCAL_LIMIT) {
            blend(ASTRAL_SHORT_BARS)?.let { chosen = it }
        }
        val plan = chosen ?: blend(ASTRAL_SHORT_BARS) ?: return shortFade("no-room-to-blend")
        // Seeked into the blend: starting it late would put the two grids out of step.
        if (now > plan.transitionStart + outGrid.beatSeconds) return shortFade("joined-late")
        return finish(AstralStyle.BASS_SWAP, plan.copy(policyReasons = listOf("camelot-${match.name.lowercase()}")))
    }

    // 5. Tempos too far apart to stretch.
    if (gap > ASTRAL_CUT_GAP) return cleanCut("tempo-gap")
    if (astralFadedOut(analysis, contentEnd)) return cleanCut("faded-out")

    val entry = astralEntry(nextAnalysis, inGrid)

    // Loop out over four bars, when the ending has no singing to stutter.
    val loopSpan = ASTRAL_LOOP_BARS * outGrid.barSeconds
    val loopStart = outGrid.downbeats.lastOrNull { it + loopSpan <= contentEnd + 0.1 }
        ?.takeIf { contentEnd - (it + loopSpan) <= outGrid.barSeconds * 2 }
    if (loopStart != null && astralUnsung(analysis, loopStart, loopStart + loopSpan)) {
        if (now > loopStart + outGrid.beatSeconds) return shortFade("joined-late")
        val cue = if (entry == null) firstSound else max(firstSound, entry - loopSpan * ASTRAL_LOOP_CUT_AT)
        return finish(
            AstralStyle.LOOP_OUT,
            TransitionPlan(
                transitionStart = loopStart,
                transitionEnd = loopStart + loopSpan,
                handoffDuration = loopSpan,
                transitionStyle = TransitionStyle.DJ_FILTER,
                filterVariant = FilterTransitionVariant.ECHO_RIDE,
                filterSweep = FILTER_SWEEP,
                loopSeconds = outGrid.barSeconds,
                incomingCueTime = cue,
                incomingHandoffTime = entry ?: cue,
                transitionBeats = ASTRAL_LOOP_BARS * ASTRAL_BEATS_PER_BAR,
                beatSeconds = outGrid.beatSeconds,
                echoSeconds = min(outGrid.beatSeconds / 2, MAX_ECHO_SECONDS),
                echoWash = ASTRAL_WASH,
                vocalOverlap = vocals(loopStart, loopStart + loopSpan, cue),
                policyReasons = listOf("tempo-gap"),
            ),
        )
    }

    // Echo out over two bars: the dry song leaves on the bar line halfway and its repeats ring on.
    val beat = outGrid.beatSeconds
    val echo = min(beat / 2, MAX_ECHO_SECONDS)
    val seconds = 2 * outGrid.barSeconds
    // The repeats are made by the outgoing player, so its file has to run on past the blend.
    val latestEnd = min(contentEnd, length - echoTailSeconds(echo))
    val start = outGrid.downbeats.lastOrNull { it + seconds <= latestEnd + 0.1 }
        ?.takeIf { latestEnd - (it + seconds) <= outGrid.barSeconds * 2 }
        ?: return shortFade("no-room-to-echo")
    if (now > start + beat) return shortFade("joined-late")
    val end = start + seconds
    // The next song's first downbeat lands where the dry outgoing one is cut.
    val cue = if (entry == null) firstSound else max(firstSound, entry - seconds * FILTER_ECHO_AT)
    return finish(
        AstralStyle.ECHO_OUT,
        TransitionPlan(
            transitionStart = start,
            transitionEnd = end,
            handoffDuration = seconds,
            transitionStyle = TransitionStyle.DJ_FILTER,
            filterVariant = FilterTransitionVariant.ECHO_RIDE,
            filterSweep = FILTER_SWEEP,
            incomingCueTime = cue,
            incomingHandoffTime = entry ?: cue,
            transitionBeats = 2 * ASTRAL_BEATS_PER_BAR,
            beatSeconds = beat,
            echoSeconds = echo,
            echoWash = ASTRAL_WASH,
            vocalOverlap = vocals(start, end, cue),
            policyReasons = listOf("tempo-gap"),
        ),
    )
}

/** A non-negative number to a fixed number of decimal places, without the JVM's formatter. */
private fun decimals(value: Double, places: Int): String {
    var scale = 1L
    repeat(places) { scale *= 10 }
    val scaled = (value * scale).roundToLong()
    return "${scaled / scale}.${(scaled % scale).toString().padStart(places, '0')}"
}

/**
 * The stats for nerds line: what Astral Mix will do with a pair, or is doing now.
 *
 * [progress] is how far through a running transition, null before it starts,
 * when [inSeconds] counts down to it. [levelGapDb] is how much louder the next
 * song would be as played. Null for a plan that isn't Astral Mix's own.
 */
fun describeAstralMix(
    plan: TransitionPlan,
    inSeconds: Double = 0.0,
    progress: Double? = null,
    spanSeconds: Double = plan.fadeSeconds,
    levelGapDb: Double = 0.0,
): String? {
    val name = "Astral Mix"
    when (plan.reason) {
        "astral-gapless" -> return "$name · gapless · same album, nothing to mix"
        "blocked-speech" -> return "$name · no mix · spoken track"
        "short-duration-guard" -> return "$name · no mix · song too short"
    }
    val style = AstralStyle.entries.firstOrNull {
        plan.reason.removePrefix("before-") == "astral-" + it.name.lowercase().replace('_', '-')
    } ?: return null
    val title = style.name.lowercase().replace('_', ' ')
    val left = { fraction: Double, at: Double -> ceil((at - fraction) * spanSeconds).toInt().coerceAtLeast(1) }

    if (progress != null) {
        val stage = when (style) {
            AstralStyle.BASS_SWAP ->
                if (progress < plan.bassSwapFraction) {
                    "bass changes over in ${left(progress, plan.bassSwapFraction)} s"
                } else {
                    "bass is now the next song's"
                }
            AstralStyle.LOOP_OUT -> when {
                progress < 1.0 / ASTRAL_LOOP_BARS -> "last bar, loop coming"
                progress < ASTRAL_LOOP_CUT_AT -> "looping one bar, filtering it"
                else -> "next song in, loop echoing out"
            }
            AstralStyle.ECHO_OUT ->
                if (progress < FILTER_ECHO_AT) "building the echo" else "next song in, echo ringing out"
            else -> "${(progress.coerceIn(0.0, 1.0) * 100).roundToInt()}%"
        }
        return "$name · $title now · $stage"
    }

    val whenText = if (inSeconds > 0) "in ${ceil(inSeconds).toInt()} s" else "now"
    val why = plan.policyReasons.firstOrNull()
    val details = mutableListOf<String>()
    val bars = plan.transitionBeats / ASTRAL_BEATS_PER_BAR
    // A cut is too short for its length to mean anything.
    if (style != AstralStyle.CLEAN_CUT) {
        details += if (bars > 0) "$bars bars" else "${decimals(plan.fadeSeconds, 1)} s"
    }
    if (style == AstralStyle.BASS_SWAP) {
        val rate = plan.incomingPlaybackRate
        details += if (abs(rate - 1) < 0.0005) "same tempo" else "next at ${decimals(rate, 3)}×"
    }
    when (why) {
        "camelot-same" -> "same key"
        "camelot-adjacent" -> "neighbouring key"
        "camelot-relative" -> "relative key"
        "camelot-boost" -> "key steps up"
        "camelot-clash" -> "keys clash, kept short"
        "camelot-unknown" -> "key unknown"
        "analysis-not-ready" -> "not analysed yet"
        "live-recording" -> "live recording"
        "outgoing-grid" -> "no steady beat in this song"
        "incoming-grid" -> "no steady beat in next song"
        "tempo" -> "tempo unknown"
        "no-incoming-downbeat" -> "no downbeat to come in on"
        "no-room-to-blend" -> "no room to blend"
        "no-room-to-echo" -> "no room to echo"
        "joined-late" -> "too late to beat-match"
        "tempo-gap" -> "tempos too far apart"
        "faded-out" -> "song already faded out"
        else -> null
    }?.let { details += it }
    // A cut is over before a level change could be heard.
    if (style != AstralStyle.CLEAN_CUT && abs(levelGapDb) >= 0.5) {
        val amount = decimals(min(abs(levelGapDb), ASTRAL_MAX_MATCH_DB), 1)
        details += if (levelGapDb > 0) "next turned down $amount dB" else "this one turned down $amount dB"
    }
    return "$name · $title $whenText · ${details.joinToString(" · ")}"
}

