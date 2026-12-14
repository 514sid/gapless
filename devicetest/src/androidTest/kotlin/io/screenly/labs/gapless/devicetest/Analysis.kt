package io.screenly.labs.gapless.devicetest

import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessEvent
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What a run measured: each cut, each video clip, the app's window, and a summary of numbers to
 * compare between runs, where every number is better lower.
 *
 * A frame counts as shown when the screen reports it: on TextureViews the view on screen drawing
 * it, timed at the refresh after the draw, and on SurfaceViews the codec's report that the display
 * showed it. When neither comes, as on a device that doesn't send codec reports, the frame numbers
 * are missing and only the event timings are left.
 */
@OptIn(GaplessDiagnosticsApi::class)
class Analysis(private val scenario: Scenario, private val run: ScenarioRunner.Run) {

    /** The coarse pictures taken by screenshot actions, with their labels, in order. */
    val screens: List<Pair<String, IntArray>> get() = run.screens

    data class Clip(
        val player: Int,
        val assetId: String,
        val playbackId: UUID,
        val fps: Int,
        /** Frames the decoder sent to the screen. */
        val released: Int,
        /** Frames the screen reported shown; null when it reports none. */
        val shown: Int?,
        /**
         * Frames that never showed, after the clip's first half second and before its last frame
         * shown: smoothness in the middle of a clip.
         */
        val notShown: Int?,
        /** Frames of the clip released before the first one shown. */
        val lostAtStart: Int?,
        /** Frames that never showed in the clip's first half second, after the first one shown. */
        val skippedAtStart: Int?,
        /**
         * Times a frame stayed up for more than one and a half of the clip's frame durations, or of
         * the refresh when the clip has more frames than the display has refreshes, after the
         * clip's first half second.
         */
        val stutters: Int?,
        val maxGapMs: Double?,
        val onScreenMs: Double?,
        val dropped: Int?,
        val skipped: Int?,
        val maxConsecutiveDropped: Int?,
        /** Frames shown a second after the clip's first half second: the frame rate as seen. */
        val shownFps: Double? = null,
        /** The clip's own time against the time it took on screen: 1 when it plays at its speed. */
        val speed: Double? = null,
        /** The most frames a second the display could show of it: its rate, or the refresh rate if lower. */
        val showableFps: Double? = null,
        /**
         * The most frames in a row missing from the screen anywhere in the clip, its start
         * included: released and dropped, or never released. A display slower than the clip
         * drops some frames by design; those aren't counted.
         */
        val longestDropRun: Int? = null,
        /** Times [BURST_FRAMES] or more frames in a row went missing: a hitch someone would see. */
        val dropBursts: Int? = null,
    )

    data class Cut(
        val player: Int,
        val from: String,
        val to: String,
        /** How the engine made it, for a video; the kind of asset otherwise. */
        val kind: String,
        val reason: String?,
        /** From the cut being due to the first frame of the new clip on screen. */
        val lateMs: Double?,
        /** How long the last frame before the cut stayed up, more than its own duration. */
        val extraFreezeMs: Double?,
        val lostAtStart: Int?,
        /** From the cut being due to the start the [GaplessEvent.Started] reports. */
        val startedLateMs: Double?,
        /** The longest the app's main thread went without a refresh, within half a second of the cut. */
        val uiStallMs: Double?,
        /** Due while the app was away or being rebuilt: not counted in the numbers. */
        val excused: Boolean,
    )

    private val recorder = run.recorder
    private val starts = recorder.events.mapNotNull { it.event as? GaplessEvent.Started }
    private val playsByPlayer = recorder.plays.groupBy { it.player }.mapValues { (_, p) -> p.sortedBy { it.dueNs } }

