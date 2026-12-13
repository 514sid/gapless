@file:OptIn(GaplessDiagnosticsApi::class)

package io.screenly.labs.gapless

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import io.screenly.labs.gapless.internal.video.DecoderBudget
import io.screenly.labs.gapless.internal.video.LargeVideoGuard
import io.screenly.labs.gapless.internal.video.LayerProbe
import io.screenly.labs.gapless.internal.web.WebPlayer
import java.util.UUID

/**
 * Renders whatever [controller] is playing.
 *
 * The players behind it (ExoPlayer, WebView, image slots) live as long as this composable. A
 * change to [GaplessVideoConfig.stallTimeoutMs], [GaplessVideoConfig.hardCuts],
 * [GaplessVideoConfig.reuseDecoder] or [GaplessVideoConfig.playBeyondDecoderCapabilities] applies
 * to the running players, from the next clip or cut, with no event. Any other change to
 * [videoConfig], or to [webConfig] or a layer's [layerKinds], rebuilds them. Each layer then
 * starts again what it was playing, or the asset a [GaplessController.play] was waiting for, and
 * cuts to it as soon as it can show: a [GaplessEvent.Started] follows, with a new playback id. A
 * video that was on screen goes on from where it was, on the same timeline when it had one; a
 * page reloads. The layer is blank until then. A layer's staged asset is staged again.
 *
 * When this composable leaves the composition, playback stops, with no event. A player composed
 * later for the same controller resumes it the same way, unless the controller was given another
 * command in between.
 *
 * Use one [GaplessPlayer] per controller. Two players on the same controller would split its
 * commands between them. One player shows several things at once when its assets are in different
 * layers ([GaplessAsset.layer]) and placed apart ([GaplessAsset.placement]).
 *
 * @param rotation Turns everything the player shows, placements included.
 * @param layerKinds The kinds of asset each layer plays; a layer not named plays all of them. An
 * asset of another kind is not loaded: it is reported as a [GaplessEvent.PreloadError] from
 * [GaplessController.prepareNext] and a [GaplessEvent.PlaybackError] from [GaplessController.play].
 * A layer that doesn't play video creates no video players and uses none of
 * [GaplessVideoConfig.maxVideoDecoders]. Changing a layer's kinds rebuilds that layer's players.
 */
@Composable
public fun GaplessPlayer(
    controller: GaplessController,
    modifier: Modifier = Modifier,
    rotation: GaplessRotation = GaplessRotation.Deg0,
    videoConfig: GaplessVideoConfig = GaplessVideoConfig(),
    webConfig: GaplessWebConfig = GaplessWebConfig(),
    layerKinds: Map<Int, Set<GaplessAsset.Kind>> = emptyMap(),
) {
    Player(controller, modifier, rotation, videoConfig, webConfig, layerKinds, diagnostics = null)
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
    layerKinds: Map<Int, Set<GaplessAsset.Kind>> = emptyMap(),
) {
    Player(controller, modifier, rotation, videoConfig, webConfig, layerKinds, diagnostics)
}

@Composable
private fun Player(
    controller: GaplessController,
    modifier: Modifier,
    rotation: GaplessRotation,
    videoConfig: GaplessVideoConfig,
    webConfig: GaplessWebConfig,
    layerKinds: Map<Int, Set<GaplessAsset.Kind>>,
    diagnostics: GaplessDiagnostics?,
) {
    val layers by controller.layers.collectAsState()
    // One count of decoders for every layer of this player.
    val decoderBudget = remember(videoConfig.maxVideoDecoders, videoConfig.rejectOverDecoderLimit) {
        videoConfig.maxVideoDecoders?.let { DecoderBudget(it, videoConfig.rejectOverDecoderLimit) }
    }
    // One count, too, of the decoders held for clips above 1080p.
    val largeGuard = remember(videoConfig.maxLargeVideoDecoders) { videoConfig.maxLargeVideoDecoders?.let { LargeVideoGuard(it) } }

    Box(modifier = modifier) {
        RotatedContainer(rotation = rotation.degrees) {
            // Lowest layer first, so higher ones are drawn over it. Keyed by layer, so adding one
            // doesn't rebuild the players of the others.
            for ((layer, layerController) in layers.entries.sortedBy { it.key }) {
                key(layer) {
                    PlayerLayer(
                        controller = layerController,
                        pageRotation = rotation.degrees,
                        videoConfig = videoConfig,
                        webConfig = webConfig,
                        decoderBudget = decoderBudget,
                        largeGuard = largeGuard,
                        allow = layerKinds[layer] ?: AllKinds,
                        eagerVideo = layer == 0,
                        // A SurfaceView can't be turned, so a rotated player draws on TextureViews.
                        surfaceView = videoConfig.surfaceView && rotation == GaplessRotation.Deg0,
                        diagnostics = remember(diagnostics, layer) { diagnostics?.let { LayerProbe(it, layer) } },
                    )
                }
            }
        }
    }
}

