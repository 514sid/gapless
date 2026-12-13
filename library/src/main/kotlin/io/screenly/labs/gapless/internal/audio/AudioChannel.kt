package io.screenly.labs.gapless.internal.audio

import io.screenly.labs.gapless.GaplessAudioEvent
import io.screenly.labs.gapless.GaplessAudioInfo
import io.screenly.labs.gapless.GaplessAudioState
import io.screenly.labs.gapless.GaplessAudioTrack
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/** One track queued in an [AudioEngine]: the play it is, and what to load. */
internal data class AudioItem(val playbackId: UUID, val track: GaplessAudioTrack)

/**
 * The player under an audio channel: plays a current item and the one after it with no gap, and
 * reports what happens to them. All calls and callbacks are on one thread.
 */
internal interface AudioEngine {
    interface Listener {
        /**
         * [item] started to sound: the first one played, or the next one taking over. [info] and
         * [durationMs] are what is known of it so far; [onInfo] follows with more.
         */
        fun onStarted(item: AudioItem, info: GaplessAudioInfo, durationMs: Long?)

        /** [item] played to its end, and nothing followed it. */
        fun onQueueEnded(item: AudioItem)

        /** [item] couldn't be loaded or played. The engine has stopped. */
        fun onError(item: AudioItem, message: String)

        /** What [item]'s file says about itself, and its length once known. */
        fun onInfo(item: AudioItem, info: GaplessAudioInfo, durationMs: Long?)
    }

    var listener: Listener?

    /** Plays [first] now, with [next] queued after it. */
    fun play(first: AudioItem, next: AudioItem?)

    /** Replaces what follows the item playing with [next], or nothing. */
    fun setNext(next: AudioItem?)

    fun stop()

    fun release()

    var volume: Float

    val positionMs: Long
}

/** The logic of [io.screenly.labs.gapless.GaplessAudio]: which play is current, which is next, and the events. */
internal class AudioChannel(private val engine: AudioEngine) : AudioEngine.Listener {
    private val _events = MutableSharedFlow<GaplessAudioEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<GaplessAudioEvent> = _events

    private val _current = MutableStateFlow<GaplessAudioState?>(null)
    val current: StateFlow<GaplessAudioState?> = _current

    /** What the engine is playing or loading now, whether or not it has started to sound. */
    private var playing: AudioItem? = null
    private var started = false
    private var next: AudioItem? = null
    private var closed = false

    var volume: Float = 1f
        set(value) {
            field = value
            applyVolume()
        }

    val positionMs: Long get() = if (started) engine.positionMs else 0L

    init {
        engine.listener = this
    }

    fun play(track: GaplessAudioTrack) {
        if (closed) return
        endPlaying()
        next = null
        val item = AudioItem(UUID.randomUUID(), track)
        playing = item
        applyVolume()
        engine.play(item, null)
    }

    fun prepareNext(track: GaplessAudioTrack) {
        if (closed) return
        if (playing == null) {
            play(track)
            return
        }
        val item = AudioItem(UUID.randomUUID(), track)
        next = item
        engine.setNext(item)
    }

    fun stop() {
        if (closed) return
        engine.stop()
        endPlaying()
        next = null
    }

    fun close() {
        if (closed) return
        stop()
        closed = true
        engine.listener = null
        engine.release()
    }

    override fun onStarted(item: AudioItem, info: GaplessAudioInfo, durationMs: Long?) {
        val previous = playing
        if (previous != null && previous.playbackId != item.playbackId) {
            // The next track took over: the one before it played to its end.
            if (started) {
                emit(GaplessAudioEvent.Completed(previous.track, previous.playbackId))
                emit(GaplessAudioEvent.Ended(previous.track, previous.playbackId))
            }
            if (next?.playbackId == item.playbackId) next = null
        }
        if (playing?.playbackId == item.playbackId && started) return
        playing = item
        started = true
        applyVolume()
        _current.value = GaplessAudioState(item.track, item.playbackId, info, durationMs)
        emit(GaplessAudioEvent.Started(item.track, item.playbackId))
    }

    override fun onQueueEnded(item: AudioItem) {
        if (playing?.playbackId != item.playbackId) return
        if (started) emit(GaplessAudioEvent.Completed(item.track, item.playbackId))
        endPlaying()
        // A track staged too late to be queued, as the queue ran out, plays now.
        next?.let { staged ->
            next = null
            playing = staged
            applyVolume()
            engine.play(staged, null)
        }
    }

    override fun onError(item: AudioItem, message: String) {
        emit(GaplessAudioEvent.Error(item.track, item.playbackId, message))
        val staged = next?.takeIf { it.playbackId != item.playbackId }
        if (playing?.playbackId == item.playbackId) endPlaying() else if (next?.playbackId == item.playbackId) next = null
        if (staged != null && playing == null) {
            next = null
            playing = staged
            applyVolume()
            engine.play(staged, null)
        }
    }

    override fun onInfo(item: AudioItem, info: GaplessAudioInfo, durationMs: Long?) {
        val state = _current.value ?: return
        if (state.playbackId != item.playbackId) return
        _current.value = state.copy(info = info, durationMs = durationMs)
    }

    /** Takes the current play off: [GaplessAudioEvent.Ended] if it had started to sound. */
    private fun endPlaying() {
        val item = playing ?: return
        if (started) emit(GaplessAudioEvent.Ended(item.track, item.playbackId))
        playing = null
        started = false
        _current.value = null
    }

    private fun applyVolume() {
        engine.volume = volume * (playing?.track?.volume ?: 1f)
    }

    private fun emit(event: GaplessAudioEvent) {
        _events.tryEmit(event)
    }
}
