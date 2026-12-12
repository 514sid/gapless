package io.screenly.labs.gapless.internal.video

import android.content.Context
import android.os.Handler
import android.view.Choreographer
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where the two slots draw. The engine tells it what happens to each slot's player and decoder,
 * and asks it to put a slot's clip on screen; how that is done depends on the kind of view.
 * Main thread only, except [takeStill].
 */
internal interface VideoSurfaces {
    /** The view of slot 0 and of slot 1. The same view twice when the slots share one. */
    val views: Array<View>

    /** Both slots draw on one view, taking turns. */
    val shared: Boolean

    /** [player] has just been built for [slot], or rebuilt. */
    fun onPlayerBuilt(slot: Int, player: ExoPlayer)

    /**
     * [slot]'s clip is the one to show from now on. With [opening] its decoder is only now being
     * opened. Returns true when the clip starts over on its surface, so that its start is the
     * first frame after it is next ready.
     */
    fun give(slot: Int, opening: Boolean = false): Boolean

    fun onDecoderInitialized(slot: Int, decoderName: String)

    fun onDecoderReleased(slot: Int)

    /** [slot]'s player became ready. Returns true when the clip starts over, as [give] does. */
    fun onReady(slot: Int): Boolean

    /** [slot] holds a staged clip that has nowhere to draw its first frame until its cut. */
    fun isStagedWithoutSurface(slot: Int): Boolean

    /**
     * Playback thread: true, once, when the frame just released on [slot] is the still the staged
     * clip was paused on and not the first frame of it moving.
     */
    fun takeStill(slot: Int): Boolean

    /** Forgets a still expected on [slot]. */
    fun clearStill(slot: Int)

    /** Which of [views] shows [slot]'s picture, its clip's or the frozen last frame of one. */
    fun shownOn(slot: Int): Int = slot

    /**
     * [slot] is being given a clip: it needs a view of its own to draw on. With [keepShown] its
     * picture stays where it is, because a hard cut away from it is still showing its last frame.
     */
    fun ensureOwnView(slot: Int, keepShown: Boolean) = Unit

    /**
     * Runs [then] once the first frame [slot] released since its hard cut began ([give] with
     * opening) is on its view, or straight away where frames go to the screen without waiting
     * for the app to draw them.
     */
    fun afterShown(slot: Int, then: () -> Unit) = then()

    /**
     * Runs [then] once [slot]'s view has shown [count] new frames, or straight away where frames
     * go to the screen without waiting for the app to draw them.
     */
    fun afterFramesShown(slot: Int, count: Int, then: () -> Unit) = then()

    /** Whether frames reach the screen only when the app draws. */
    val drawnByApp: Boolean get() = false

    /**
     * Runs [then] once the window has drawn what was just changed, or straight away where frames
     * go to the screen without waiting for the app to draw them.
     */
    fun afterNextDraw(then: () -> Unit) = then()

    /**
     * [active] is the slot on screen and keeps its view, the one it draws on if it draws on one;
     * the other slot gets the other view.
     */
    fun settle(active: Int) = Unit
}

/**
 * Two TextureViews. With two decoders running, each slot draws on a view of its own, and the staged
 * clip draws its first frame on the hidden one ahead of its cut.
 *
 * A hard cut opens the incoming decoder on the view the outgoing clip is frozen on, which keeps
 * that frame up until the new one replaces it. A TextureView keeps the last frame it was given,
 * and on some chips (Amlogic S4) that frame holds on to most of the memory its decoder had: a hard
 * cut to the other view then leaves two 4K decoders' worth allocated, and the next 4K decoder
 * fails to open and hangs. The slot that has gone gets the other view once the new clip draws.
 */
internal class TextureSurfaces(context: Context) : VideoSurfaces {
    override val views: Array<View> =
        arrayOf(TextureView(context).apply { isOpaque = true }, TextureView(context).apply { isOpaque = true })
    override val shared = false

    private val players = arrayOfNulls<ExoPlayer>(2)

    /** The view each slot's player draws on; -1 for none. */
    private val drawsOn = intArrayOf(0, 1)

    /** The view each slot's picture is on. */
    private val shown = intArrayOf(0, 1)

    override fun onPlayerBuilt(slot: Int, player: ExoPlayer) {
        players[slot] = player
        if (drawsOn[slot] >= 0) bind(slot, drawsOn[slot])
    }

    /** The timestamp of the frame each slot's view had when its hard cut began; null for none. */
    private val frameBefore = arrayOfNulls<Long>(2)

    override fun give(slot: Int, opening: Boolean): Boolean {
        if (!opening) return false
        // A hard cut: the incoming clip draws where the outgoing one is frozen.
        val from = 1 - slot
        val view = shown[from]
        frameBefore[slot] = (views[view] as TextureView).surfaceTexture?.timestamp
        players[from]?.clearVideoSurface()
        drawsOn[from] = -1
        if (drawsOn[slot] != view) bind(slot, view)
        shown[slot] = view
        return false
    }