    /**
     * The frames released, each put to the clip it belongs to. On one decoder the next clip's first
     * frames come before the engine moves on to it, still under the clip before; a clip's
     * presentation times start again from zero, so a frame whose time goes back is the next clip's.
     */
    val releases: List<Recorder.Release> = run {
        val next = HashMap<UUID, UUID>()
        for ((_, plays) in playsByPlayer) {
            val ids = plays.mapNotNull { p -> starts.firstOrNull { it.asset.id == p.assetId }?.takeIf { isVideo(p.assetId) }?.playbackId }
            ids.zipWithNext { a, b -> next[a] = b }
        }
        val movedOn = HashMap<UUID, UUID>()
        val lastPts = HashMap<UUID, Long>()
        recorder.releases.toList().sortedBy { it.releaseNs }.map { r ->
            var id = r.playbackId ?: return@map r
            while (true) id = movedOn[id] ?: break
            val last = lastPts[id]
            if (last != null && r.ptsUs < last - PTS_RESTART_US) {
                next[id]?.let { following ->
                    movedOn[id] = following
                    id = following
                }
            }
            lastPts[id] = r.ptsUs
            if (id == r.playbackId) r else r.copy(playbackId = id)
        }
    }
    private val releaseOf = releases.associateBy { it.player to it.releaseNs }

    /** Where each player's shown frames come from: drawn views where there are any, codec reports otherwise. */
    /** The players played: a scenario of layout steps lists none up front. */
    private val players: List<Int> = (recorder.plays.map { it.player } + scenario.players.indices).distinct().sorted()

    val frameSource: Map<Int, String> = players.associateWith { player ->
        when {
            recorder.drawn.any { it.player == player } -> "drawn"
            recorder.rendered.any { it.player == player } -> "codec"
            else -> "none"
        }
    }

    private data class Frame(val ptsUs: Long, val releaseNs: Long, val shownNs: Long)

    private fun isExcused(ns: Long) = run.excused.any { ns in it }

    private val refreshList: List<Long> by lazy { recorder.refreshes.toList().sorted() }
    private val refreshGaps: List<Long> by lazy { refreshList.zipWithNext().filter { (a, b) -> !isExcused(a) && !isExcused(b) }.map { (a, b) -> b - a } }
    private val refreshNs: Double by lazy { refreshGaps.sorted().getOrNull(refreshGaps.size / 2)?.toDouble() ?: 16_666_667.0 }

    /**
     * How long one frame of a [fps] clip stays up at most when nothing goes wrong: a whole number
     * of refreshes, since a frame changes only at one. 30 fps on 60 Hz is two refreshes; 50 fps on
     * 60 Hz is one or two, and 120 fps on 60 Hz one.
     */
    private fun naturalHoldNs(fps: Int): Double = ceil(1_000_000_000.0 / fps / refreshNs - 0.05) * refreshNs

    /** A frame up longer than this is a stutter. */
    private fun stutterNs(fps: Int): Double = max(1_000_000_000.0 / fps * 1.5, naturalHoldNs(fps) + refreshNs / 2)

    /**
     * Of [window], frames released in order, how many the display had no refresh for. The decoder
     * may already skip frames of a clip faster than the display, so this counts what was released.
     */
    private fun unshowable(window: List<Recorder.Release>): Int {
        if (window.size < 2) return 0
        val refreshes = (window.last().releaseNs - window.first().releaseNs) / refreshNs
        return max(0, (window.size - 1 - refreshes).roundToInt())
    }

    /** The frames shown, by clip, in the order shown. */
    private val shownByClip: Map<UUID, List<Frame>> = run {
        val all = players.flatMap { player ->
            val source = when (frameSource[player]) {
                "drawn" -> recorder.drawn
                "codec" -> recorder.rendered
                else -> emptyList()
            }
            source.filter { it.player == player }.mapNotNull { s ->
                val r = releaseOf[player to s.releaseNs] ?: return@mapNotNull null
                val id = r.playbackId ?: return@mapNotNull null
                id to Frame(r.ptsUs, r.releaseNs, s.shownNs)
            }
        }
        all.groupBy({ it.first }, { it.second }).mapValues { (_, frames) ->
            frames.distinctBy { it.releaseNs }.sortedBy { it.shownNs }
        }
    }

    private fun startOf(assetId: String) = starts.firstOrNull { it.asset.id == assetId }

    private fun isVideo(assetId: String) = Media.sampleOf(assetId).kind == Media.Kind.Video

    val clips: List<Clip> = playsByPlayer.flatMap { (player, plays) ->
        plays.mapIndexedNotNull { i, play ->
            if (!isVideo(play.assetId)) return@mapIndexedNotNull null
            val start = startOf(play.assetId) ?: return@mapIndexedNotNull null
            val until = plays.getOrNull(i + 1)?.dueNs ?: Long.MAX_VALUE
            clip(player, play.assetId, start.playbackId, until)
        }
    }

