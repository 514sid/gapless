package io.screenly.labs.gapless.internal.content

import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import java.util.UUID

/** One slot's app content: the composable, for which playback, and where it goes. */
internal data class ContentSlotState(
    val playbackId: UUID,
    val content: @Composable () -> Unit,
    val framing: Framing,
)

/**
 * Two slots, as for images: the next content is composed out of sight in the slot not on screen,
 * so the cut to it shows a laid-out frame. [showing] is the playback the active slot is for.
 */
internal data class ContentPlayerState(
    val slots: List<ContentSlotState?> = listOf(null, null),
    val activeSlot: Int = 0,
    val showing: UUID? = null,
)

/** Shows the app's own composables as assets; see [io.screenly.labs.gapless.GaplessAsset.Content]. */
@MainThread
internal class ContentStateMachine {
    var renderState by mutableStateOf(ContentPlayerState())
        private set

    /** The content with this playback id is on screen. */
    var onShown: ((UUID) -> Unit)? = null

    private var staged: UUID? = null
    private val laidOut = LinkedHashSet<UUID>()
    private var reported: UUID? = null

    /** The staged content has been composed and laid out, out of sight. */
    val isPrepareComplete: Boolean
        get() = staged?.let { it in laidOut } == true

    private val inactiveSlot: Int
        get() = 1 - renderState.activeSlot

    fun prepare(item: PlaybackItem.Content) {
        staged = item.playbackId
        renderState = renderState.withSlot(inactiveSlot, ContentSlotState(item.playbackId, item.content, item.framing))
    }

    fun play(item: PlaybackItem.Content) {
        var state = renderState
        val slot = inactiveSlot
        if (state.slots[slot]?.playbackId != item.playbackId) {
            state = state.withSlot(slot, ContentSlotState(item.playbackId, item.content, item.framing))
        }
        staged = null
        renderState = state.copy(activeSlot = slot, showing = item.playbackId)
    }

    fun clear() {
        renderState = ContentPlayerState()
        staged = null
        laidOut.clear()
        reported = null
    }

    /** A slot's content has been composed and laid out. */
    fun onLaidOut(playbackId: UUID) {
        if (!laidOut.add(playbackId)) return
        while (laidOut.size > 4) laidOut.remove(laidOut.first())
    }

    /** The active slot's content has been drawn on screen. */
    fun onDrawn(playbackId: UUID) {
        val state = renderState
        if (state.showing != playbackId || reported == playbackId) return
        reported = playbackId
        // The content cut away from has no more use, unless the next one has already been staged there.
        val other = 1 - state.activeSlot
        if (state.slots[other]?.playbackId != staged) renderState = state.withSlot(other, null)
        onShown?.invoke(playbackId)
    }

    private fun ContentPlayerState.withSlot(slot: Int, value: ContentSlotState?) =
        copy(slots = slots.toMutableList().also { it[slot] = value })
}
