package io.screenly.labs.gapless.sample

import android.util.Log
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.ExperimentalGaplessApi
import io.screenly.labs.gapless.GaplessClock
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessEvent
import io.screenly.labs.gapless.GaplessTimeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Plays a [SyncSession] on a schedule fixed by the shared clock, so every device in the session
 * shows the same asset at the same moment without messages per cut.
 *
 * Slot n of the loop starts at the session's start plus the durations of the slots before it.
 * Each device works the schedule out on its own; one that joins late starts at the next slot.
 * The next asset is staged once the current one is on screen, and cut to when its slot starts.
 * A failed asset is not skipped: the schedule moves on at the next slot boundary, as it does on
 * the other devices.
 *
 * Videos are played with their slot's start time on the shared clock, so the library keeps each
 * one on the schedule while it plays: a late start catches up, and drift between the devices'
 * clocks is corrected. [anchor] false plays them unanchored, to compare.
 *
 * Every slot logs how late the asset appeared against the shared schedule, under GaplessSync;
 * samples/sync/compare.py lines two devices' logs up.
 *
 * @param lateMs Cuts this much after each slot starts, to test how a late device catches up.
 * @param wall Plays only the playlist's first video, looping on a timeline that starts with the
 *   session, as a video wall would: a device that joins late starts mid-loop.
 * @param partners A second list, one asset per slot in another layer, changed with this one's in
 *   a single timed layout change (`play(list, startAtMs)`) instead of by a runner of its own.
 * @param layer The layer the schedule plays in. Only that layer's events move it, so two runners
 *   can share one [controller], each with its own layer.
 */
