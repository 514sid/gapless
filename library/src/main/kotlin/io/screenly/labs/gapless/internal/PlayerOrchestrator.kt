package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessEvent
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessPlacement
import io.screenly.labs.gapless.GaplessVideoConfig
import io.screenly.labs.gapless.GaplessWebConfig
import io.screenly.labs.gapless.internal.content.ContentStateMachine
import io.screenly.labs.gapless.internal.image.ImageStateMachine
import io.screenly.labs.gapless.internal.input.InputStateMachine
import io.screenly.labs.gapless.internal.video.DecoderBudget
import io.screenly.labs.gapless.internal.video.LargeVideoGuard
import io.screenly.labs.gapless.internal.video.LayerProbe
import io.screenly.labs.gapless.internal.video.DualVideoStateMachine
import io.screenly.labs.gapless.internal.web.WebStateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.UUID

internal sealed interface PlayerCommand {
    data class Prepare(val item: PlaybackItem) : PlayerCommand
    data class Play(val item: PlaybackItem) : PlayerCommand

    /** Take everything off the screen and drop what is staged. */
    data object Stop : PlayerCommand
}

internal enum class ActiveContent { NONE, VIDEO, IMAGE, WEB, INPUT, CONTENT }

/**
 * Routes [PlayerCommand]s to the per-media state machines.
 *
 * Commands are consumed from a single [Flow] on one coroutine, so prepare/play are processed
 * strictly in order and never overlap. The video engine lives for the whole lifetime; switching to image or web playback
 * clears its media so the decoder is released, but the engine is reused for the next video.
 */
