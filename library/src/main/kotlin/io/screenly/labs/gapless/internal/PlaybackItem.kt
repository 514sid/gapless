package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessPlacement
import java.util.UUID

internal sealed class PlaybackItem {
    val playbackId: UUID = UUID.randomUUID()
    var preparedAt: Long = 0L
    var startedAt: Long = 0L

    /** Wall-clock time a timed play committed this item's cut, staged; 0 if it wasn't one. */
    var timedCutAt: Long = 0L

    /** The cut that plays this item, set once a play or start asks for it; null if none did. */
    var cutId: UUID? = null
    var assetId: String = ""

    /**
     * @param sizeHint The asset's declared size, used to lay out the slot before the decoder
     * reports the real video size. Null when the asset declared no size.
     */
    data class Video(
        val uri: String,
        /** Null lets ExoPlayer work the format out from the URI and the content. */
        val mimeType: String? = null,
        val sizeHint: ContentSize? = null,
        val volume: Float = 0f,
        val durationMs: Long? = null,
        val framing: Framing = Framing(),
        /** Sent with every request for the clip: the file, or a stream's manifest and segments. */
        val requestHeaders: Map<String, String> = emptyMap(),
        /** An RTSP stream's video comes over TCP from the start, with no attempt at UDP first. */
        val rtspOverTcp: Boolean = false,
    ) : PlaybackItem() {
        /** The asset's own timeline, or one set at play time from a start time; null plays unanchored. */
        @Volatile var timeline: VideoTimeline? = null

        /** [timeline] is the asset's own, which a start time given to play doesn't replace. */
        var hasAssetTimeline = false

        /** Where the clip starts, for one resumed on new players; null for its beginning. */
        @Volatile var startPositionMs: Long? = null
    }

    data class Image(
        val model: Any,
        val framing: Framing = Framing(),
        /** How many times an animated image plays; null loops it until it is cut away from. */
        val animationLoops: Int? = null,
        val requestHeaders: Map<String, String> = emptyMap(),
    ) : PlaybackItem()

    /**
     * @param javaScript Run at the start of every document, in [javaScriptOrigins].
     * @param waitForReady Not ready to show until the page calls `gapless.ready()`.
     * @param viewport The page's own size: it is laid out at this many CSS pixels and fitted to the
     * player as [framing] says. Null lays it out at the player's size.
     */
    data class Web(
        val url: String,
        val refreshIntervalMs: Long = 0L,
        val javaScript: String? = null,
        val javaScriptOrigins: Set<String> = emptySet(),
        val waitForReady: Boolean = false,
        /** The page stays silent while it is shown. */
        val muted: Boolean = false,
        /** The size in CSS pixels to lay the page out at, scaled to the player; null fills it. */
        val viewport: ContentSize? = null,
        val framing: Framing = Framing(),
        /** Sent with the request for the page itself, not the resources it loads. */
        val requestHeaders: Map<String, String> = emptyMap(),
    ) : PlaybackItem()

    /** The app's own composable. */
    data class Content(
        val content: @androidx.compose.runtime.Composable () -> Unit,
        val framing: Framing = Framing(),
    ) : PlaybackItem()

    /** A TV input such as an HDMI port, shown in a TvView. */
    data class Input(
        val inputId: String,
        val volume: Float = 0f,
        val framing: Framing = Framing(),
    ) : PlaybackItem()
}