    private fun clip(player: Int, assetId: String, id: UUID, untilNs: Long): Clip {
        val fps = Media.sampleOf(assetId).fps
        val frameNs = stutterNs(fps) / 1.5
        val released = releases.filter { it.playbackId == id }.sortedBy { it.releaseNs }.distinctBy { it.ptsUs }
        val counts = recorder.counts.filter { it.playbackId == id }
        val dropped = counts.takeIf { it.isNotEmpty() }?.sumOf { it.dropped }
        val skipped = counts.takeIf { it.isNotEmpty() }?.sumOf { it.skipped }
        val maxConsecutive = counts.maxOfOrNull { it.maxConsecutiveDropped }
        val shown = shownByClip[id].orEmpty()
        if (frameSource[player] == "none" || shown.isEmpty()) {
            return Clip(player, assetId, id, fps, released.size, if (frameSource[player] == "none") null else 0, null, null, null, null, null, null, dropped, skipped, maxConsecutive)
        }
        val first = shown.first()
        // Up to the next cut: after it the last frame stays up on purpose.
        val onScreen = shown.filter { it.shownNs < untilNs }
        val last = onScreen.lastOrNull() ?: first
        // A cut's own losses fall in a clip's first half second; they count toward the cut.
        val settled = first.shownNs + START_NS
        val gaps = onScreen.zipWithNext().filter { (a, _) -> a.shownNs >= settled }.map { (a, b) -> b.shownNs - a.shownNs }
        val shownPts = shown.map { it.ptsUs }.toSet()
        val settledPts = first.ptsUs + START_NS / 1_000
        return Clip(
            player, assetId, id, fps,
            released = released.size,
            shown = shown.size,
            notShown = released.filter { it.releaseNs in first.releaseNs..last.releaseNs && it.ptsUs >= settledPts }.let { window ->
                // A display with fewer refreshes than the clip has frames can't show them all.
                max(0, window.count { it.ptsUs !in shownPts } - unshowable(window))
            },
            lostAtStart = released.count { it.ptsUs < first.ptsUs },
            skippedAtStart = released.filter { it.ptsUs > first.ptsUs && it.ptsUs < settledPts }.let { window ->
                max(0, window.count { it.ptsUs !in shownPts } - unshowable(window))
            },
            stutters = gaps.count { it > frameNs * 1.5 },
            maxGapMs = gaps.maxOrNull()?.let { it / 1e6 },
            onScreenMs = (last.shownNs - first.shownNs) / 1e6,
            dropped = dropped,
            skipped = skipped,
            maxConsecutiveDropped = maxConsecutive,
            shownFps = onScreen.filter { it.shownNs >= settled }.let { s ->
                if (s.size < 2) null else (s.size - 1) / ((s.last().shownNs - s.first().shownNs) / 1e9)
            },
            speed = if (last.shownNs - first.shownNs < SPEED_SPAN_NS) null
            else (last.ptsUs - first.ptsUs) * 1_000.0 / (last.shownNs - first.shownNs),
            showableFps = min(fps.toDouble(), 1e9 / refreshNs),
            longestDropRun = dropRuns(onScreen, fps).maxOrNull() ?: 0,
            dropBursts = dropRuns(onScreen, fps).count { it >= BURST_FRAMES },
        )
    }

    /**
     * For each pair of frames shown one after the other, how many of the clip's frames between
     * them never showed, beyond those the display had no refresh for. Counted from presentation
     * times, so frames the decoder never released count too. A jump of more than a second is a
     * seek or a loop, and a pair inside an excused stretch is left out.
     */
    private fun dropRuns(shown: List<Frame>, fps: Int): List<Int> {
        if (fps <= 0) return emptyList()
        val frameUs = 1_000_000.0 / fps
        // 120 fps on 60 Hz shows every second frame at best: one missing in two is the clip's own.
        val naturalStep = max(1, ceil(fps * refreshNs / 1e9 - 0.05).toInt())
        return shown.sortedBy { it.ptsUs }.zipWithNext().mapNotNull { (a, b) ->
            val jump = b.ptsUs - a.ptsUs
            if (jump <= 0 || jump > SEEK_US || isExcused(a.shownNs) || isExcused(b.shownNs)) return@mapNotNull null
            max(0, (jump / frameUs).roundToInt() - naturalStep)
        }
    }


