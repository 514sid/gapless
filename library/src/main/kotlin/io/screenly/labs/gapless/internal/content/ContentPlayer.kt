package io.screenly.labs.gapless.internal.content

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import io.screenly.labs.gapless.internal.placed

/**
 * The app's content for a player, in two slots. The slot not on screen stays composed at zero
 * alpha, so content staged there is laid out before its cut.
 *
 * @param visible Whether app content is what the player shows.
 */
@Composable
internal fun ContentPlayer(machine: ContentStateMachine, visible: Boolean, modifier: Modifier = Modifier) {
    val state = machine.renderState
    Box(modifier) {
        state.slots.forEachIndexed { index, slot ->
            if (slot == null) return@forEachIndexed
            key(slot.playbackId) {
                val shown = visible && index == state.activeSlot && state.showing == slot.playbackId
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = if (shown) 1f else 0f }
                        .placed(slot.framing.placement)
                        .background(Color(slot.framing.backgroundColor))
                        .clipToBounds()
                        .onPlaced { machine.onLaidOut(slot.playbackId) }
                ) {
                    slot.content()
                }
                if (shown) {
                    LaunchedEffect(slot.playbackId) {
                        // The frame that draws it, then the one after: it is on screen by then.
                        withFrameNanos { }
                        withFrameNanos { }
                        machine.onDrawn(slot.playbackId)
                    }
                }
            }
        }
    }
}