private val AllKinds: Set<GaplessAsset.Kind> = GaplessAsset.Kind.entries.toSet()

/** One layer of the player: the video, image and web slots that one layer's controller drives. */
@Composable
private fun PlayerLayer(
    controller: GaplessController,
    pageRotation: Int,
    videoConfig: GaplessVideoConfig,
    webConfig: GaplessWebConfig,
    decoderBudget: DecoderBudget?,
    largeGuard: LargeVideoGuard?,
    allow: Set<GaplessAsset.Kind>,
    eagerVideo: Boolean,
    surfaceView: Boolean,
    diagnostics: LayerProbe?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Settings that apply to running players don't build new ones; see updateVideoConfig below.
    val buildConfig = videoConfig.withoutLiveSettings()
    val orchestrator = remember(controller, context, buildConfig, webConfig, decoderBudget, largeGuard, allow, surfaceView, diagnostics) {
        PlayerOrchestrator(context, scope, controller.commands, videoConfig, webConfig, decoderBudget, allow, eagerVideo, surfaceView, largeGuard, diagnostics).also { o ->
            o.onError = { message -> controller.onPlaybackError(message) }
            o.onPreloadError = { assetId, message -> controller.onPreloadError(assetId, message) }
            o.onPreloadMissed = { assetId, elapsedMs -> controller.onPreloadMissed(assetId, elapsedMs) }
            o.onShown = { playbackId, startedAt -> controller.onShown(playbackId, startedAt) }
            o.onCompleted = { playbackId -> controller.onCompleted(playbackId) }
            o.onDecoderLimit = { playbackId, limit, rejected -> controller.onDecoderLimit(playbackId, limit, rejected) }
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
            // Only this layer: the controller of layer 0 is the one whose stop() stops them all.
            controller.onPlayerDetached(resumeAt)
        }
    }

    SideEffect { orchestrator.updateRotation(pageRotation) }
    SideEffect { orchestrator.updateVideoConfig(videoConfig) }

    // Measured inside the rotation, so a 90 or 270 degree player reports the swapped size that
    // images are actually laid out at, and preloads decode at that size.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { size -> orchestrator.updateContainerSize(size.width, size.height) }
    ) {
        val active = orchestrator.activeContent
        val cover = orchestrator.cover

        // First, so whatever covers it while it tunes is drawn over it.
        InputPlayer(orchestrator.input, Modifier.fillMaxSize())

        // Each kind is see-through unless it is what the layer shows, and then only its asset's
        // placement is painted, so the layers below show everywhere else.
        // Keyed by the engine: a rebuilt one has its own views, which an AndroidView composed
        // for the old engine would never put on screen.
        orchestrator.video?.let { engine ->
            key(engine) {
                engine.Content(
                    modifier = Modifier.fillMaxSize(),
                    visible = active == ActiveContent.VIDEO || cover == ActiveContent.VIDEO || orchestrator.videoHold,
                )
            }
        }

        ImagePlayer(
            state = orchestrator.image.renderState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = if (active == ActiveContent.IMAGE || cover == ActiveContent.IMAGE) 1f else 0f },
            visible = active == ActiveContent.IMAGE || cover == ActiveContent.IMAGE,
            onDisplayError = orchestrator.image::onDisplayError,
            onDisplayed = orchestrator.image::onDisplayed,
            onAnimationEnd = orchestrator.image::onAnimationEnd,
        )

        ContentPlayer(
            machine = orchestrator.content,
            visible = active == ActiveContent.CONTENT || cover == ActiveContent.CONTENT,
            modifier = Modifier.fillMaxSize(),
        )

        WebPlayer(
            state = orchestrator.web.renderState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = if (active == ActiveContent.WEB || cover == ActiveContent.WEB) 1f else 0f }
        )
    }
}