    /** The longest gap between refreshes that overlaps [from, to]. */
    private fun stallAround(from: Long, to: Long): Double? {
        if (refreshList.size < 2) return null
        return refreshList.zipWithNext().filter { (a, b) -> b >= from && a <= to }.maxOfOrNull { (a, b) -> (b - a) / 1e6 }
    }


    val cuts: List<Cut> = playsByPlayer.flatMap { (player, plays) ->
        plays.zipWithNext { prev, next ->
            val nextStart = startOf(next.assetId)
            val prevStart = startOf(prev.assetId)
            val engineCut = nextStart?.let { s -> recorder.cuts.firstOrNull { it.playbackId == s.playbackId } }
            val kind = engineCut?.kind?.name ?: Media.sampleOf(next.assetId).kind.name
            val newFrames = nextStart?.let { shownByClip[it.playbackId] }.orEmpty()
            val oldFrames = prevStart?.let { shownByClip[it.playbackId] }.orEmpty()
            val firstNew = newFrames.firstOrNull()?.shownNs
            val lateMs = firstNew?.let { (it - next.dueNs) / 1e6 }
            val extraFreeze = if (firstNew != null && isVideo(prev.assetId)) {
                oldFrames.lastOrNull { it.shownNs < firstNew }?.let { lastOld ->
                    val frameMs = naturalHoldNs(Media.sampleOf(prev.assetId).fps) / 1e6
                    max(0.0, (firstNew - lastOld.shownNs) / 1e6 - frameMs)
                }
            } else null
            val lost = nextStart?.let { s -> clips.firstOrNull { it.playbackId == s.playbackId }?.lostAtStart }
            Cut(
                player, prev.assetId, next.assetId, kind, engineCut?.reason,
                lateMs = lateMs,
                extraFreezeMs = extraFreeze,
                lostAtStart = lost,
                startedLateMs = nextStart?.let { (run.nanoAtWall(it.timestamp) - next.dueNs) / 1e6 },
                uiStallMs = stallAround(next.dueNs - CUT_WINDOW_NS, next.dueNs + CUT_WINDOW_NS),
                excused = isExcused(next.dueNs),
            )
        }
    }

    /** Errors for assets that weren't meant to fail. */
    val unexpectedErrors: List<String> = recorder.events.mapNotNull { e ->
        val (asset, message) = when (val ev = e.event) {
            is GaplessEvent.PlaybackError -> ev.asset to ev.message
            is GaplessEvent.PreloadError -> ev.asset to ev.message
            else -> return@mapNotNull null
        }
        if (asset.id.substringBefore('#') in scenario.failing) null else "${asset.id}: $message"
    }

    /** Cuts from a video to a video that weren't made a way the scenario allows. */
    val wrongCuts: List<String> = scenario.videoCuts?.let { allowed ->
        cuts.filter { c ->
            isVideo(c.from) && isVideo(c.to) && c.to.substringBefore('#') !in scenario.failing &&
                c.from.substringBefore('#') !in scenario.failing && c.kind !in allowed.map { it.name }
        }.map { "${it.from} to ${it.to}: ${it.kind}${it.reason?.let { r -> " ($r)" } ?: ""}" }
    } ?: emptyList()

    /** Clips that the screen never showed a frame of, where it reports frames at all. */
    val unseenClips: List<String> = clips.filter { c ->
        c.shown == 0 && c.assetId.substringBefore('#') !in scenario.failing &&
            !Media.sample(c.assetId.substringBefore('#')).soundOnly &&
            playsByPlayer[c.player].orEmpty().none { it.assetId == c.assetId && isExcused(it.dueNs) }
    }.map { it.assetId }

    /** The controller's events, in order. */
    val events: List<GaplessEvent> = recorder.events.map { it.event }

