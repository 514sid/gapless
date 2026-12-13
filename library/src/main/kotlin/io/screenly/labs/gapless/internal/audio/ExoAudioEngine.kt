package io.screenly.labs.gapless.internal.audio

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import io.screenly.labs.gapless.GaplessAudioInfo
import java.util.UUID

/** Plays audio tracks back to back with Media3's playlist, which trims encoder padding between them. */
@OptIn(UnstableApi::class)
internal class ExoAudioEngine(context: Context) : AudioEngine, Player.Listener {
    override var listener: AudioEngine.Listener? = null

    /** The items in the player's playlist, by playback id, for the headers and callbacks. */
    private val items = LinkedHashMap<String, AudioItem>()

    private val player: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                ResolvingDataSource.Factory(DefaultDataSource.Factory(context)) { dataSpec ->
                    val headers = headersFor(dataSpec.uri)
                    if (headers.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(headers)
                }
            )
        )
        // No audio focus: signage plays its music alongside its videos' sound, and nothing but the
        // app should pause it.
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            /* handleAudioFocus = */ false,
        )
        .build()
        .also { p ->
            // Sound only: a cover image stored as a video track mustn't open a video decoder.
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            p.addListener(this)
        }

    /** The item that has started to sound, so an item's start is reported once. */
    private var reportedStart: String? = null

    override var volume: Float
        get() = player.volume
        set(value) { player.volume = value }

    override val positionMs: Long get() = player.currentPosition.coerceAtLeast(0)

    override fun play(first: AudioItem, next: AudioItem?) {
        items.clear()
        reportedStart = null
        val list = listOfNotNull(first, next)
        list.forEach { items[it.playbackId.toString()] = it }
        player.setMediaItems(list.map(::mediaItem), /* resetPosition = */ true)
        player.prepare()
        player.playWhenReady = true
    }

    override fun setNext(next: AudioItem?) {
        val current = player.currentMediaItemIndex
        // Drop whatever followed the item playing, then queue the new next one.
        val after = current + 1
        if (player.mediaItemCount > after) {
            player.getMediaItemAt(after).mediaId.let { items.remove(it) }
            player.removeMediaItems(after, player.mediaItemCount)
        }
        if (next != null) {
            items[next.playbackId.toString()] = next
            player.addMediaItem(mediaItem(next))
        }
    }

    override fun stop() {
        player.stop()
        player.clearMediaItems()
        items.clear()
        reportedStart = null
    }

    override fun release() {
        player.removeListener(this)
        player.release()
        items.clear()
    }

    private fun mediaItem(item: AudioItem) = MediaItem.Builder()
        .setMediaId(item.playbackId.toString())
        .setUri(item.track.uri)
        .build()

    private fun headersFor(uri: Uri): Map<String, String> {
        val text = uri.toString()
        return items.values.firstOrNull { it.track.uri == text }?.track?.requestHeaders.orEmpty()
    }

    private fun currentItem(): AudioItem? = player.currentMediaItem?.mediaId?.let { items[it] }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) reportStart()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
        reportStart()
        // The item before it is done with: keep the playlist to the current item and the next.
        val index = player.currentMediaItemIndex
        if (index > 0) {
            for (i in 0 until index) items.remove(player.getMediaItemAt(i).mediaId)
            player.removeMediaItems(0, index)
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) reportInfo()
        if (playbackState != Player.STATE_ENDED) return
        val item = currentItem() ?: return
        reportedStart = null
        listener?.onQueueEnded(item)
    }

    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
        reportInfo()
    }

    override fun onPlayerError(error: PlaybackException) {
        val item = currentItem() ?: return
        Log.w(TAG, "Audio track ${item.track.id} failed: ${error.errorCodeName}", error)
        // The player stops on an error. Whatever was queued after it starts over from the channel.
        items.clear()
        reportedStart = null
        player.clearMediaItems()
        listener?.onError(item, error.message ?: error.errorCodeName)
    }

    private fun reportStart() {
        val item = currentItem() ?: return
        val id = item.playbackId.toString()
        if (reportedStart == id || !player.isPlaying) return
        reportedStart = id
        listener?.onStarted(item, info(), duration())
    }

    private fun reportInfo() {
        val item = currentItem() ?: return
        listener?.onInfo(item, info(), duration())
    }

    private fun info(): GaplessAudioInfo {
        val m = player.mediaMetadata
        return GaplessAudioInfo(
            title = m.title?.toString(),
            artist = (m.artist ?: m.albumArtist)?.toString(),
            album = m.albumTitle?.toString(),
            artwork = m.artworkData,
        )
    }

    private fun duration(): Long? = player.duration.takeIf { it != C.TIME_UNSET && !player.isCurrentMediaItemLive }

    private companion object {
        const val TAG = "GaplessAudio"
    }
}
