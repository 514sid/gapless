@file:OptIn(GaplessDiagnosticsApi::class)

package io.screenly.labs.gapless

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.onSizeChanged
import io.screenly.labs.gapless.internal.content.ContentPlayer
import io.screenly.labs.gapless.internal.input.InputPlayer
import io.screenly.labs.gapless.internal.ActiveContent
import io.screenly.labs.gapless.internal.PlayerOrchestrator
import io.screenly.labs.gapless.internal.RotatedContainer
import io.screenly.labs.gapless.internal.image.ImagePlayer
import io.screenly.labs.gapless.internal.video.VideoProbe
import io.screenly.labs.gapless.internal.web.WebPlayer
import java.util.UUID

/**
 * Renders whatever [controller] is playing.
 *
 * The players behind it (ExoPlayer, WebView, image slots) live as long as this composable. A
 * change to [GaplessVideoConfig.stallTimeoutMs], [GaplessVideoConfig.reuseDecoder] or
 * [GaplessVideoConfig.playBeyondDecoderCapabilities] applies to the running players, from the next
 * clip or cut, with no event, and so does a new limit set on [decoders]. Any other change to
 * [videoConfig], or to [webConfig] or [decoders] itself, rebuilds them. The player then starts
 * again what it was playing, or the asset a [GaplessController.play] was waiting for, and cuts to
 * it as soon as it can show: a [GaplessEvent.Started] follows, with a new playback id. A video
 * that was on screen goes on from where it was, on the same timeline when it had one; a page
 * reloads. The player is blank until then. Its staged asset is staged again.
 *
 * When this composable leaves the composition, playback stops, with no event. A player composed
 * later for the same controller resumes it the same way, unless the controller was given another
 * command in between.
 *
 * Use one [GaplessPlayer] per controller. Two players on the same controller would split its
 * commands between them. For several things on screen at once, use a controller and a player for
 * each, laid out with Compose, and give them all the same [decoders].
 *
 * @param rotation Turns everything the player shows, placements included.
 * @param decoders The video decoders this player shares with the other players given the same
 * instance. Null gives the player its own, with the defaults of [GaplessDecoders].
 */
@Composable
public fun GaplessPlayer(
    controller: GaplessController,
    modifier: Modifier = Modifier,
    rotation: GaplessRotation = GaplessRotation.Deg0,
    videoConfig: GaplessVideoConfig = GaplessVideoConfig(),
    webConfig: GaplessWebConfig = GaplessWebConfig(),
    decoders: GaplessDecoders? = null,
) {
    Player(controller, modifier, rotation, videoConfig, webConfig, decoders, diagnostics = null)
}

/**
 * The same [GaplessPlayer], reporting every video frame, cut and decoder count to [diagnostics],
 * for measuring playback. Changing [diagnostics] rebuilds the players.
 */
@GaplessDiagnosticsApi
@Composable
public fun GaplessPlayer(
    controller: GaplessController,
    diagnostics: GaplessDiagnostics,
    modifier: Modifier = Modifier,
    rotation: GaplessRotation = GaplessRotation.Deg0,
    videoConfig: GaplessVideoConfig = GaplessVideoConfig(),
    webConfig: GaplessWebConfig = GaplessWebConfig(),
    decoders: GaplessDecoders? = null,
) {
    Player(controller, modifier, rotation, videoConfig, webConfig, decoders, diagnostics)
}