    override fun shownOn(slot: Int) = shown[slot]

    // A TextureView shows a frame only once it draws, on the next refresh after the frame
    // arrives. A clip started before then has its next frames released close behind the first,
    // and the view takes the latest: on a Xiaomi TV stick the first two frames were never shown.
    override fun afterShown(slot: Int, then: () -> Unit) {
        val before = frameBefore[slot]
        frameBefore[slot] = null
        val texture = (views[shown[slot]] as TextureView).surfaceTexture
        if (before == null || texture == null) return then()
        var refreshes = 0
        Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                // A frame of its own has been drawn, or long enough has passed not to wait more.
                if (texture.timestamp != before || ++refreshes >= MAX_REFRESHES_TO_SHOW) {
                    then()
                } else {
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        })
    }

    override val drawnByApp: Boolean get() = true

    override fun afterFramesShown(slot: Int, count: Int, then: () -> Unit) {
        val texture = (views[shown[slot]] as TextureView).surfaceTexture ?: return then()
        var last = texture.timestamp
        var seen = 0
        var refreshes = 0
        Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val now = texture.timestamp
                if (now != last) {
                    last = now
                    seen++
                }
                // Enough frames shown, or long enough waited for a clip that has stopped moving.
                if (seen >= count || ++refreshes >= MAX_REFRESHES_FOR_FRAMES) {
                    then()
                } else {
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        })
    }

    // The first refresh after a change draws it; the callback of the one after that runs once it has.
    override fun afterNextDraw(then: () -> Unit) {
        Choreographer.getInstance().postFrameCallback {
            Choreographer.getInstance().postFrameCallback { then() }
        }
    }

    override fun ensureOwnView(slot: Int, keepShown: Boolean) {
        if (drawsOn[slot] >= 0) return
        val other = drawsOn[1 - slot]
        val view = if (other >= 0) 1 - other else shown[slot]
        bind(slot, view)
        if (!keepShown) shown[slot] = view
    }

    override fun settle(active: Int) {
        // A clip already drawing stays where it is: moving it would make it start over on the
        // other view. It can be on a view other than the one it was to be shown on when it was
        // staged during a hard cut, while the clip frozen on screen held that view.
        if (drawsOn[active] >= 0) shown[active] = drawsOn[active]
        val other = 1 - active
        val free = 1 - shown[active]
        // The other slot moves off first, so that the active one's view is free for it.
        if (drawsOn[other] != free) bind(other, free)
        shown[other] = free
        if (drawsOn[active] != shown[active]) bind(active, shown[active])
    }

    private fun bind(slot: Int, view: Int) {
        players[slot]?.setVideoTextureView(views[view] as TextureView)
        drawsOn[slot] = view
    }

    override fun onDecoderInitialized(slot: Int, decoderName: String) = Unit
    override fun onDecoderReleased(slot: Int) = Unit
    override fun onReady(slot: Int) = false
    override fun isStagedWithoutSurface(slot: Int) = false
    override fun takeStill(slot: Int) = false
    override fun clearStill(slot: Int) = Unit
}

/**
 * One SurfaceView that the two slots take turns on. The view never moves or hides at a cut between
 * videos: two stacked surfaces, or one that is moved, can show black while the window catches up.
 *
 * A surface takes one decoder at a time, so the slot that had it lets go first; its last frame
 * stays up until the new decoder draws.
 *
 * A player is given the surface only once its decoder exists. A decoder created with no surface
 * draws through the GPU, like any other layer. One created on the SurfaceView itself may be wired
 * to the chip's hardware video plane, and some TVs blank that plane when the decoder lets go of
 * the surface at the next cut, which shows as a black blink. docs/surfaceview-cuts.md has the
 * measurements and what this order costs.
 */
