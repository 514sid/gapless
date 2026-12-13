package io.screenly.labs.gapless

import androidx.annotation.MainThread
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import io.screenly.labs.gapless.internal.sameAs
import io.screenly.labs.gapless.internal.PlayerCommand
import io.screenly.labs.gapless.internal.CutLead
import io.screenly.labs.gapless.internal.VideoTimeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Drives playback: the host prepares the next asset, then asks to play it on its own schedule.
 *
 * Assets play in layers ([GaplessAsset.layer]): each layer shows one asset at a time and has its own
 * next asset, so [prepareNext] and [play] act on the asset's layer and leave the others playing.
 * [events] reports every layer; an event's asset says which.
 *
 * Every public call ([start], [prepareNext], [play], [stop]) is turned into an internal intent and
 * processed by a single coroutine, so the controller's state and the [PlayerCommand]s it emits are
 * always handled in the exact order the calls arrived — even when, for example, a `play` and a
 * `prepareNext` for the following asset are issued back-to-back. Timing (the initial preload window
 * and any wait-for-ready) runs in a cancellable child job tagged with a generation, so a newer
 * intent always supersedes an older, in-flight transition instead of racing it.
 *
 * The public methods are safe to call from any thread. Readiness checks against the player always
 * run on the main thread, whatever dispatcher [scope] uses.
 *
 * @param preloadMs How long [start] buffers the first asset before showing it.
 * @param readyTimeoutMs Upper bound on how long [play] waits for an asset that was not staged with
 * [prepareNext] to become ready. When it runs out the cut happens anyway and
 * [GaplessEvent.PreloadMissed] is emitted.
 */
