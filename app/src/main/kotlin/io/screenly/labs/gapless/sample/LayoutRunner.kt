package io.screenly.labs.gapless.sample

import android.util.Log
import io.screenly.labs.gapless.ExperimentalGaplessApi
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Loops through [layouts], each a whole screen: one asset per player in [controllers], in the same
 * order, or null for a player that shows nothing in that layout. The players change together.
 *
 * Each change is the recipe from the reference: the assets that change are staged with
 * prepareNext, their Ready events awaited, and every player then cut with the same start time.
 * An asset already on screen in its player is left playing, and a player with nothing in the
 * new layout is stopped at that time.
 */
@OptIn(ExperimentalGaplessApi::class)
class LayoutRunner(
    private val scope: CoroutineScope,
    private val controllers: List<GaplessController>,
    private val layouts: List<List<GaplessAsset?>>,
    private val holdMs: Long,
) {
    fun start() {
        controllers.forEachIndexed { player, controller ->
            scope.launch {
                controller.events.collect { event ->
                    when (event) {
                        is GaplessEvent.Started ->
                            Log.d(TAG, "Started: ${event.asset.id} player $player at ${event.timestamp}")
                        is GaplessEvent.Ended -> Log.d(TAG, "Ended: ${event.asset.id} player $player")
                        is GaplessEvent.PreloadError -> Log.e(TAG, "PreloadError on ${event.asset.id}: ${event.message}")
                        is GaplessEvent.PlaybackError -> Log.e(TAG, "Error on ${event.asset.id}: ${event.message}")
                        is GaplessEvent.PreloadMissed ->
                            Log.w(TAG, "PreloadMissed: ${event.asset.id} took ${event.elapsedMs}ms")
                        else -> Unit
                    }
                }
            }
        }
        scope.launch {
            var index = 0
            var cutAt = System.currentTimeMillis() + PRELOAD_MS
            change(layouts[0], cutAt)
            while (true) {
                index = (index + 1) % layouts.size
                cutAt += holdMs
                delay(cutAt - PRELOAD_MS - System.currentTimeMillis())
                Log.d(TAG, "Layout ${index + 1}: ${layouts[index].map { it?.id }}")
                change(layouts[index], cutAt)
            }
        }
    }

    /** Stages what changes in [layout], waits for it to be ready, and cuts every player at [cutAt]. */
    private suspend fun change(layout: List<GaplessAsset?>, cutAt: Long) {
        val changing = controllers.indices.filter { player ->
            val asset = layout.getOrNull(player)
            asset != null && asset != controllers[player].currentState.value?.asset
        }
        // Subscribed before staging, so a Ready that comes at once isn't missed.
        val ready = changing.map { player ->
            val asset = layout[player]!!
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                controllers[player].events.first { it is GaplessEvent.Ready && it.asset == asset }
            }
        }
        changing.forEach { player -> controllers[player].prepareNext(layout[player]!!) }
        // Cut on time whatever is ready: a player whose asset isn't cuts as soon as it is.
        withTimeoutOrNull(cutAt - System.currentTimeMillis()) { ready.forEach { it.join() } }
        ready.forEach { it.cancel() }
        changing.forEach { player -> controllers[player].play(layout[player]!!, startAtMs = cutAt) }
        val emptied = controllers.indices.filter { layout.getOrNull(it) == null && controllers[it].currentState.value != null }
        if (emptied.isNotEmpty()) {
            delay(cutAt - System.currentTimeMillis())
            emptied.forEach { controllers[it].stop() }
        }
    }

    private companion object {
        const val TAG = "GaplessPlayer"
        const val PRELOAD_MS = 2_000L
    }
}
