package io.screenly.labs.gapless.internal.input

import android.media.tv.TvContract
import android.media.tv.TvView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.fitted
import io.screenly.labs.gapless.internal.placed

/**
 * The TV input a layer shows, in a [TvView]. A TvView is a SurfaceView, so it is only composed
 * while an input is shown: composed, it would cut its area out of the layers below even when idle.
 */
@Composable
internal fun InputPlayer(machine: InputStateMachine, modifier: Modifier = Modifier) {
    val state = machine.renderState ?: return
    val current by rememberUpdatedState(state)
    Box(
        modifier = modifier
            .placed(state.framing.placement)
            .background(Color(state.framing.backgroundColor))
            .clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        // One TvView per input: playing the same input again keeps it tuned.
        key(state.inputId) {
            var size by remember { mutableStateOf<ContentSize?>(null) }
            AndroidView(
                modifier = Modifier.fitted(size, state.framing.fit),
                factory = { context ->
                    TvView(context).apply {
                        setCallback(object : TvView.TvInputCallback() {
                            override fun onVideoAvailable(inputId: String) =
                                machine.onVideoAvailable(current.playbackId)

                            override fun onVideoUnavailable(inputId: String, reason: Int) =
                                machine.onVideoUnavailable(current.playbackId, reason)

                            override fun onVideoSizeChanged(inputId: String, width: Int, height: Int) {
                                size = ContentSize.of(width, height)
                            }

                            override fun onConnectionFailed(inputId: String) =
                                machine.onConnectionFailed(current.playbackId, "the connection failed")

                            override fun onDisconnected(inputId: String) =
                                machine.onConnectionFailed(current.playbackId, "the input service disconnected")
                        })
                        setStreamVolume(state.volume)
                        tune(state.inputId, TvContract.buildChannelUriForPassthroughInput(state.inputId))
                    }
                },
                update = { it.setStreamVolume(current.volume) },
                onRelease = { it.reset() },
            )
        }
    }
}