    /**
     * Events out of order for a playback: more than one Started, an Ended or Completed with no
     * Started before it, or more than one of an end.
     */
    val eventOrder: List<String> = run {
        val byPlayback = LinkedHashMap<UUID, MutableList<GaplessEvent>>()
        for (e in events) {
            val id = when (e) {
                is GaplessEvent.Started -> e.playbackId
                is GaplessEvent.Ended -> e.playbackId
                is GaplessEvent.Completed -> e.playbackId
                is GaplessEvent.PlaybackError -> e.playbackId
                else -> null
            } ?: continue
            byPlayback.getOrPut(id) { mutableListOf() } += e
        }
        byPlayback.values.flatMap { list ->
            val name = when (val first = list.first()) {
                is GaplessEvent.Started -> first.asset.id
                is GaplessEvent.Ended -> first.asset.id
                is GaplessEvent.Completed -> first.asset.id
                is GaplessEvent.PlaybackError -> first.asset.id
                else -> "?"
            }
            val kinds = list.map { it::class.simpleName }
            buildList {
                val started = kinds.indexOf("Started")
                if (kinds.count { it == "Started" } > 1) add("$name: Started ${kinds.count { it == "Started" }} times")
                for (end in listOf("Ended", "Completed")) {
                    val at = kinds.indexOf(end)
                    if (at >= 0 && (started < 0 || at < started)) add("$name: $end with no Started before it")
                    if (kinds.count { it == end } > 1) add("$name: $end ${kinds.count { it == end }} times")
                }
                if (kinds.count { it == "PlaybackError" } > 1) add("$name: PlaybackError ${kinds.count { it == "PlaybackError" }} times")
            }
        }
    }

    /** Errors reported for assets of sample [sample]. */
    fun errorsFor(sample: String): List<GaplessEvent> = events.filter { e ->
        val asset = (e as? GaplessEvent.PlaybackError)?.asset ?: (e as? GaplessEvent.PreloadError)?.asset
        asset != null && asset.id.substringBefore('#') == sample
    }

    /**
     * When each asset of sample [sample] was on screen: from its cut being due to the next cut on
     * its player, or the end of the run.
     */
    fun onScreen(sample: String): List<LongRange> = playsByPlayer.values.flatMap { plays ->
        plays.mapIndexedNotNull { i, p ->
            if (p.assetId.substringBefore('#') != sample) return@mapIndexedNotNull null
            p.dueNs until (plays.getOrNull(i + 1)?.dueNs ?: Long.MAX_VALUE)
        }
    }

    /** The samples of whether the app played sound, taken within [range]. */
    fun soundIn(range: LongRange): List<Boolean> = recorder.sound.filter { it.atNs in range }.map { it.playing }

    /** The ids of the assets of sample [sample] that were played, in order. */
    fun playsOf(sample: String): List<String> = recorder.plays.map { it.assetId }.filter { it.substringBefore('#') == sample }

    /** The cut to [assetId], if it was played. */
    fun cutTo(assetId: String): Cut? = cuts.firstOrNull { it.to == assetId }

    /** How many times [assetId] was reported started. */
    fun startsOf(assetId: String): Int = events.count { it is GaplessEvent.Started && it.asset.id == assetId }

    /** How many video decoders player [player] opened. */
    fun decodersOpenedOn(player: Int): Int = recorder.decoders.count { it.player == player && it.opened }

    /** Display mode changes while playing, as width x height @ Hz. */
    val modeChanges: List<String> = recorder.modes.toList().zipWithNext().filter { (a, b) ->
        a.width != b.width || a.height != b.height || kotlin.math.abs(a.hz - b.hz) > 0.5f
    }.map { (_, b) -> "${b.width}x${b.height} @ ${"%.2f".format(b.hz)} Hz" }

    // Gaps while the app was away or being rebuilt aren't stalls.

