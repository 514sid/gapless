package io.screenly.labs.gapless.sample

import android.content.Context
import android.util.Log
import androidx.lifecycle.LifecycleCoroutineScope
import io.screenly.labs.gapless.GaplessAudio
import io.screenly.labs.gapless.GaplessAudioEvent
import io.screenly.labs.gapless.GaplessAudioTrack
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Loops the two sample tracks on a [GaplessAudio] channel, apart from the visual playlist:
 * `--es audio music`. Each track is staged as the one before it starts, so they join with no gap.
 */
class BackgroundMusic(context: Context, private val scope: LifecycleCoroutineScope, volume: Float) : AutoCloseable {
    private val audio = GaplessAudio(context).also { it.volume = volume }
    private val tracks = listOf("audio_track_a", "audio_track_b").map {
        GaplessAudioTrack(it, "file:///android_asset/samples/$it.mp3")
    }
    private var index = 0

    fun start() {
        scope.launch {
            audio.events.collect { event ->
                Log.d(TAG, "${event.javaClass.simpleName}: ${event.track.id} ${(event as? GaplessAudioEvent.Error)?.message ?: ""}")
                if (event is GaplessAudioEvent.Started) {
                    index = (index + 1) % tracks.size
                    audio.prepareNext(tracks[index])
                }
            }
        }
        scope.launch {
            audio.current.filterNotNull().distinctUntilChanged().collect { state ->
                Log.d(TAG, "Now playing: ${state.track.id} title=${state.info.title} artist=${state.info.artist} " +
                    "album=${state.info.album} artwork=${state.info.artwork?.size ?: 0} bytes duration=${state.durationMs}")
            }
        }
        audio.play(tracks[index])
    }

    override fun close() {
        audio.close()
    }

    private companion object {
        const val TAG = "SampleMusic"
    }
}