internal class SharedSurface(
    context: Context,
    private val slots: VideoSlots,
    private val handler: Handler,
) : VideoSurfaces {
    private val view = SurfaceView(context)
    override val views: Array<View> = arrayOf(view, view)
    override val shared = true

    // The slot whose clip belongs on the surface, or -1 before the first clip plays.
    private var owner = -1

    // The slot whose player really has the surface, or -1. It trails [owner] while the owner's
    // decoder does not exist yet.
    private var holder = -1

    // Whether each slot's player has a video decoder open.
    private val decoderUp = BooleanArray(2)

    // Whether each slot's decoder takes the frames it has already decoded along to a new surface.
    // The older OMX decoders do: Android moves their buffers to the new surface with them. Any
    // other decoder is assumed to lose those frames, as the test TV's Codec2 decoder does.
    private val movesFrames = BooleanArray(2)

    // Per slot: the next frame released is the one the staged clip was paused on, drawn on the
    // surface it has just been given. Set on the main thread, cleared on the playback thread.
    private val stillNext = arrayOf(AtomicBoolean(false), AtomicBoolean(false))

    // A new player has no decoder; it gets the surface once it has one.
    override fun onPlayerBuilt(slot: Int, player: ExoPlayer) {
        decoderUp[slot] = false
        movesFrames[slot] = false
        if (holder == slot) holder = -1
    }

    override fun give(slot: Int, opening: Boolean): Boolean {
        // Already on the surface. A slot that owns it without holding it is one whose hard cut
        // failed and was handed back: it still has to be attached, or its decoder never opens.
        if (owner == slot && (holder == slot || !opening)) return false
        if (holder >= 0) slots.player(holder).clearVideoSurfaceView(view)
        holder = -1
        owner = slot
        // A clip that is ready with no decoder reported is on a device that opens none without
        // a surface. One whose decoder is only now being opened ([opening]) is ready already,
        // from having its source opened ahead, and still has to wait for the decoder.
        if (!decoderUp[slot] && (opening || slots.player(slot).playbackState != Player.STATE_READY)) {
            val generation = slots.generation(slot)
            handler.postDelayed({
                if (!slots.released && slots.generation(slot) == generation && owner == slot && holder != slot) {
                    attach(slot)
                }
            }, DECODER_WAIT_MS)
            return true
        }
        return attach(slot)
    }

    override fun onDecoderInitialized(slot: Int, decoderName: String) {
        decoderUp[slot] = true
        movesFrames[slot] = decoderName.startsWith("OMX.")
        if (slot == owner && holder != slot) attach(slot, fresh = true)
    }

    override fun onDecoderReleased(slot: Int) {
        decoderUp[slot] = false
        movesFrames[slot] = false
        // So that the decoder that replaces it is not created on the surface.
        if (holder == slot) {
            slots.player(slot).clearVideoSurfaceView(view)
            holder = -1
        }
    }

    // No decoder reported itself: the player can't open one with no surface.
    override fun onReady(slot: Int): Boolean = slot == owner && holder != slot && attach(slot)

    override fun isStagedWithoutSurface(slot: Int) = slot != owner

    // The clip of a hard cut waits on its first frame until the window has drawn the change of
    // layout that comes with it. Started at once, it queued its next frames 100 ms ahead (see
    // earlySchedulingUs) while the surface was still being resized, and the Xiaomi TV Stick 4K
    // dropped the first five of them at about one hard cut in ten.
    override fun afterShown(slot: Int, then: () -> Unit) {
        Choreographer.getInstance().postFrameCallback {
            Choreographer.getInstance().postFrameCallback { then() }
        }
    }

    override fun takeStill(slot: Int) = stillNext[slot].compareAndSet(true, false)

    override fun clearStill(slot: Int) = stillNext[slot].set(false)

    /** Sets the surface on [slot]'s player. Returns true when the clip starts over on it. */
    private fun attach(slot: Int, fresh: Boolean = false): Boolean {
        holder = slot
        val p = slots.player(slot)
        p.setVideoSurfaceView(view)
        // A decoder that has only just been created has shown nothing yet and has nothing to redo.
        if (fresh) return false
        // A staged clip has already decoded its first frames into buffers of the surface it had
        // while it waited. A decoder that brings them along needs nothing more: the player draws
        // the frame the clip is paused on at once, and the clip's start is the frame after that.
        if (movesFrames[slot]) {
            stillNext[slot].set(true)
            return false
        }
        // Other decoders can't show those frames on the new surface and drop them silently,
        // a third of a second of video on the test TV. A seek makes the decoder start over, on
        // buffers of this surface. A seek to where the player already is does nothing, so it goes
        // a millisecond on and straight back; staying there would skip the clip's first frame.
        // A live stream is left alone: it can't seek, and Media3's RTSP client crashes the process
        // on two seeks in a row. It shows its next frames once the decoder has caught up.
        val seekable = p.isCurrentMediaItemSeekable && !p.isCurrentMediaItemLive &&
            slots.item(slot)?.let(::isRtsp) != true
        if (seekable && (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING)) {
            val position = p.currentPosition
            p.seekTo(position + 1)
            p.seekTo(position)
            return true
        }
        return false
    }

    private companion object {
        // How long a clip waits for its decoder to exist before it takes the surface anyway.
        const val DECODER_WAIT_MS = 1_000L
    }
}

/** How many screen refreshes a TextureView hard cut waits for its first frame to show: about 100 ms. */
private const val MAX_REFRESHES_TO_SHOW = 6

/** How many screen refreshes a start report waits for the clip's frames to show: about 250 ms. */
private const val MAX_REFRESHES_FOR_FRAMES = 15