@OptIn(ExperimentalGaplessApi::class)
class SyncedRunner(
    private val scope: CoroutineScope,
    private val sync: ClockSync,
    private val anchor: Boolean = true,
    private val lateMs: Long = 0,
    private val layer: Int = 0,
    private val wall: Boolean = false,
    private val partners: ((List<String>) -> List<SampleItem>?)? = null,
    val controller: GaplessController =
        GaplessController(scope = scope, preloadMs = 3_000, clock = GaplessClock { sync.now() }),
    private val resolve: (List<String>) -> List<SampleItem>?,
) {
    // Layer 0 logs as it always has, which samples/sync/compare.py reads; other layers say which.
    private val prefix = if (layer == 0) "" else "layer=$layer "

    private val _status = MutableStateFlow("waiting for the leader")

    /** One line about the sync, for the on-screen overlay. */
    val status: StateFlow<String> = _status.asStateFlow()

    private class Slot(val n: Long, val asset: GaplessAsset, val startMs: Long, val partner: GaplessAsset? = null)

    // The slot handed to play() that hasn't started or failed yet.
    @Volatile private var pending: Slot? = null

    // The partner of the last layout cut to, until it has started.
    @Volatile private var pendingPartner: Slot? = null

    // How long this layer's cuts to images and pages take to reach the screen, from Started, so
    // they can be asked for that much early. Video gets none: its timeline catches it up.
    @Volatile private var stillLeadMs = 0L
    private val outcomes = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        // Runners that share a controller share the clock too; the first layer's runner runs it.
        if (layer == 0) sync.start(scope)
        scope.launch { controller.events.collect(::onEvent) }
        scope.launch {
            sync.session.filterNotNull().collectLatest { session ->
                while (!sync.isSynced) delay(50)
                val items = resolve(session.ids)
                if (items.isNullOrEmpty() || items.any { it.durationMs <= 0 }) {
                    Log.e(TAG, "Can't play session ${session.ids}: unknown ids or no durations")
                    _status.value = "can't play the leader's playlist"
                    return@collectLatest
                }
                val partnerItems = partners?.invoke(session.ids)
                if (wall) playWall(session, items) else play(session, items, partnerItems)
            }
        }
    }

    private fun playWall(session: SyncSession, items: List<SampleItem>) {
        val item = items.firstOrNull { it.asset is GaplessAsset.Video } ?: return
        val video = (item.asset as GaplessAsset.Video).copy(
            durationMs = item.durationMs,
            timeline = GaplessTimeline(session.startMs, loop = true),
        )
        Log.i(TAG, "${if (sync.isLeader) "Leader" else "Follower"} plays ${video.id} looping from ${session.startMs}, " +
            "${sync.now() - session.startMs}ms in")
        _status.value = "looping ${video.id}"
        controller.play(video)
    }

    private suspend fun play(session: SyncSession, items: List<SampleItem>, partnerItems: List<SampleItem>? = null) {
        val assets = items.map { it.asset }
        val partnerAssets = partnerItems?.map { it.asset }
        val durations = items.map { it.durationMs }
        val loopMs = durations.sum()
        val offsets = durations.runningFold(0L) { acc, d -> acc + d } // start of each slot in a loop

        fun slot(n: Long): Slot {
            val i = (n % assets.size).toInt()
            return Slot(n, assets[i], session.startMs + (n / assets.size) * loopMs + offsets[i], partnerAssets?.getOrNull(i))
        }

        // The first slot far enough ahead to load in time.
        var n = 0L
        val earliest = sync.now() + JOIN_LEAD_MS
        if (earliest > session.startMs) {
            n = (earliest - session.startMs) / loopMs * assets.size
            while (slot(n).startMs < earliest) n++
        }
        Log.i(TAG, "${if (sync.isLeader) "Leader" else "Follower"} joins at slot $n " +
            "(${slot(n).asset.id}), loop ${loopMs}ms of ${assets.size} assets")

        fun stage(slot: Slot) =
            if (slot.partner != null) controller.prepareNext(listOf(slot.asset, slot.partner)) else controller.prepareNext(slot.asset)

        var next = slot(n)
        stage(next)
        while (true) {
            // Anchored, play is called a little ahead: the controller holds the cut, committing it
            // early by what its cuts take to reach the screen.
            waitUntil(next.startMs + lateMs - if (anchor && lateMs == 0L) PLAY_AHEAD_MS else 0L)
            pending = next
            val partner = next.partner
            if (partner != null) {
                pendingPartner = next
                val layout = listOf(next.asset, partner)
                if (anchor) controller.play(layout, startAtMs = next.startMs) else controller.play(layout)
            } else if (anchor) {
                val lead = if (next.asset is GaplessAsset.Video) 0L else stillLeadMs
                controller.play(next.asset, startAtMs = next.startMs - lead)
            } else {
                controller.play(next.asset)
            }
            // Stage the following asset once this one is on screen or failed, but early enough
            // to load before its own slot.
            val following = slot(next.n + 1)
            withTimeoutOrNull((following.startMs - sync.now() - STAGE_LEAD_MS).coerceAtLeast(0)) {
                outcomes.receive()
            }
            next = following
            stage(next)
        }
    }

    /** Waits until [sharedMs] on the shared clock, which may be corrected during the wait. */
    private suspend fun waitUntil(sharedMs: Long) {
        while (true) {
            val remaining = sharedMs - sync.now()
            if (remaining <= 0) return
            delay(minOf(remaining, 20))
        }
    }

    private fun onEvent(event: GaplessEvent) {
        val slot = pending
        // The partner layer of a layout logs its own lateness, as a second runner would.
        val partnerSlot = pendingPartner
        if (event is GaplessEvent.Started && partnerSlot?.partner != null && event.asset.layer == partnerSlot.partner.layer &&
            event.asset.id == partnerSlot.partner.id
        ) {
            pendingPartner = null
            val late = sync.fromWallClock(event.timestamp) - partnerSlot.startMs
            Log.i(TAG, "layer=${event.asset.layer} slot=${partnerSlot.n} asset=${event.asset.id} late=${late}ms " +
                "offset=${"%.1f".format(Locale.ROOT, sync.offsetMs)}ms rtt=${"%.1f".format(Locale.ROOT, sync.rttMs)}ms")
            return
        }
        when (event) {
            is GaplessEvent.Started -> if (slot != null && event.asset.layer == layer && event.asset.id == slot.asset.id) {
                pending = null
                val latency = event.cutLatencyMs
                if (latency != null && event.asset !is GaplessAsset.Video && latency <= MAX_LEAD_MS) {
                    // A third of the newest measure, so one slow cut moves the lead only a little.
                    stillLeadMs = if (stillLeadMs == 0L) latency else (stillLeadMs * 2 + latency) / 3
                }
                val late = sync.fromWallClock(event.timestamp) - slot.startMs
                Log.i(TAG, "${prefix}slot=${slot.n} asset=${slot.asset.id} late=${late}ms " +
                    "offset=${"%.1f".format(Locale.ROOT, sync.offsetMs)}ms rtt=${"%.1f".format(Locale.ROOT, sync.rttMs)}ms")
                _status.value = "${if (sync.isLeader) "leader" else "follower"}  slot ${slot.n}  " +
                    "late ${late} ms  rtt ${"%.1f".format(Locale.ROOT, sync.rttMs)} ms"
                outcomes.trySend(Unit)
            }
            is GaplessEvent.PlaybackError -> if (event.asset.layer == layer) {
                Log.e(TAG, "slot=${slot?.n} ${event.asset.id} failed: ${event.message}")
                pending = null
                outcomes.trySend(Unit)
            }
            is GaplessEvent.PreloadError -> if (event.asset.layer == layer) {
                Log.e(TAG, "${event.asset.id} failed to load: ${event.message}")
                // Only the asset being cut to matters now; a failed staged one loads again on play().
                if (slot != null && event.asset.id == slot.asset.id) {
                    pending = null
                    outcomes.trySend(Unit)
                }
            }
            else -> Unit
        }
    }

    private companion object {
        const val TAG = "GaplessSync"
        const val JOIN_LEAD_MS = 3_000L
        const val STAGE_LEAD_MS = 1_500L
        const val PLAY_AHEAD_MS = 400L
        const val MAX_LEAD_MS = 500L // a longer cut was a stall, not what the next will take
    }
}