@Composable
private fun Player(
    controller: GaplessController,
    modifier: Modifier,
    rotation: GaplessRotation,
    videoConfig: GaplessVideoConfig,
    webConfig: GaplessWebConfig,
    sharedDecoders: GaplessDecoders?,
    diagnostics: GaplessDiagnostics?,
) {
    val decoders = sharedDecoders ?: remember { GaplessDecoders() }
    val probe = remember(diagnostics) { diagnostics?.let { VideoProbe(it) } }
    // A SurfaceView can't be turned, so a rotated player draws on TextureViews.
    val surfaceView = videoConfig.surfaceView && rotation == GaplessRotation.Deg0
    val pageRotation = rotation.degrees
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Settings that apply to running players don't build new ones; see updateVideoConfig below.
    val buildConfig = videoConfig.withoutLiveSettings()
    val orchestrator = remember(controller, context, buildConfig, webConfig, decoders, surfaceView, probe) {
        PlayerOrchestrator(context, scope, controller.commands, videoConfig, webConfig, decoders.budget, surfaceView = surfaceView, largeGuard = decoders.largeGuard, diagnostics = probe).also { o ->
            o.onError = { message -> controller.onPlaybackError(message) }
            o.onPreloadError = { assetId, message -> controller.onPreloadError(assetId, message) }
            o.onPreloadMissed = { assetId, elapsedMs -> controller.onPreloadMissed(assetId, elapsedMs) }
            o.onShown = { playbackId, startedAt -> controller.onShown(playbackId, startedAt) }
            o.onCompleted = { playbackId -> controller.onCompleted(playbackId) }
            o.onDecoderLimit = { playbackId, limit -> controller.onDecoderLimit(playbackId, limit) }
            o.onRecovered = { playbackId, cause, attempt, otherOpen, message ->
                controller.onRecovered(playbackId, cause, attempt, otherOpen, message)
            }
        }
    }

    DisposableEffect(orchestrator) {
        val isReady: (UUID) -> Boolean = orchestrator::isReady
        controller.isReadyProvider = isReady
        val position: () -> Pair<UUID, Long>? = orchestrator::videoPosition
        controller.positionProvider = position
        controller.onPlayerAttached()
        onDispose {
            // The controller can outlive this composable (e.g. in a ViewModel); don't let it keep
            // the released orchestrator, and through it the Context and WebViews, reachable.
            if (controller.isReadyProvider === isReady) controller.isReadyProvider = null
            if (controller.positionProvider === position) controller.positionProvider = null
            // Read before the players go, so the next ones resume the video where it was.
            val resumeAt = orchestrator.videoPosition()
            orchestrator.release()
            controller.onPlayerDetached(resumeAt)
        }
    }

    SideEffect { orchestrator.updateRotation(pageRotation) }
    SideEffect { orchestrator.updateVideoConfig(videoConfig) }

    Box(modifier = modifier) {
        // Keyed by the orchestrator: a rebuilt one has its own engines and views, which views
        // composed for the old one would never put on screen.
        key(orchestrator) {
            RotatedContainer(rotation = rotation.degrees) {
                // Measured inside the rotation, so a 90 or 270 degree player reports the swapped size that
                // images are actually laid out at, and preloads decode at that size.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { size -> orchestrator.updateContainerSize(size.width, size.height) }
                ) {
                    val active = orchestrator.activeContent
                    val cover = orchestrator.cover
                    fun shows(kind: ActiveContent) = active == kind || cover == kind

                    // First, so whatever covers it while it tunes is drawn over it.
                    InputPlayer(orchestrator.input, Modifier.fillMaxSize())

                    // Each kind is see-through unless it is what the player shows, and then only its asset's
                    // placement is painted, so whatever is behind the player shows everywhere else.
                    orchestrator.video.Content(
                        modifier = Modifier.fillMaxSize(),
                        visible = shows(ActiveContent.VIDEO) || orchestrator.videoHold,
                    )

                    ImagePlayer(
                        state = orchestrator.image.renderState,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = if (shows(ActiveContent.IMAGE)) 1f else 0f },
                        visible = shows(ActiveContent.IMAGE),
                        onDisplayError = orchestrator.image::onDisplayError,
                        onDisplayed = orchestrator.image::onDisplayed,
                        onAnimationEnd = orchestrator.image::onAnimationEnd,
                    )

                    ContentPlayer(
                        machine = orchestrator.content,
                        visible = shows(ActiveContent.CONTENT),
                        modifier = Modifier.fillMaxSize(),
                    )

                    WebPlayer(
                        state = orchestrator.web.renderState,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = if (shows(ActiveContent.WEB)) 1f else 0f }
                    )
                }
            }
        }
    }
}