internal class PlayerOrchestrator(
    context: Context,
    scope: CoroutineScope,
    commands: Flow<PlayerCommand>,
    private var videoConfig: GaplessVideoConfig = GaplessVideoConfig(),
    webConfig: GaplessWebConfig = GaplessWebConfig(),
    /** The video decoders this layer shares with the player's other layers. */
    private val decoderBudget: DecoderBudget? = null,
    /** The kinds of asset this layer plays. One of another kind is refused and reported. */
    private val allow: Set<GaplessAsset.Kind> = GaplessAsset.Kind.entries.toSet(),
    /**
     * Build the video engine, and its two ExoPlayers, with the orchestrator. Otherwise they are
     * built for the first video, so a layer that only shows a ticker or a logo never has them.
     */
    eagerVideo: Boolean = true,
    /** Whether video may be drawn on SurfaceViews: the player isn't rotated. */
    private val surfaceView: Boolean = false,
    /** The decoders for clips above 1080p this layer shares with the player's other layers. */
    private val largeGuard: LargeVideoGuard? = null,
    /** Where the video engine reports frames and cuts, for measuring playback. */
    private val diagnostics: LayerProbe? = null,
) {
    private val context = context

    /** Null until this layer plays video, and always in a layer that doesn't allow it. */
    var video: DualVideoStateMachine? by mutableStateOf(null)
        private set
    val image = ImageStateMachine(context, scope)
    val web = WebStateMachine(context, scope, webConfig)
    val input = InputStateMachine(context)
    val content = ContentStateMachine()

    /** How far the player is turned, in degrees clockwise. */
    private var rotation = 0

    var activeContent by mutableStateOf(ActiveContent.NONE)
        private set

    /**
     * The image or page a video on a SurfaceView has just replaced, still drawn over it. A staged
     * clip has no surface until its cut, so its first frame arrives a moment after; until then the
     * surface would show black, or the video before last.
     */
    var cover by mutableStateOf(ActiveContent.NONE)
        private set
    private val coverHandler = Handler(Looper.getMainLooper())

    // A prepare that arrived while a cover was up. Loading it at once could clear or reuse what
    // the cover is showing, so it waits the few hundred milliseconds until the cover goes.
    private var heldPrepare: PlaybackItem? = null

    private fun uncover() {
        coverHandler.removeCallbacksAndMessages(null)
        val covering = cover
        if (covering != ActiveContent.NONE) {
            cover = ActiveContent.NONE
            if (covering != activeContent) cleanup(covering)
        }
        heldPrepare?.let { held ->
            heldPrepare = null
            prepare(held)
        }
    }

    /**
     * A video on a SurfaceView that an image or a page has just replaced, still in place under it.
     * The surface leaves the screen at once when its view does, but the window frame that draws
     * the image or page can be a few frames behind, which would show as black.
     */
    var videoHold by mutableStateOf(false)
        private set
    private val holdHandler = Handler(Looper.getMainLooper())

    private fun endVideoHold() {
        holdHandler.removeCallbacksAndMessages(null)
        videoHold = false
    }

    // What replaced the video has been drawn; a couple of frames later the surface can go.
    private fun onReplacementShown() {
        if (videoHold) holdHandler.postDelayed(::endVideoHold, HOLD_AFTER_SHOWN_MS)
    }

    private var lastPreparedContent: ActiveContent = ActiveContent.NONE

    private var preparedPlaybackId: UUID? = null

    /**
     * Whether the item with [playbackId] has been staged and can render. Returns false until the
     * matching Prepare command has been processed, so a caller polling right after sending Prepare
     * never sees the previous item's readiness. Main thread only.
     */
    fun isReady(playbackId: UUID): Boolean {
        if (preparedPlaybackId != playbackId) return false
        return when (lastPreparedContent) {
            ActiveContent.IMAGE -> image.isPrepareComplete
            ActiveContent.WEB   -> web.pageCommitted
            ActiveContent.VIDEO -> video?.isNextReady == true
            // Nothing to stage: an input is tuned at its cut.
            ActiveContent.INPUT -> true
            ActiveContent.CONTENT -> content.isPrepareComplete
            ActiveContent.NONE  -> false
        }
    }

    private val commandJob: Job

    var onError: ((String) -> Unit)? = null
    var onPreloadError: ((assetId: String, message: String) -> Unit)? = null
    var onPreloadMissed: ((assetId: String, elapsedMs: Long) -> Unit)? = null

    /**
     * An item is on screen and its timeline is running. startedAt is the wall-clock time its
     * position was zero, or null for now.
     */
    var onShown: ((playbackId: UUID, startedAt: Long?) -> Unit)? = null

    /** A video on screen played to its end. */
    var onCompleted: ((playbackId: UUID) -> Unit)? = null

    /**
     * The video with [playbackId] needed a decoder beyond the [limit] the player's layers share.
     * [rejected] says it was refused instead of played; an error for it follows.
     */
    var onDecoderLimit: ((playbackId: UUID, limit: Int, rejected: Boolean) -> Unit)? = null

    /** A video was retried after a fault; see [GaplessEvent.Recovered]. */
    var onRecovered: ((playbackId: UUID, cause: GaplessEvent.Recovered.Cause, attempt: Int, otherDecoderOpen: Boolean, message: String) -> Unit)? = null

    init {
        if (eagerVideo && GaplessAsset.Kind.Video in allow) videoEngine()
        web.onError = { message -> onError?.invoke(message) }
        web.onPreloadError = { assetId, message -> onPreloadError?.invoke(assetId, message) }
        image.onError = { assetId, message -> onPreloadError?.invoke(assetId, message) }
        image.onPlaybackError = { message -> onError?.invoke(message) }
        image.onCompleted = { playbackId -> onCompleted?.invoke(playbackId) }
        image.onShown = { playbackId ->
            onShown?.invoke(playbackId, System.currentTimeMillis())
            onReplacementShown()
        }
        web.onShown = { playbackId ->
            onShown?.invoke(playbackId, System.currentTimeMillis())
            onReplacementShown()
        }
        content.onShown = { playbackId ->
            onShown?.invoke(playbackId, System.currentTimeMillis())
            onReplacementShown()
        }
        input.onError = { message -> onError?.invoke(message) }
        input.onShown = { playbackId ->
            onShown?.invoke(playbackId, System.currentTimeMillis())
            // The input's picture is on its surface; the asset it replaced can go.
            if (cover != ActiveContent.NONE) coverHandler.postDelayed(::uncover, UNCOVER_DELAY_MS)
        }

        commandJob = scope.launch {
            commands.collect { command -> dispatch(command) }
        }
    }

    private fun videoEngine(): DualVideoStateMachine =
        video ?: newVideoEngine().also { v ->
            v.onErrorCallback = { message -> onError?.invoke(message) }
            v.onPreloadErrorCallback = { assetId, message -> onPreloadError?.invoke(assetId, message) }
            v.onStartedCallback = { playbackId, startedAt ->
                onShown?.invoke(playbackId, startedAt)
                // The clip's picture is on its surface; give the window a couple of frames to
                // show it before the image or page that covers it goes.
                if (cover != ActiveContent.NONE) coverHandler.postDelayed(::uncover, UNCOVER_DELAY_MS)
            }
            v.onCompletedCallback = { playbackId -> onCompleted?.invoke(playbackId) }
            v.onRecoveredCallback = { playbackId, cause, attempt, otherOpen, message ->
                onRecovered?.invoke(playbackId, cause, attempt, otherOpen, message)
            }
            v.onOverLimitCallback = { playbackId ->
                decoderBudget?.let { onDecoderLimit?.invoke(playbackId, it.maxVideoDecoders, false) }
            }
            video = v
        }

    /** Settings that apply without new players; see [GaplessVideoConfig.withoutLiveSettings]. */
    fun updateVideoConfig(config: GaplessVideoConfig) {
        if (config == videoConfig) return
        videoConfig = config
        video?.updateConfig(config)
    }

    private fun newVideoEngine() =
        DualVideoStateMachine(context, videoConfig, decoderBudget, surfaceView, largeGuard, diagnostics)

    /** Why this layer won't take [item], or null when it will. */
    private fun refusal(item: PlaybackItem): String? {
        val kind = when (item) {
            is PlaybackItem.Video -> GaplessAsset.Kind.Video
            is PlaybackItem.Image -> GaplessAsset.Kind.Image
            is PlaybackItem.Web -> GaplessAsset.Kind.Web
            is PlaybackItem.Input -> GaplessAsset.Kind.Input
            is PlaybackItem.Content -> GaplessAsset.Kind.Content
        }
        if (kind !in allow) return "${kind.name} assets are not allowed in this layer"
        // A TvView is a SurfaceView, which can't be turned.
        if (item is PlaybackItem.Input && rotation != 0) return "A TV input can't be shown in a rotated player"
        return null
    }

    /**
     * Runs one command. A failure here would otherwise escape into the composition's scope and
     * crash the app, or end the collector and leave the player deaf to every later command, so it
     * is reported as an error for the item instead.
     */
    private fun dispatch(command: PlayerCommand) {
        try {
            when (command) {
                is PlayerCommand.Prepare -> prepare(command.item)
                is PlayerCommand.Play    -> play(command.item)
                PlayerCommand.Stop       -> stop()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailure(command, e)
        } catch (e: OutOfMemoryError) {
            reportFailure(command, e)
        }
    }

    private fun reportFailure(command: PlayerCommand, error: Throwable) {
        val message = "Player failed: ${error.message ?: error.javaClass.simpleName}"
        Log.e(TAG, message, error)
        when (command) {
            is PlayerCommand.Prepare -> {
                if (preparedPlaybackId == command.item.playbackId) preparedPlaybackId = null
                onPreloadError?.invoke(command.item.assetId, message)
            }
            is PlayerCommand.Play -> onError?.invoke(message)
            // The controller has already forgotten its assets; there is none to report against.
            PlayerCommand.Stop -> Unit
        }
    }

    /** How far the player is turned, in degrees clockwise, for the pages it loads. */
    fun updateRotation(degrees: Int) {
        rotation = degrees
        web.pageRotation = degrees
    }

    /** The size content is shown at, after rotation. */
    fun updateContainerSize(width: Int, height: Int) {
        image.updateContainerSize(width, height)
    }

    private fun prepare(item: PlaybackItem) {
        if (preparedPlaybackId == item.playbackId) return
        if (cover != ActiveContent.NONE) {
            heldPrepare = item
            return
        }
        refusal(item)?.let { message ->
            // Nothing is loaded and what is on screen stays.
            Log.w(TAG, "${item.assetId}: $message")
            onPreloadError?.invoke(item.assetId, message)
            return
        }
        preparedPlaybackId = item.playbackId

        when (item) {
            is PlaybackItem.Video -> {
                if (activeContent != ActiveContent.CONTENT) content.clear()
                if (activeContent != ActiveContent.IMAGE) image.clear()
                if (activeContent != ActiveContent.WEB) web.clear()
                videoEngine().prepare(item)
                lastPreparedContent = ActiveContent.VIDEO
            }
            is PlaybackItem.Image -> {
                if (activeContent != ActiveContent.CONTENT) content.clear()
                if (activeContent != ActiveContent.WEB) web.clear()
                if (activeContent != ActiveContent.VIDEO) clearVideo()
                image.prepare(item)
                lastPreparedContent = ActiveContent.IMAGE
            }
            is PlaybackItem.Web -> {
                if (activeContent != ActiveContent.CONTENT) content.clear()
                if (activeContent != ActiveContent.IMAGE) image.clear()
                if (activeContent != ActiveContent.VIDEO) clearVideo()
                web.prepare(item)
                lastPreparedContent = ActiveContent.WEB
            }
            is PlaybackItem.Input -> {
                if (activeContent != ActiveContent.CONTENT) content.clear()
                if (activeContent != ActiveContent.IMAGE) image.clear()
                if (activeContent != ActiveContent.WEB) web.clear()
                if (activeContent != ActiveContent.VIDEO) clearVideo()
                lastPreparedContent = ActiveContent.INPUT
            }
            is PlaybackItem.Content -> {
                if (activeContent != ActiveContent.IMAGE) image.clear()
                if (activeContent != ActiveContent.WEB) web.clear()
                if (activeContent != ActiveContent.VIDEO) clearVideo()
                content.prepare(item)
                lastPreparedContent = ActiveContent.CONTENT
            }
        }
    }

    private fun play(item: PlaybackItem) {
        refusal(item)?.let { message ->
            Log.w(TAG, "${item.assetId}: $message")
            onError?.invoke(message)
            return
        }
        if (item is PlaybackItem.Video && decoderBudget != null && !videoEngine().canPlay(item.playbackId)) {
            // Checked before anything on screen is touched, so the layer keeps what it shows.
            val limit = decoderBudget.maxVideoDecoders
            val message = "No video decoder is free: all $limit allowed by maxVideoDecoders are in use"
            Log.w(TAG, "${item.assetId}: $message")
            videoEngine().dropStaged(item.playbackId)
            if (preparedPlaybackId == item.playbackId) preparedPlaybackId = null
            onDecoderLimit?.invoke(item.playbackId, limit, true)
            onError?.invoke(message)
            return
        }
        if (preparedPlaybackId == item.playbackId) preparedPlaybackId = null

        uncover()
        endVideoHold()
        val previous = activeContent

        when (item) {
            is PlaybackItem.Video -> {
                val engine = videoEngine()
                if (!engine.isNextReady) reportMissed(item)
                engine.play(item)
                activeContent = ActiveContent.VIDEO
            }
            is PlaybackItem.Image -> {
                if (!image.isPrepareComplete) reportMissed(item)
                image.play(item)
                activeContent = ActiveContent.IMAGE
            }
            is PlaybackItem.Web -> {
                if (!web.pageCommitted) reportMissed(item)
                web.play(item)
                activeContent = ActiveContent.WEB
            }
            is PlaybackItem.Input -> {
                input.play(item)
                activeContent = ActiveContent.INPUT
            }
            is PlaybackItem.Content -> {
                if (!content.isPrepareComplete) reportMissed(item)
                content.play(item)
                activeContent = ActiveContent.CONTENT
            }
        }

        if (previous == activeContent) return
        if (activeContent == ActiveContent.INPUT && previous != ActiveContent.NONE) {
            // Tuning takes most of a second; what the layer showed stays until the picture comes.
            cover = previous
            coverHandler.postDelayed(::uncover, INPUT_UNCOVER_TIMEOUT_MS)
        } else if (surfaceView && activeContent == ActiveContent.VIDEO && previous != ActiveContent.NONE) {
            cover = previous
            coverHandler.postDelayed(::uncover, UNCOVER_TIMEOUT_MS)
        } else {
            if (surfaceView && previous == ActiveContent.VIDEO) {
                videoHold = true
                holdHandler.postDelayed(::endVideoHold, HOLD_TIMEOUT_MS)
            }
            cleanup(previous)
        }
    }

    /** Ends whatever is playing or staged: the video and its sound, a page and its refresh, an image. */
    private fun stop() {
        heldPrepare = null
        uncover()
        endVideoHold()
        preparedPlaybackId = null
        lastPreparedContent = ActiveContent.NONE
        activeContent = ActiveContent.NONE
        video?.clear()
        image.clear()
        web.clear()
        input.clear()
        content.clear()
    }

    /**
     * Frees the video engine while something else is staged. A video that has only just been
     * replaced is still on its SurfaceView under [videoHold], and clearing it now would blank the
     * surface and lay it out afresh in view; it has been retired, which frees it once it is gone.
     */
    private fun clearVideo() {
        if (!videoHold) video?.clear()
    }

    private fun cleanup(kind: ActiveContent) {
        when (kind) {
            ActiveContent.VIDEO -> video?.retire()
            ActiveContent.IMAGE -> image.clear()
            ActiveContent.WEB   -> web.clear()
            ActiveContent.INPUT -> input.clear()
            ActiveContent.CONTENT -> this.content.clear()
            ActiveContent.NONE  -> Unit
        }
    }

    private fun reportMissed(item: PlaybackItem) {
        onPreloadMissed?.invoke(item.assetId, System.currentTimeMillis() - item.preparedAt)
    }

    /** The video on screen and how far into it it is, or null when no video is. */
    fun videoPosition(): Pair<UUID, Long>? =
        if (activeContent == ActiveContent.VIDEO) video?.position() else null

    fun release() {
        // Stop consuming the controller's commands; a replacement orchestrator takes over.
        commandJob.cancel()
        coverHandler.removeCallbacksAndMessages(null)
        holdHandler.removeCallbacksAndMessages(null)
        video?.release()
        web.release()
        image.clear()
        input.clear()
        content.clear()
    }

    private companion object {
        const val TAG = "GaplessPlayer"
        const val UNCOVER_DELAY_MS = 400L
        const val UNCOVER_TIMEOUT_MS = 1_500L
        // An input that hasn't shown a picture by now is reported; its cover goes a little before.
        const val INPUT_UNCOVER_TIMEOUT_MS = 8_000L
        const val HOLD_AFTER_SHOWN_MS = 100L
        // Shorter than the engine keeps a retired clip's picture, so the hold never shows it stopped.
        const val HOLD_TIMEOUT_MS = 400L
    }
}