public class GaplessController(
    private val scope: CoroutineScope,
    public val preloadMs: Long = 2_000L,
    public val readyTimeoutMs: Long = 10_000L,
) {
    /** The clock start times given to [play] are on. */
    private var clock: GaplessClock = GaplessClock.Wall

    /**
     * A controller whose [play] start times are given on [clock], such as a clock synchronized
     * between devices that play in step. Experimental: see [ExperimentalGaplessApi].
     */
    @ExperimentalGaplessApi
    public constructor(
        scope: CoroutineScope,
        preloadMs: Long = 2_000L,
        readyTimeoutMs: Long = 10_000L,
        clock: GaplessClock,
    ) : this(scope, preloadMs, readyTimeoutMs) {
        this.clock = clock
    }

    /**
     * Layers other than 0. Each is run by a controller of its own, with its own staged asset and
     * its own commands for the player, and reports its events through this one.
     */
    private val layerControllers = java.util.concurrent.ConcurrentHashMap<Int, GaplessController>()

    /** True for a controller that runs one layer of another. It has no layers of its own. */
    private var isLayer = false

    @Volatile private var closed = false

    private val _layers = MutableStateFlow<Map<Int, GaplessController>>(emptyMap())

    /** The controller behind each layer used so far, this one for layer 0. Read by [GaplessPlayer]. */
    internal val layers: StateFlow<Map<Int, GaplessController>> = _layers.asStateFlow()

    private fun forLayer(layer: Int): GaplessController {
        if (isLayer || layer == 0 || closed) return this
        return layerControllers.computeIfAbsent(layer) {
            GaplessController(scope, preloadMs, readyTimeoutMs).also { child ->
                child.clock = clock
                child.isLayer = true
                child.eventSink = _events
                _layers.update { it + (layer to child) }
            }
        }
    }

    private val commandChannel = Channel<PlayerCommand>(Channel.UNLIMITED)
    internal val commands = commandChannel.receiveAsFlow()

    private val _events = MutableSharedFlow<GaplessEvent>(
        replay = 1,
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Playback events, for logging and error handling. Emission never blocks playback: if a
     * collector falls more than 64 events behind, the oldest undelivered events are
     * dropped. The last event is replayed to new collectors. Use [currentState] to track what is
     * on screen.
     */
    public val events: SharedFlow<GaplessEvent> = _events.asSharedFlow()

    /** Where events go: a layer's controller reports through the controller that made it. */
    private var eventSink: MutableSharedFlow<GaplessEvent> = _events

    private val _currentState = MutableStateFlow<GaplessPlaybackState?>(null)
    public val currentState: StateFlow<GaplessPlaybackState?> = _currentState.asStateFlow()

    /**
     * Set by [GaplessPlayer]: whether the item with the given playback id can render. Call it on
     * the main thread only. Null while no player is composed.
     */
    @Volatile internal var isReadyProvider: ((UUID) -> Boolean)? = null

    /** The video on screen and its position, from this controller's players; main thread only. */
    @Volatile internal var positionProvider: (() -> Pair<UUID, Long>?)? = null

    /**
     * Sends [command] to the player. While no [GaplessPlayer] is composed nothing reads the
     * channel, and a host that keeps to its schedule would fill it without end, for the next
     * player to work through one stale load at a time. So what waits is cut down to what a new
     * player needs: the last cut (with its own Prepare) or Stop, and what was staged after it.
     */
    private fun sendCommand(command: PlayerCommand) {
        if (isReadyProvider != null) {
            commandChannel.trySend(command)
            return
        }
        val waiting = mutableListOf<PlayerCommand>()
        while (true) waiting += commandChannel.tryReceive().getOrNull() ?: break
        waiting += command
        for (kept in latestCommands(waiting)) commandChannel.trySend(kept)
    }

    /**
     * How a layer answers a grouped [play]: [item] is what it loads for the cut, or null when the
     * asset is already on screen, unchanged, and stays. [failed] completes if the load fails.
     */
    private class Staged(val item: PlaybackItem?, val failed: CompletableDeferred<Unit> = CompletableDeferred())

    private sealed interface Intent {
        data class Start(val asset: GaplessAsset, val cutId: UUID) : Intent
        /**
         * Stage [asset]. With [keepIfShown], as for a whole layout, an asset the same as the one on
         * screen is left alone: the layout's play keeps it. Without, as for a single asset, it is
         * staged again: that is how one clip loops.
         */
        data class PrepareNext(val asset: GaplessAsset, val keepIfShown: Boolean) : Intent
        data class Play(val asset: GaplessAsset, val startAtMs: Long?, val cutId: UUID) : Intent
        data class ReadyToPlay(val asset: GaplessAsset, val item: PlaybackItem, val generation: Long) : Intent
        data object Stop : Intent
        /** Part of a grouped [play]: get [asset] ready to cut to, and say how through [reply]. */
        data class GroupStage(val asset: GaplessAsset, val reply: CompletableDeferred<Staged>) : Intent
        /** The cut of a grouped [play], for the asset [GroupStage] got ready. */
        data class GroupPlay(val asset: GaplessAsset, val cutId: UUID, val startAtMs: Long? = null) : Intent
        /** An item staged by prepareNext can be shown. */
        data class StagedReady(val asset: GaplessAsset, val item: PlaybackItem) : Intent
        data class PreloadMissed(val assetId: String, val elapsedMs: Long) : Intent
        data class PreloadError(val assetId: String, val message: String) : Intent
        data class PlaybackError(val message: String) : Intent
        data class Shown(val playbackId: UUID, val startedAt: Long?) : Intent
        data class Completed(val playbackId: UUID) : Intent
        data class DecoderLimit(val playbackId: UUID, val limit: Int, val rejected: Boolean) : Intent
        data class Recovered(
            val playbackId: UUID,
            val cause: GaplessEvent.Recovered.Cause,
            val attempt: Int,
            val otherDecoderOpen: Boolean,
            val message: String,
        ) : Intent
        /**
         * The players this controller drives were released: they left the composition or are
         * rebuilt. [videoAt] is the video on screen then and how far into it it was.
         */
        data class Detached(val videoAt: Pair<UUID, Long>?) : Intent
        /** Players for this controller were created. */
        data object Attached : Intent
    }

    private val intents = Channel<Intent>(Channel.UNLIMITED)

    // The fields below are owned exclusively by the intent-processing coroutine. Because that
    // coroutine handles one intent at a time, they need no further synchronization.
    private var currentAsset: GaplessAsset? = null
    private var currentItem: PlaybackItem? = null
    private var preparedAsset: GaplessAsset? = null
    private var preparedItem: PlaybackItem? = null

    private var transitionJob: Job? = null
    private var generation: Long = 0L

    // A start() or an unstaged play() is waiting for its own asset to load in the player's one
    // hidden slot. A prepareNext() that arrives meanwhile is held here until the cut, because
    // staging it now would load it over the asset being waited for.
    private var waitingForOwnLoad = false
    private var heldPrepare: GaplessAsset? = null

    // What was playing when the players were released, to be started again when new ones come.
    // Set by Detached; dropped by any command of the host's, which says what to play instead.
    private var resumeAsset: GaplessAsset? = null
    private var resumeNext: GaplessAsset? = null

    // Where in resumeAsset, a video, to start again, and the timeline it kept; see handleDetached.
    private var resumePositionMs: Long? = null
    private var resumeTimeline: VideoTimeline? = null

    // What the player last reported on screen, which is what Ended refers to. The current item
    // may not be on screen yet: it waits in pendingShow until the player reports it.
    private var shownAsset: GaplessAsset? = null
    private var shownItem: PlaybackItem? = null
    private var pendingShow: PlaybackItem? = null
    private var showTimeoutJob: Job? = null

    // A video played with a start time still ahead waits here to be sent again once it's due.
    private var heldPlay: Job? = null

    // How long this layer's staged cuts to an image, page or other non-video asset take to reach
    // the screen: a timed play of one is committed that much before its start time.
    private val cutLead = CutLead()

    init {
        _layers.value = mapOf(0 to this)
        scope.launch {
            for (intent in intents) handle(intent)
        }
    }

    /**
     * Begins playback with [asset]: buffers it for [preloadMs], then shows it. Returns the id of the
     * cut that shows it, as [play] does.
     *
     * @throws IllegalArgumentException if [asset] fails validation (blank id or uri, malformed
     * requestHeaders, a video mimeType that isn't a video type, volume outside 0..1, non-positive
     * durationMs, refreshIntervalMs or animationLoops, empty javaScriptOrigins).
     */
    public fun start(asset: GaplessAsset): UUID {
        validateAsset(asset)
        val cutId = UUID.randomUUID()
        forLayer(asset.layer).intents.trySend(Intent.Start(asset, cutId))
        return cutId
    }

    /**
     * Starts buffering [asset] so a later [play] of it can cut immediately. [GaplessEvent.Ready]
     * follows once it can be shown.
     *
     * @throws IllegalArgumentException if [asset] fails validation (blank id or uri, malformed
     * requestHeaders, a video mimeType that isn't a video type, volume outside 0..1, non-positive
     * durationMs, refreshIntervalMs or animationLoops, empty javaScriptOrigins).
     */
    public fun prepareNext(asset: GaplessAsset) {
        validateAsset(asset)
        forLayer(asset.layer).intents.trySend(Intent.PrepareNext(asset, keepIfShown = false))
    }

    /**
     * Cuts to [asset]. If it was staged with [prepareNext] the cut is immediate; otherwise it is
     * prepared first and shown once ready, or after [readyTimeoutMs].
     *
     * Unless a later call supersedes it, this ends in [GaplessEvent.Started] for [asset] once it is
     * on screen, in [GaplessEvent.PreloadError] if it fails to load, in which case nothing changes
     * on screen, or in [GaplessEvent.PlaybackError] if it fails after the cut but before it shows.
     *
     * @throws IllegalArgumentException if [asset] fails validation (blank id or uri, malformed
     * requestHeaders, a video mimeType that isn't a video type, volume outside 0..1, non-positive
     * durationMs, refreshIntervalMs or animationLoops, empty javaScriptOrigins).
     * @return The id of this cut, carried by the events it causes ([GaplessEvent.Started] and others).
     */
    public fun play(asset: GaplessAsset): UUID {
        validateAsset(asset)
        val cutId = UUID.randomUUID()
        forLayer(asset.layer).intents.trySend(Intent.Play(asset, null, cutId))
        return cutId
    }

    /**
     * Cuts to [asset] like [play] at [startAtMs], and keeps a video on a timeline for as long as it
     * plays. Experimental: see [ExperimentalGaplessApi].
     *
     * An asset whose [startAtMs] is still ahead, of any kind, waits until then to be cut to, so this
     * can be called early; stage it ahead with [prepareNext] so the cut is seamless. An image, page
     * or other asset that isn't a video is cut a little early, by as long as this layer's recent
     * staged cuts to such assets took to reach the screen, so it appears on time. A video is cut at
     * [startAtMs] and caught up by its timeline. A [start], [play] or [stop] called meanwhile
     * replaces it, and it is never cut to.
     *
     * @param startAtMs When the asset should be cut to, and for a video when its position should
     * be zero, on the controller's clock (the [GaplessClock] given to the constructor,
     * otherwise the wall clock). A clip that
     * started late plays up to 5% faster until it has caught up, over about two seconds; one that
     * drifts from the clock is sped up or slowed down by a fraction of a percent; one that is off
     * by more than half a second seeks. A speed-up never asks the decoder for more than 60 frames
     * a second, so a 60 fps clip is only ever slowed down, and a clip that stalls while sped up
     * isn't sped up again. This is how devices sharing a clock stay in step. Images, pages and
     * other assets with no timeline of their own are only cut on time.
     * @throws IllegalArgumentException if [asset] fails validation (blank id or uri, malformed
     * requestHeaders, a video mimeType that isn't a video type, volume outside 0..1, non-positive
     * durationMs, refreshIntervalMs or animationLoops, empty javaScriptOrigins).
     */
    @ExperimentalGaplessApi
    public fun play(asset: GaplessAsset, startAtMs: Long): UUID {
        validateAsset(asset)
        val cutId = UUID.randomUUID()
        forLayer(asset.layer).intents.trySend(Intent.Play(asset, startAtMs, cutId))
        return cutId
    }

    /**
     * Stages one asset per layer, like [prepareNext] for each, ahead of a [play] of the same list.
     * An asset already on screen in its layer, unchanged, is left alone: [play] of the list keeps it
     * playing, so staging it would only open a second decoder for the same clip. Each asset reports
     * [GaplessEvent.Ready] once it can be shown, one left alone at once.
     *
     * @throws IllegalArgumentException if an asset fails validation or two share a layer.
     */
    public fun prepareNext(assets: List<GaplessAsset>) {
        validateGroup(assets)
        assets.forEach { forLayer(it.layer).intents.trySend(Intent.PrepareNext(it, keepIfShown = true)) }
    }

    /**
     * Changes the whole screen to [assets], one per layer, in one cut: a new layout.
     *
     * Every asset that isn't staged yet is loaded behind what is on screen, and the layers cut
     * together once all of them can be shown, or after [readyTimeoutMs] with those that can.
     * A layer with no asset in [assets] is cleared at the cut. An asset that is already on screen
     * in its layer and is passed unchanged keeps playing. With anything changed, its
     * [GaplessAsset.placement] included, it is loaded again and cut to. An asset that fails to load is reported with
     * [GaplessEvent.PreloadError] and its layer is cleared.
     *
     * Each layer reports its own [GaplessEvent.Started] and [GaplessEvent.Ended] as for [play], all
     * with the cut id this returns.
     *
     * @return The id of this cut, carried by the events of every layer it cuts.
     * @throws IllegalArgumentException if an asset fails validation or two share a layer.
     */
    public fun play(assets: List<GaplessAsset>): UUID {
        validateGroup(assets)
        val cutId = UUID.randomUUID()
        playGroup(assets, cutId)
        return cutId
    }

    /**
     * Changes the whole screen to [assets] like [play] of a list, at [startAtMs], so that screens
     * sharing a clock change layout together. Experimental: see [ExperimentalGaplessApi].
     *
     * The new assets are loaded behind what is on screen, and nothing is cut before [startAtMs], so
     * this can be called early; stage the list with [prepareNext] before then. At the start time
     * each layer is cut as a single timed [play] would be: an image, page or other asset that isn't
     * a video a little early, by as long as its layer's recent staged cuts took to reach the
     * screen, and a video at [startAtMs], kept on that timeline as it plays unless it has a
     * [GaplessAsset.Video.timeline] of its own. Layers left out of [assets] are cleared at
     * [startAtMs]. An asset already on screen, unchanged, keeps playing as it was.
     *
     * An asset not ready by [startAtMs] is waited for up to [readyTimeoutMs] from the call, or
     * until the start time if that is later, and the layers cut once all are ready, or with those
     * that are. A [play], [start] or [stop] called meanwhile on a layer replaces what it was to
     * show, and another list replaces the whole change.
     *
     * @return The id of this cut, carried by the events of every layer it cuts.
     * @throws IllegalArgumentException if an asset fails validation or two share a layer.
     */
    @ExperimentalGaplessApi
    public fun play(assets: List<GaplessAsset>, startAtMs: Long): UUID {
        validateGroup(assets)
        val cutId = UUID.randomUUID()
        playGroup(assets, cutId, startAtMs)
        return cutId
    }

    private fun validateGroup(assets: List<GaplessAsset>) {
        assets.forEach(::validateAsset)
        require(assets.map { it.layer }.toSet().size == assets.size) {
            "Each asset must be in a layer of its own, got layers ${assets.map { it.layer }}"
        }
    }

    /**
     * Stops playback in every layer: the player goes black and silent, and the current and staged
     * assets are forgotten. No event is emitted for the assets taken off the screen. [start] resumes.
     */
    public fun stop() {
        groupJob?.cancel()
        intents.trySend(Intent.Stop)
        layerControllers.values.forEach { it.stop() }
    }

    /**
     * Stops playback in one [layer] and leaves the others playing: what that layer showed is taken
     * off the screen, and its current and staged assets are forgotten. [start] with an asset of
     * that layer resumes it.
     */
    public fun stop(layer: Int) {
        if (layer == 0 || isLayer) intents.trySend(Intent.Stop) else layerControllers[layer]?.stop()
    }

    /** What [layer] is playing. [currentState] is the same for layer 0. */
    public fun currentState(layer: Int): StateFlow<GaplessPlaybackState?> = forLayer(layer).currentState

    /**
     * How far into the video on screen in [layer] playback is now, or null when no video is
     * playing there: an image or page is showing, the clip is still being cut to, or no
     * [GaplessPlayer] shows the layer. Read it every few seconds and save it to resume a long clip
     * where it was after a restart, with [GaplessAsset.Video.startPositionMs].
     *
     * Call it on the main thread, where the players live.
     */
    @MainThread
    public fun videoPosition(layer: Int = 0): GaplessVideoPosition? {
        val controller = if (layer == 0 || isLayer) this else layerControllers[layer] ?: return null
        val (playbackId, positionMs) = controller.positionProvider?.invoke() ?: return null
        val state = controller.currentState.value?.takeIf { it.playbackId == playbackId } ?: return null
        val asset = state.asset as? GaplessAsset.Video ?: return null
        return GaplessVideoPosition(asset, playbackId, positionMs)
    }

    /**
     * Stops playback and shuts the controller down for good. Calls made afterwards are ignored.
     * Cancelling [scope] has the same effect; use this when the controller should end before its
     * scope does.
     */
    public fun close() {
        closed = true
        layerControllers.values.forEach { it.close() }
        intents.trySend(Intent.Stop)
        intents.close()
        commandChannel.close()
    }

    internal fun onPreloadMissed(assetId: String, elapsedMs: Long) {
        intents.trySend(Intent.PreloadMissed(assetId, elapsedMs))
    }

    internal fun onPreloadError(assetId: String, message: String) {
        intents.trySend(Intent.PreloadError(assetId, message))
    }

    /**
     * The players for this controller were released. What they played resumes in the next ones, a
     * video at [videoAt]'s position when it is the one on screen.
     */
    internal fun onPlayerDetached(videoAt: Pair<UUID, Long>? = null) {
        intents.trySend(Intent.Detached(videoAt))
    }

    /** Players for this controller were created. */
    internal fun onPlayerAttached() {
        intents.trySend(Intent.Attached)
    }

    internal fun onPlaybackError(message: String) {
        intents.trySend(Intent.PlaybackError(message))
    }

    /**
     * The player has put the item with [playbackId] on screen and its timeline is running.
     * [startedAt] is the wall-clock time its position was zero, or null for now.
     */
    internal fun onShown(playbackId: UUID, startedAt: Long?) {
        intents.trySend(Intent.Shown(playbackId, startedAt))
    }

    /** The video with [playbackId] played to its end. */
    internal fun onCompleted(playbackId: UUID) {
        intents.trySend(Intent.Completed(playbackId))
    }

    /** The video with [playbackId] needed a decoder beyond the [limit] the layers share. */
    internal fun onDecoderLimit(playbackId: UUID, limit: Int, rejected: Boolean) {
        intents.trySend(Intent.DecoderLimit(playbackId, limit, rejected))
    }

    internal fun onRecovered(
        playbackId: UUID,
        cause: GaplessEvent.Recovered.Cause,
        attempt: Int,
        otherDecoderOpen: Boolean,
        message: String,
    ) {
        intents.trySend(Intent.Recovered(playbackId, cause, attempt, otherDecoderOpen, message))
    }

    private suspend fun handle(intent: Intent) {
        when (intent) {
            is Intent.Start, is Intent.Play, is Intent.Stop, is Intent.GroupStage -> {
                heldPlay?.cancel()
                heldPlay = null
                resumeAsset = null
                resumeNext = null
                resumePositionMs = null
                resumeTimeline = null
                // A layout this layer was staged for gives way to a call of the layer's own.
                groupStaged = null
            }
            else -> Unit
        }
        when (intent) {
            is Intent.Start -> handleStart(intent.asset, intent.cutId)
            is Intent.PrepareNext -> when {
                // Kept by the layout's play: nothing to stage, and it can be shown now.
                intent.keepIfShown && isShowing(intent.asset) -> {
                    retime(intent.asset)
                    eventSink.tryEmit(GaplessEvent.Ready(intent.asset, 0L))
                }
                else -> stagePrepare(intent.asset, announceReady = true)
            }
            is Intent.Play -> {
                val wait = intent.startAtMs?.let { it - cutLead.leadMs(intent.asset) - clock.nowMs() } ?: 0L
                if (wait > 0) {
                    heldPlay = scope.launch {
                        delay(wait)
                        intents.trySend(intent)
                    }
                } else {
                    handlePlay(intent.asset, intent.startAtMs, intent.cutId)
                }
            }
            is Intent.ReadyToPlay -> {
                if (intent.generation == generation) {
                    commitPlay(intent.asset, intent.item)
                    waitingForOwnLoad = false
                    stageHeldPrepare()
                }
            }
            is Intent.Stop -> handleStop()
            is Intent.Detached -> handleDetached(intent.videoAt)
            is Intent.Attached -> handleAttached()
            is Intent.GroupStage -> intent.reply.complete(handleGroupStage(intent.asset))
            is Intent.GroupPlay -> handleGroupPlay(intent.asset, intent.cutId, intent.startAtMs)
            is Intent.StagedReady -> if (preparedItem === intent.item) {
                eventSink.tryEmit(GaplessEvent.Ready(intent.asset, System.currentTimeMillis() - intent.item.preparedAt))
            }
            is Intent.PreloadMissed -> {
                assetForId(intent.assetId)?.let {
                    eventSink.tryEmit(GaplessEvent.PreloadMissed(it, preloadMs, intent.elapsedMs, cutId = itemForId(intent.assetId)?.cutId))
                }
            }
            is Intent.PreloadError -> handlePreloadError(intent.assetId, intent.message)
            is Intent.PlaybackError -> handlePlaybackError(intent.message)
            is Intent.Shown -> handleShown(intent.playbackId, intent.startedAt)
            is Intent.Completed -> {
                // Only the current asset: a report about one already replaced or stopped is stale.
                val asset = currentAsset?.takeIf { currentItem?.playbackId == intent.playbackId }
                if (asset != null) eventSink.tryEmit(GaplessEvent.Completed(asset, intent.playbackId))
            }
            is Intent.Recovered -> {
                // The clip on screen, or one staged; a report about one already replaced is stale.
                val asset = currentAsset?.takeIf { currentItem?.playbackId == intent.playbackId }
                    ?: preparedAsset?.takeIf { preparedItem?.playbackId == intent.playbackId }
                if (asset != null) {
                    eventSink.tryEmit(
                        GaplessEvent.Recovered(
                            asset, intent.playbackId, intent.cause, intent.attempt, intent.otherDecoderOpen, intent.message,
                        ),
                    )
                }
            }
            is Intent.DecoderLimit -> {
                // The clip being played, or one staged behind an image or a page.
                val asset = currentAsset?.takeIf { currentItem?.playbackId == intent.playbackId }
                    ?: preparedAsset?.takeIf { preparedItem?.playbackId == intent.playbackId }
                if (asset != null) {
                    eventSink.tryEmit(
                        GaplessEvent.DecoderLimitReached(asset, intent.playbackId, intent.limit, intent.rejected),
                    )
                }
            }
        }
    }

    private fun handleStart(asset: GaplessAsset, cutId: UUID) {
        stopReadyWatch()
        generation++
        transitionJob?.cancel()
        waitingForOwnLoad = true
        heldPrepare = null

        val item = toPlaybackItem(asset).also { it.preparedAt = System.currentTimeMillis(); it.cutId = cutId }
        preparedAsset = asset
        preparedItem = item
        // Seed "current" so a PreloadError for the first asset is reported against it.
        currentAsset = asset
        currentItem = item

        sendCommand(PlayerCommand.Prepare(item))
        eventSink.tryEmit(GaplessEvent.Preloading(asset))

        val gen = generation
        transitionJob = scope.launch {
            delay(preloadMs)
            if (isActive) intents.trySend(Intent.ReadyToPlay(asset, item, gen)) // no-op once closed
        }
    }

    /** [announceReady]: staged by [prepareNext], so [GaplessEvent.Ready] follows once it can be shown. */
    private fun stagePrepare(asset: GaplessAsset, announceReady: Boolean = false) {
        if (waitingForOwnLoad) {
            heldPrepare = asset
            return
        }
        stopReadyWatch()
        val item = toPlaybackItem(asset).also { it.preparedAt = System.currentTimeMillis() }
        preparedAsset = asset
        preparedItem = item

        sendCommand(PlayerCommand.Prepare(item))
        eventSink.tryEmit(GaplessEvent.Preloading(asset))
        if (announceReady) watchReady(asset, item)
    }

    // Waits for an asset staged by prepareNext to become ready, to report it.
    private var readyWatch: Job? = null

    private fun watchReady(asset: GaplessAsset, item: PlaybackItem) {
        // Only polls: the controller's state is read on the intent coroutine, which reports it.
        // Cancelled when the item stops being the staged one: cut to, replaced, failed or stopped.
        readyWatch = scope.launch {
            while (!isReady(item)) delay(READY_WATCH_MS)
            intents.trySend(Intent.StagedReady(asset, item))
        }
    }

    private fun stopReadyWatch() {
        readyWatch?.cancel()
        readyWatch = null
    }

    /** Stages the asset a prepareNext() asked for while a cut was waiting, now that the wait is over. */
    private fun stageHeldPrepare() {
        val held = heldPrepare ?: return
        heldPrepare = null
        stagePrepare(held, announceReady = true)
    }

    private fun handlePlay(
        asset: GaplessAsset,
        startAtMs: Long?,
        cutId: UUID?,
        resumeAt: Long? = null,
        timeline: VideoTimeline? = null,
    ) {
        stopReadyWatch()
        generation++
        transitionJob?.cancel()
        // This play supersedes a waiting one, and what was held for after it.
        waitingForOwnLoad = false
        heldPrepare = null

        val prepared = stagedItemFor(asset)
        if (prepared != null) {
            prepared.anchor(startAtMs)
            prepared.cutId = cutId
            prepared.timedCutAt = if (startAtMs != null) System.currentTimeMillis() else 0L
            // Already staged: swap synchronously so the Play command is enqueued before anything
            // the resulting Started event causes the host to issue (e.g. prepareNext of the next asset).
            commitPlay(asset, prepared)
            return
        }

        // Not staged yet: prepare it now and wait until it can render before swapping, so we never
        // cut to a black or unbuffered surface.
        val item = toPlaybackItem(asset).also { it.preparedAt = System.currentTimeMillis(); it.cutId = cutId }
        item.anchor(startAtMs)
        if (item is PlaybackItem.Video) {
            if (resumeAt != null) item.startPositionMs = resumeAt
            if (timeline != null) item.timeline = timeline
        }
        preparedAsset = asset
        preparedItem = item
        waitingForOwnLoad = true
        sendCommand(PlayerCommand.Prepare(item))
        eventSink.tryEmit(GaplessEvent.Preloading(asset))

        val gen = generation
        transitionJob = scope.launch {
            // Times out into a forced cut; the player reports PreloadMissed for it.
            withTimeoutOrNull(readyTimeoutMs) {
                while (!isReady(item)) delay(READY_POLL_MS)
            }
            if (isActive) intents.trySend(Intent.ReadyToPlay(asset, item, gen)) // no-op once closed
        }
    }

    /** Whether [asset] is the same as the asset on screen, and that asset is the one shown. */
    private fun isShowing(asset: GaplessAsset): Boolean = asset.sameAs(currentAsset) && currentItem === shownItem

    /** The staged item, if what is staged is the same as [asset]. */
    private fun stagedItemFor(asset: GaplessAsset): PlaybackItem? = preparedItem?.takeIf { asset.sameAs(preparedAsset) }

    // The load a grouped play() is waiting on in this layer.
    private var groupStaged: Staged? = null

    private fun handleGroupStage(asset: GaplessAsset): Staged {
        // The same as what is on screen: it stays. Anything that differs, its placement included,
        // makes it a new item that is loaded and cut to like any other.
        if (isShowing(asset)) {
            retime(asset)
            return Staged(null)
        }
        val staged = stagedItemFor(asset)
        if (staged == null) {
            // A cut of this layer's own that is still waiting gives way to the group's.
            generation++
            transitionJob?.cancel()
            waitingForOwnLoad = false
            heldPrepare = null
            stagePrepare(asset)
        }
        // Until the cut, a prepareNext() is held: staging it now would load it over this asset.
        waitingForOwnLoad = true
        return Staged(preparedItem).also { groupStaged = it }
    }

    private fun handleGroupPlay(asset: GaplessAsset, cutId: UUID, startAtMs: Long?) {
        // A timed layout waits; a call of this layer's own since its staging replaced it.
        if (startAtMs != null && groupStaged == null) return
        groupStaged = null
        val prepared = stagedItemFor(asset)
        if (prepared == null) {
            // Something else was staged over it meanwhile; cut to it the ordinary way.
            handlePlay(asset, startAtMs, cutId)
            return
        }
        prepared.cutId = cutId
        prepared.anchor(startAtMs)
        prepared.timedCutAt = if (startAtMs != null) System.currentTimeMillis() else 0L
        generation++
        transitionJob?.cancel()
        commitPlay(asset, prepared)
        waitingForOwnLoad = false
        stageHeldPrepare()
    }

    private var groupJob: Job? = null

    /**
     * Stages [assets], waits until every one can be shown or [readyTimeoutMs] has passed, then
     * cuts every layer in one pass. Layers with no asset in [assets] are stopped in that pass.
     */
    private fun playGroup(assets: List<GaplessAsset>, cutId: UUID, startAtMs: Long? = null) {
        groupJob?.cancel()
        groupJob = scope.launch {
            val staged = assets.map { asset ->
                val reply = CompletableDeferred<Staged>()
                val layer = forLayer(asset.layer)
                // A closed controller takes no intents, so there would be no reply to wait for.
                if (layer.intents.trySend(Intent.GroupStage(asset, reply)).isFailure) return@launch
                Triple(asset, layer, reply.await())
            }
            // With a start time ahead, wait for readiness until then at least.
            val readyWaitMs = maxOf(readyTimeoutMs, startAtMs?.let { it - clock.nowMs() } ?: 0L)
            withTimeoutOrNull(readyWaitMs) {
                while (staged.any { (_, layer, s) -> s.item != null && !s.failed.isCompleted && !layer.isReady(s.item) }) {
                    delay(READY_POLL_MS)
                }
            }
            if (!isActive) return@launch
            val used = staged.map { it.second }.toSet()
            val cuts = staged.mapNotNull { (asset, layer, s) ->
                when {
                    s.item == null -> null // already showing exactly this
                    // Its failure was already reported. The layer shows nothing in the new layout.
                    s.failed.isCompleted -> Triple(layer, Intent.Stop, 0L)
                    else -> Triple(layer, Intent.GroupPlay(asset, cutId, startAtMs), layer.cutLead.leadMs(asset))
                }
            } + (layerControllers.values + this@GaplessController).filter { it !in used }.map { Triple(it, Intent.Stop, 0L) }
            if (startAtMs == null) {
                // Nothing suspends here, so the cuts are queued back to back.
                cuts.forEach { (layer, intent, _) -> layer.intents.trySend(intent) }
                return@launch
            }
            // Each layer at its own moment: a still early by its layer's lead, the rest on time.
            for ((layer, intent, leadMs) in cuts.sortedByDescending { it.third }) {
                val wait = startAtMs - leadMs - clock.nowMs()
                if (wait > 0) delay(wait)
                layer.intents.trySend(intent)
            }
        }
    }

    private suspend fun isReady(item: PlaybackItem): Boolean {
        val provider = isReadyProvider ?: return false
        return withContext(Dispatchers.Main.immediate) { provider(item.playbackId) }
    }

    private fun handlePreloadError(assetId: String, message: String) {
        val asset = assetForId(assetId) ?: return
        eventSink.tryEmit(GaplessEvent.PreloadError(asset, message, cutId = itemForId(assetId)?.cutId))

        if (preparedAsset?.id != assetId) return
        stopReadyWatch()
        val failedItem = preparedItem
        groupStaged?.takeIf { it.item === failedItem }?.failed?.complete(Unit)
        // Drop the staged item so a later play() of this asset loads it again instead of cutting
        // to a slot that failed.
        preparedAsset = null
        preparedItem = null
        // A transition waiting on this asset can never complete; keep the current asset on screen.
        if (transitionJob?.isActive == true) {
            generation++
            transitionJob?.cancel()
            transitionJob = null
        }
        // start() seeds "current" with the first asset, which never made it on screen.
        if (currentItem === failedItem) {
            currentAsset = null
            currentItem = null
        }
        // The wait is over, so the hidden slot is free for what was held.
        waitingForOwnLoad = false
        stageHeldPrepare()
    }

    private fun handleStop() {
        stopReadyWatch()
        generation++
        transitionJob?.cancel()
        transitionJob = null
        clearShown()
        currentAsset = null
        currentItem = null
        preparedAsset = null
        preparedItem = null
        waitingForOwnLoad = false
        heldPrepare = null
        _currentState.value = null
        // Without this the player would go on showing the last asset, sound included.
        sendCommand(PlayerCommand.Stop)
    }

    private fun handlePlaybackError(message: String) {
        val asset = currentAsset ?: return
        val item = currentItem ?: return
        // A play() of another asset waiting for it to load goes on: it is a cut away from the
        // asset that failed, and the only event its caller waits for is that asset's own.
        val waitGoesOn = waitingForOwnLoad && transitionJob?.isActive == true && preparedItem !== item
        if (!waitGoesOn) {
            generation++
            transitionJob?.cancel()
            transitionJob = null
        }
        // Failed before it was shown: what was on screen until now has still ended.
        if (pendingShow === item) endShown(except = item)
        clearShown()
        eventSink.tryEmit(GaplessEvent.PlaybackError(asset, item.playbackId, message, cutId = item.cutId))
        currentAsset = null
        currentItem = null
        _currentState.value = null
        if (!waitGoesOn) {
            waitingForOwnLoad = false
            stageHeldPrepare()
        }
    }

    private fun handleDetached(videoAt: Pair<UUID, Long>?) {
        // A cut that was waiting for its asset is what the host last asked for; otherwise the
        // asset on screen. Whatever was staged behind it is staged again.
        val waiting = waitingForOwnLoad && transitionJob?.isActive == true
        val target = if (waiting) preparedAsset else currentAsset
        val next = if (waiting) heldPrepare else preparedAsset?.takeIf { preparedItem !== currentItem }
        // The video on screen goes on where it was, on the timeline it kept if it had one.
        val onScreen = (currentItem as? PlaybackItem.Video)?.takeIf { !waiting && it.playbackId == videoAt?.first }
        handleStop()
        resumeAsset = target
        resumeNext = next
        resumePositionMs = onScreen?.let { videoAt?.second }
        resumeTimeline = onScreen?.timeline
    }

    private fun handleAttached() {
        val asset = resumeAsset ?: return
        val next = resumeNext
        val position = resumePositionMs
        val timeline = resumeTimeline
        resumeAsset = null
        resumeNext = null
        resumePositionMs = null
        resumeTimeline = null
        // Cut to as soon as it can show, as an unstaged play() is: the screen is blank until then.
        handlePlay(asset, startAtMs = null, cutId = null, resumeAt = position, timeline = timeline)
        if (next != null) stagePrepare(next) // held until the cut
    }

    /**
     * Emits the Play command and advances bookkeeping. Started (and Ended for what was on screen)
     * follow once the player reports the item shown, or after [readyTimeoutMs] if it never does.
     * Always runs on the intent coroutine.
     */
    private fun commitPlay(asset: GaplessAsset, item: PlaybackItem) {
        stopReadyWatch()
        sendCommand(PlayerCommand.Play(item))

        currentAsset = asset
        currentItem = item
        preparedAsset = null
        preparedItem = null

        pendingShow = item
        showTimeoutJob?.cancel()
        showTimeoutJob = scope.launch {
            // With no player composed nothing can be on screen, so the clock starts again until
            // one is there to show the item.
            do delay(readyTimeoutMs) while (isReadyProvider == null)
            val startedAt = startedAtOnTimeout(item)
            if (isActive) intents.trySend(Intent.Shown(item.playbackId, startedAt)) // no-op once closed
        }
    }

    /**
     * When the clip [item] had its position at zero, for a Started sent because its player never
     * reported it shown: the player's position if it can say, else where the clip was loaded.
     * Without this a clip resumed mid-way, or one that stalled before it showed, would be reported
     * as starting now, and an app timing its slot from that would hold it too long.
     */
    private suspend fun startedAtOnTimeout(item: PlaybackItem): Long? {
        if (item !is PlaybackItem.Video) return null
        val read = positionProvider?.let { provider ->
            // The players answer only on the main thread.
            runCatching { withContext(Dispatchers.Main.immediate) { provider() } }.getOrNull()
        }
        val position = read?.takeIf { it.first == item.playbackId }?.second ?: item.startPositionMs ?: return null
        return System.currentTimeMillis() - position.coerceAtLeast(0L)
    }

    private fun handleShown(playbackId: UUID, startedAt: Long?) {
        val item = pendingShow?.takeIf { it.playbackId == playbackId } ?: return
        val asset = currentAsset?.takeIf { currentItem === item } ?: return
        pendingShow = null
        showTimeoutJob?.cancel()
        showTimeoutJob = null

        endShown(except = item)
        if (item.timedCutAt != 0L && startedAt != null) cutLead.learn(item, startedAt - item.timedCutAt)
        item.startedAt = startedAt ?: System.currentTimeMillis()
        shownAsset = asset
        shownItem = item
        _currentState.value = GaplessPlaybackState(asset, item.playbackId, item.startedAt)
        eventSink.tryEmit(GaplessEvent.Started(asset, item.playbackId, item.startedAt, cutId = item.cutId))
    }

    /** Emits Ended for what is on screen, unless it is [except]. */
    private fun endShown(except: PlaybackItem) {
        val asset = shownAsset ?: return
        val item = shownItem ?: return
        if (item.playbackId != except.playbackId) {
            eventSink.tryEmit(GaplessEvent.Ended(asset, item.playbackId, cutId = except.cutId))
        }
    }

    private fun clearShown() {
        shownAsset = null
        shownItem = null
        pendingShow = null
        showTimeoutJob?.cancel()
        showTimeoutJob = null
    }

    /**
     * Puts a video on [clock]'s timeline from [startAtMs]; null plays it unanchored. A video whose
     * asset has a timeline of its own keeps that one.
     */
    private fun PlaybackItem.anchor(startAtMs: Long?) {
        if (this is PlaybackItem.Video && !hasAssetTimeline) timeline = startAtMs?.let { VideoTimeline(clock, it) }
    }

    /**
     * Gives a video item [asset]'s own timeline, if it has one, and starts it where that timeline
     * will be once the clip is ready to show: a screen that joins late starts mid-clip.
     */
    private fun PlaybackItem.Video.followTimelineOf(asset: GaplessAsset.Video) {
        val own = asset.timeline ?: return
        timeline = VideoTimeline(clock, own.startAtMs, own.loop)
        hasAssetTimeline = true
        val position = timeline!!.expectedPositionAt(clock.nowMs() + JOIN_AHEAD_MS, asset.durationMs ?: 0L)
        if (position > 0) startPositionMs = position
    }

    /** A video on screen kept by a layout that stated its timeline again takes the new one. */
    private fun retime(asset: GaplessAsset) {
        val own = (asset as? GaplessAsset.Video)?.timeline ?: return
        val item = currentItem as? PlaybackItem.Video ?: return
        if (item.timeline?.startAtMs != own.startAtMs || item.timeline?.loop != own.loop) {
            item.timeline = VideoTimeline(clock, own.startAtMs, own.loop)
            item.hasAssetTimeline = true
        }
    }

    /** The item [assetForId] finds the asset of. */
    private fun itemForId(assetId: String): PlaybackItem? = when (assetId) {
        preparedAsset?.id -> preparedItem
        currentAsset?.id -> currentItem
        else -> null
    }

    private fun assetForId(assetId: String): GaplessAsset? = when (assetId) {
        preparedAsset?.id -> preparedAsset
        currentAsset?.id -> currentAsset
        else -> null
    }

    private fun validateAsset(asset: GaplessAsset) {
        val id = asset.id
        require(id.isNotBlank()) { "Asset with uri \"${asset.uri}\" has a blank id" }
        require(asset.uri.isNotBlank()) { "Asset \"$id\" has a blank uri" }
        for ((name, value) in asset.requestHeaders) {
            // A line break would let a value add headers or a body of its own to the request.
            require(name.isNotBlank() && name.none { it.isWhitespace() || it == ':' }) {
                "Asset \"$id\" has an invalid request header name \"$name\""
            }
            require(value.none { it == '\r' || it == '\n' }) {
                "Asset \"$id\" request header \"$name\" has a line break in its value"
            }
        }
        when (asset) {
            is GaplessAsset.Video -> {
                asset.mimeType?.let { mimeType ->
                    require(GaplessAsset.kindOf(mimeType) == GaplessAsset.Kind.Video) {
                        "Video \"$id\" has mimeType \"$mimeType\", which isn't a video or stream type"
                    }
                }
                require(asset.volume in 0f..1f) { "Video \"$id\" volume ${asset.volume} is outside 0.0..1.0" }
                asset.durationMs?.let { require(it > 0) { "Video \"$id\" durationMs must be positive" } }
            }
            is GaplessAsset.Image -> {
                asset.animationLoops?.let { require(it > 0) { "Image \"$id\" animationLoops must be positive" } }
            }
            is GaplessAsset.Content -> Unit
            is GaplessAsset.Input -> {
                require(asset.volume in 0f..1f) { "Input \"$id\" volume ${asset.volume} is outside 0.0..1.0" }
            }
            is GaplessAsset.Web -> {
                asset.refreshIntervalMs?.let { require(it > 0) { "Web page \"$id\" refreshIntervalMs must be positive" } }
                asset.javaScriptOrigins?.let { origins ->
                    require(origins.isNotEmpty() && origins.none { it.isBlank() }) {
                        "Web page \"$id\" javaScriptOrigins must name at least one origin, or be null"
                    }
                }
            }
        }
    }

    private fun toPlaybackItem(g: GaplessAsset): PlaybackItem {
        val framing = Framing(g.fit, g.backgroundColor, g.placement)
        val item = when (g) {
            is GaplessAsset.Video -> PlaybackItem.Video(
                uri = g.uri,
                mimeType = g.mimeType,
                sizeHint = ContentSize.of(g.width, g.height),
                volume = g.volume,
                durationMs = g.durationMs,
                framing = framing,
                requestHeaders = g.requestHeaders,
                rtspOverTcp = g.rtspTransport == GaplessRtspTransport.Tcp,
            ).also { item ->
                g.startPositionMs?.takeIf { it > 0 }?.let { item.startPositionMs = it }
                item.followTimelineOf(g)
            }
            is GaplessAsset.Image -> PlaybackItem.Image(
                model = g.uri,
                framing = framing,
                animationLoops = g.animationLoops,
                requestHeaders = g.requestHeaders,
            )
            is GaplessAsset.Web -> PlaybackItem.Web(
                url = g.uri,
                refreshIntervalMs = g.refreshIntervalMs ?: 0L,
                javaScript = g.javaScript?.takeIf { it.isNotBlank() },
                javaScriptOrigins = g.javaScriptOrigins ?: defaultScriptOrigins(g.uri),
                waitForReady = g.waitForPageReady,
                muted = g.muted,
                viewport = ContentSize.of(g.viewportWidth, g.viewportHeight),
                framing = framing,
                requestHeaders = g.requestHeaders,
            )
            is GaplessAsset.Content -> PlaybackItem.Content(content = g.content, framing = framing)
            is GaplessAsset.Input -> PlaybackItem.Input(
                inputId = g.inputId,
                volume = g.volume,
                framing = framing,
            )
        }
        item.assetId = g.id
        return item
    }

    /** The page's own origin for http and https pages; every origin for anything else. */
    private fun defaultScriptOrigins(uri: String): Set<String> {
        val parsed = runCatching { java.net.URI(uri) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase()
        if (parsed?.host == null || (scheme != "http" && scheme != "https")) return setOf("*")
        val port = if (parsed.port == -1) "" else ":${parsed.port}"
        return setOf("$scheme://${parsed.host.lowercase()}$port")
    }

    private companion object {
        /**
         * A video joining its timeline late is prepared where the timeline will be this long from
         * now, about what preparing and cutting to it takes; the timeline closes what's left.
         */
        const val JOIN_AHEAD_MS = 300L

        const val READY_POLL_MS = 16L // a frame at 60 Hz: the cut follows readiness by at most that
        // Ready needs no frame precision, and a staged clip a hard cut defers isn't ready until its
        // cut, so this may run for a whole clip: keep the main-thread checks few.
        const val READY_WATCH_MS = 50L
        const val EVENT_BUFFER = 64
    }
}

/**
 * The commands in [commands] that still matter to a player starting from nothing: the last Play
 * with the Prepare of the same item, or the last Stop if it came later, and the last Prepare after
 * that.
 */
internal fun latestCommands(commands: List<PlayerCommand>): List<PlayerCommand> {
    val cut = commands.indexOfLast { it is PlayerCommand.Play || it is PlayerCommand.Stop }
    val kept = mutableListOf<PlayerCommand>()
    if (cut >= 0) {
        val command = commands[cut]
        if (command is PlayerCommand.Play) {
            commands.take(cut).lastOrNull { it is PlayerCommand.Prepare && it.item.playbackId == command.item.playbackId }
                ?.let { kept += it }
        }
        kept += command
    }
    commands.drop(cut + 1).lastOrNull { it is PlayerCommand.Prepare }?.let { kept += it }
    return kept
}