    /** The numbers compared between runs; every one is better lower. A missing one wasn't measured. */
    val summary: Map<String, Double?> = buildMap {
        val video = cuts.filter { isVideo(it.to) && !it.excused }
        put("cuts", cuts.size.toDouble())
        put("cuts_hard", cuts.count { it.kind == "Hard" }.toDouble())
        put("cut_late_p50_ms", percentile(video.mapNotNull { it.lateMs }, 50))
        put("cut_late_p95_ms", percentile(video.mapNotNull { it.lateMs }, 95))
        put("cut_late_max_ms", video.mapNotNull { it.lateMs }.maxOrNull())
        put("cut_freeze_extra_p50_ms", percentile(video.mapNotNull { it.extraFreezeMs }, 50))
        put("cut_freeze_extra_p95_ms", percentile(video.mapNotNull { it.extraFreezeMs }, 95))
        put("cut_freeze_extra_max_ms", video.mapNotNull { it.extraFreezeMs }.maxOrNull())
        put("cut_lost_frames_mean", video.mapNotNull { it.lostAtStart }.takeIf { it.isNotEmpty() }?.average())
        put("cut_lost_frames_max", video.mapNotNull { it.lostAtStart }.maxOrNull()?.toDouble())
        val startSkips = video.mapNotNull { c -> clips.firstOrNull { it.assetId == c.to }?.skippedAtStart }
        put("cut_skipped_frames_mean", startSkips.takeIf { it.isNotEmpty() }?.average())
        put("cut_skipped_frames_max", startSkips.maxOrNull()?.toDouble())
        val counted = cuts.filter { !it.excused }
        put("started_late_p50_ms", percentile(counted.mapNotNull { it.startedLateMs }, 50))
        put("started_late_p95_ms", percentile(counted.mapNotNull { it.startedLateMs }, 95))
        put("cut_ui_stall_p95_ms", percentile(counted.mapNotNull { it.uiStallMs }, 95))
        put("cut_ui_stall_max_ms", counted.mapNotNull { it.uiStallMs }.maxOrNull())
        val measured = clips.filter { it.onScreenMs != null }
        val minutes = measured.sumOf { it.onScreenMs ?: 0.0 } / 60_000
        fun perMinute(values: List<Int?>) = if (minutes > 0 && values.any { it != null }) values.sumOf { it ?: 0 } / minutes else null
        put("stutters_per_min", perMinute(measured.map { it.stutters }))
        put("frame_gap_max_ms", measured.mapNotNull { it.maxGapMs }.maxOrNull())
        // The share of the frames the display could have shown that it didn't, at the worst clip.
        put("shown_fps_shortfall_max", measured.mapNotNull { c ->
            val shown = c.shownFps ?: return@mapNotNull null
            val showable = c.showableFps ?: return@mapNotNull null
            max(0.0, 1 - shown / showable)
        }.maxOrNull())
        put("not_shown_per_min", perMinute(measured.map { it.notShown }))
        put("drop_run_max", measured.mapNotNull { it.longestDropRun }.maxOrNull()?.toDouble())
        put("drop_bursts_per_min", perMinute(measured.map { it.dropBursts }))
        put("decoder_dropped_per_min", perMinute(measured.map { it.dropped }))
        put("decoder_skipped_per_min", perMinute(measured.map { it.skipped }))
        put("ui_gap_max_ms", refreshGaps.maxOrNull()?.let { it / 1e6 })
        put("errors", unexpectedErrors.size.toDouble())
        put("preload_missed", recorder.events.count { it.event is GaplessEvent.PreloadMissed }.toDouble())
        put("pss_growth_kb", (run.pssAfterKb - run.pssBeforeKb).toDouble())
        put("decoder_open_p50_ms", percentile(recorder.decoders.filter { it.opened }.map { it.initMs.toDouble() }, 50))
        put("decoders_left_open", run.decodersLeftOpen.toDouble())
        put("display_mode_changes", modeChanges.size.toDouble())
    }

    val refreshHz: Double get() = 1e9 / refreshNs

    private companion object {
        /** Frames in a row missing from the screen that make a visible hitch: 100 ms at 30 fps. */
        const val BURST_FRAMES = 3

        /** How far a clip's presentation time has to go back to be the next clip's. */
        const val PTS_RESTART_US = 500_000L
        /** A clip's first half second, where a cut's own losses fall. */
        const val START_NS = 500_000_000L

        /** A jump in presentation time this long is a seek or a loop, not frames dropped. */
        const val SEEK_US = 1_000_000L

        /** The least time on screen to judge a clip's speed by. */
        const val SPEED_SPAN_NS = 2_000_000_000L
        /** How far either side of a cut its main-thread stall is looked for. */
        const val CUT_WINDOW_NS = 500_000_000L
    }

    private fun percentile(values: List<Double>, p: Int): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * p / 100.0).toInt()]
    }
}
