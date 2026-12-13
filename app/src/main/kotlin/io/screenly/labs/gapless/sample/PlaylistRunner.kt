package io.screenly.labs.gapless.sample

import android.util.Log
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Loops [items] in one layer of [controller]: each asset is staged as the previous one starts, and
 * cut to when its slot runs out. Failed assets are skipped after a short pause.
 *
 * @param name Prefixed to every log line, so the layers in split-screen mode can be told apart.
 * @param layer The layer [items] play in. Only that layer's events move this schedule.
 * @param triggerAtMs Cut to the next asset this far into each one instead of at the end of its
 *   slot, taking the values in turn, as a button or sensor would. Empty for the schedule.
 */
class PlaylistRunner(
    private val scope: CoroutineScope,
    private val name: String,
    private val items: List<SampleItem>,
    val controller: GaplessController = GaplessController(scope = scope, preloadMs = 3_000),
    private val layer: Int = 0,
    private val triggerAtMs: List<Long> = emptyList(),
    private val resume: ResumeStore? = null,
) {
    private var triggers = 0
    private val assets = items.map { it.asset }
    private val durations = items.associate { it.asset.id to it.durationMs }

    private var index = 0
    private var timerJob: Job? = null

    // The asset handed to start() or play() that hasn't reported Started yet.
    private var awaiting: GaplessAsset? = null

    fun start() {
        if (assets.isEmpty()) return
        var first = nextAsset()
        // After a restart, carry on with the asset that was on screen, a video where it was.
        resume?.load()?.let { (id, positionMs) ->
            val at = assets.indexOfFirst { it.id == id }
            if (at < 0) return@let
            index = at + 1
            val asset = assets[at]
            first = if (asset is GaplessAsset.Video && positionMs > 0) asset.copy(startPositionMs = positionMs) else asset
            log("Resuming ${asset.id} at ${positionMs}ms")
        }
        awaiting = first
        controller.start(first)
        resume?.let { store ->
            scope.launch {
                while (true) {
                    delay(RESUME_SAVE_MS)
                    val shown = controller.currentState(layer).value?.asset ?: continue
                    store.save(shown.id, controller.videoPosition(layer)?.positionMs ?: 0L)
                }
            }
        }

        // Collected for the activity's whole life, not just while started: the schedule is driven
        // by these events, and missing a Started while stopped would end it.
        scope.launch { controller.events.collect(::onEvent) }
    }

    private fun onEvent(event: GaplessEvent) {
        if (event.asset.layer != layer) return
        when (event) {
            is GaplessEvent.Started -> {
                log(
                    "Started: ${event.asset.id} [${event.playbackId}] cut ${event.cutId}, " +
                        "began ${System.currentTimeMillis() - event.timestamp}ms before this event",
                )
                awaiting = null
                timerJob?.cancel()
                controller.prepareNext(assets[index % assets.size])
                // Count from when it really started, not from when the event arrived. For a video
                // that is when its position was zero, so one resumed mid-clip ends on time too.
                val elapsed = System.currentTimeMillis() - event.timestamp
                val duration = triggerAtMs.takeIf { it.isNotEmpty() }?.let { it[triggers++ % it.size] }
                    ?: durations[event.asset.id] ?: return
                timerJob = scope.launch {
                    delay(duration - elapsed)
                    playNext()
                }
            }
            is GaplessEvent.Ended -> log("Ended: ${event.asset.id} [${event.playbackId}] cut ${event.cutId}")
            is GaplessEvent.Ready -> log("Ready: ${event.asset.id} after ${event.elapsedMs}ms")
            // The schedule cuts on the slot's duration; this only shows a clip ended before that.
            is GaplessEvent.Completed -> log("Completed: ${event.asset.id} [${event.playbackId}]")
            is GaplessEvent.PlaybackError -> {
                // The player already retried; this asset is done. Show the next one.
                Log.e(TAG, "${prefix}Error on ${event.asset.id}: ${event.message}")
                skipAhead()
            }
            is GaplessEvent.PreloadError -> {
                Log.e(TAG, "${prefix}PreloadError on ${event.asset.id}: ${event.message}")
                // If the cut we asked for failed, nothing else will move the schedule on.
                // A failed staged asset needs nothing: play() loads it again on its turn.
                if (event.asset.id == awaiting?.id) skipAhead()
            }
            is GaplessEvent.Preloading -> log("Preloading: ${event.asset.id}")
            is GaplessEvent.Recovered -> Log.w(
                TAG,
                prefix + "Recovered: ${event.asset.id} [${event.playbackId}] ${event.cause}, attempt ${event.attempt}" +
                    (if (event.otherDecoderOpen) ", with another decoder open" else "") + ": ${event.message}",
            )
            // A rejected clip also gets a PlaybackError, which moves the schedule on.
            is GaplessEvent.DecoderLimitReached -> Log.w(
                TAG,
                "${prefix}DecoderLimitReached: ${event.asset.id}, limit ${event.maxVideoDecoders}, " +
                    if (event.rejected) "not played" else "played over the limit",
            )
            is GaplessEvent.PreloadMissed ->
                Log.w(TAG, "${prefix}PreloadMissed: ${event.asset.id} took ${event.elapsedMs}ms")
        }
    }

    private fun nextAsset(): GaplessAsset = assets[index++ % assets.size]

    private fun playNext() {
        val next = nextAsset()
        awaiting = next
        controller.play(next)
    }

    // Moves past a failed asset. The pause keeps a playlist where everything fails from spinning.
    private fun skipAhead() {
        timerJob?.cancel()
        timerJob = scope.launch {
            delay(SKIP_DELAY_MS)
            playNext()
        }
    }

    private val GaplessEvent.asset: GaplessAsset
        get() = when (this) {
            is GaplessEvent.Started -> asset
            is GaplessEvent.Ended -> asset
            is GaplessEvent.Completed -> asset
            is GaplessEvent.PlaybackError -> asset
            is GaplessEvent.Preloading -> asset
            is GaplessEvent.PreloadMissed -> asset
            is GaplessEvent.PreloadError -> asset
            is GaplessEvent.DecoderLimitReached -> asset
            is GaplessEvent.Recovered -> asset
            is GaplessEvent.Ready -> asset
        }

    private val prefix = if (name.isEmpty()) "" else "[$name] "

    private fun log(message: String) = Log.d(TAG, prefix + message)

    private companion object {
        const val TAG = "GaplessPlayer"
        const val SKIP_DELAY_MS = 1_000L
        const val RESUME_SAVE_MS = 2_000L
    }
}

/** Where a playlist was: the asset on screen, and a video's position in it. */
interface ResumeStore {
    fun load(): Pair<String, Long>?
    fun save(assetId: String, positionMs: Long)
}
