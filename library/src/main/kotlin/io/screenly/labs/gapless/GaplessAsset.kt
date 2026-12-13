package io.screenly.labs.gapless

import androidx.compose.runtime.Composable

/**
 * A single piece of media to play: a [Video], an [Image], a [Web] page, a TV [Input], or the app's
 * own [Content]. The type decides how it
 * is rendered. A host that gets a MIME type from its content source can pick the type with
 * [kindOf].
 *
 * Every asset has:
 * - [id]: a unique identifier.
 * - [uri]: a local file path, `content://` URI, or remote URL.
 * - [fit]: how content whose shape differs from the player's is fitted to it.
 * - [backgroundColor]: the colour of the bars around content that doesn't fill the player. Fully
 *   transparent makes the asset see-through, so layers below show where it draws nothing; a web
 *   page then has no white behind it either.
 * - [requestHeaders]: HTTP headers sent with the asset's requests.
 * - [revision]: bumped by the app to make an asset that is otherwise unchanged count as new.
 *
 * Two assets are the same when they are equal in every field, [revision] included, except a
 * [Content]'s composable. [GaplessController.play] with a list keeps an asset that is the same as
 * the one on screen in its layer, and [GaplessController.play] cuts to a staged asset only if it
 * is the same as the one played.
 */
public sealed interface GaplessAsset {
    /** Unique identifier for this asset. */
    public val id: String

    /** Local file path, `content://` URI, or remote URL to the media. */
    public val uri: String

    /**
     * How content whose shape differs from the player's is fitted to it: scaled to fit inside, to
     * cover, stretched, or at its own size. Defaults to [GaplessFit.Contain], which shows all of
     * it with bars around it.
     */
    public val fit: GaplessFit

    /**
     * The colour of the bars around content that doesn't fill the player, as ARGB, such as
     * `0xFF202020.toInt()` or `Color.White.toArgb()`. Defaults to opaque black. A transparent
     * colour shows black, the player's own background.
     */
    public val backgroundColor: Int

    /**
     * HTTP headers sent with the asset's requests, such as `Authorization` or a cookie. Each type
     * says which requests carry them. RTSP streams and local files ignore them. Names can't be
     * blank or contain spaces or colons, and values can't contain line breaks.
     */
    public val requestHeaders: Map<String, String>

    /**
     * Where on the player the asset is shown. The default fills the player. Each asset has its
     * own, so one cut can move content to another part of the screen.
     */
    public val placement: GaplessPlacement

    /**
     * Which layer of the player the asset plays in. Each layer shows one asset at a time and has
     * its own next asset: [GaplessController.play] replaces what is in the asset's layer and leaves
     * the other layers playing. Higher layers are drawn over lower ones. The default is 0.
     *
     * To show a video with a ticker under it, play the videos in layer 0 with a placement that
     * leaves the bottom free, and the ticker in layer 1 with a placement at the bottom.
     */
    public val layer: Int

    /**
     * Bumped by the app to make an asset count as new when nothing else about it changed: a file
     * replaced on the server under the same address, or a page to load afresh. [GaplessController.play]
     * with a list then loads it again and cuts to it instead of keeping the one on screen. Defaults
     * to 0.
     */
    public val revision: Int

    /**
     * A video file or stream, played by ExoPlayer. A file with sound and no video track, such as
     * an MP3, plays too: the layer shows [backgroundColor] while it does, and it holds no video
     * decoder. Whether to give the library such files is the app's choice.
     *
     * @property mimeType The video's MIME type, such as `video/mp4` or `application/x-mpegURL`.
     * Only needed for a stream whose URL doesn't show what it is: ExoPlayer recognises `.m3u8`,
     * `.mpd` and `.ism` URLs and `rtsp://` on its own, and works out a file's format from its
     * content. When given, it must be a `video/` type or an HLS, DASH, SmoothStreaming or RTSP
     * stream type; matching ignores case and parameters such as `; codecs=...`.
     * @property width Width of the video in pixels, if known. With [height], it sizes the video
     * slot until the decoder reports the real frame size; leaving both null is fine.
     * @property height Height of the video in pixels, if known. See [width].
     * @property volume Playback volume, from 0.0 (silent) to 1.0 (full). Defaults to 0.0.
     * @property durationMs Optional clip length, in milliseconds. When set, the video is clipped to
     * this duration so it ends at a fixed point instead of playing its full natural length. The
     * host still drives the transition with [GaplessController.play]; if the clip reaches this end
     * before then, it holds on the last frame (it never auto-advances). VOD only; leave null for
     * live streams.
     * @property requestHeaders Sent with every request for the video: the file, or a stream's
     * manifest, segments and keys.
     * @property rtspTransport RTSP streams only: whether the video arrives over UDP, the default,
     * or TCP. See [GaplessRtspTransport]. Other videos ignore it.
     * @property timeline Experimental. Keeps the clip to a start time on the controller's clock
     * wherever it plays; see [GaplessTimeline]. Null, the default, plays it freely, unless
     * [GaplessController.play] gives a start time. It isn't part of what makes two assets the same:
     * a layout that states a kept clip's timeline again keeps the clip and takes the new timeline.
     * VOD only.
     * @property startPositionMs Where in the clip to start, in milliseconds, each time it's loaded:
     * for example where it was when the app last saved [GaplessController.videoPosition], to resume
     * after a restart. Null, the default, starts at the beginning. A [timeline] decides the position
     * instead when there is one. Like the timeline, it isn't part of what makes two assets the same.
     * VOD only.
     */
    public data class Video(
        override val id: String,
        override val uri: String,
        val mimeType: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val volume: Float = 0f,
        val durationMs: Long? = null,
        override val fit: GaplessFit = GaplessFit.Contain,
        override val backgroundColor: Int = BLACK,
        override val requestHeaders: Map<String, String> = emptyMap(),
        override val placement: GaplessPlacement = GaplessPlacement.Full,
        override val layer: Int = 0,
        val rtspTransport: GaplessRtspTransport = GaplessRtspTransport.Udp,
        override val revision: Int = 0,
        val timeline: GaplessTimeline? = null,
        val startPositionMs: Long? = null,
    ) : GaplessAsset

    /**
     * A still or animated image, decoded by Coil: JPEG, PNG, WebP, GIF, SVG and anything else the
     * platform decodes. It is decoded at the player's size, or at its own with [GaplessFit.Original].
     *
     * @property animationLoops Animated images only (GIF, and animated WebP on Android 9 and up):
     * how many times the animation plays. Null, the default, loops it until the next
     * [GaplessController.play]. With a count it plays that many times from its first frame, stops
     * on its last, and [GaplessEvent.Completed] is emitted, as for a video that reaches its end.
     * Still images ignore it.
     * @property requestHeaders Sent with the image's download.
     */
    public data class Image(
        override val id: String,
        override val uri: String,
        val animationLoops: Int? = null,
        override val fit: GaplessFit = GaplessFit.Contain,
        override val backgroundColor: Int = BLACK,
        override val requestHeaders: Map<String, String> = emptyMap(),
        override val placement: GaplessPlacement = GaplessPlacement.Full,
        override val layer: Int = 0,
        override val revision: Int = 0,
    ) : GaplessAsset

    /**
     * A web page, shown in a WebView.
     *
     * @property viewportWidth The width in CSS pixels the page is laid out at, whatever the
     * player's size and the screen's density: a page made for 1920x1080 is given 1920 x 1080 and
     * scaled to fit the player as [fit] says. Leave it and [viewportHeight] null to lay the page
     * out at the player's own size, as a browser would; [fit] then has no effect.
     * @property viewportHeight The height in CSS pixels the page is laid out at. See [viewportWidth].
     * @property refreshIntervalMs Reload interval in milliseconds. Null means no auto-refresh. A new
     * copy of the page loads out of sight and replaces the one on screen once it has painted. While
     * the next asset is a web page staged with `prepareNext`, each refresh loads that page again
     * afterwards, since the two share the one hidden WebView.
     * @property javaScript A script run in every document the page loads, before the page's own
     * scripts and before anything is drawn, so styles it injects apply from the first paint. Use
     * it to hide cookie banners or scrollbars, fit a page to the screen, or sign in. It runs again
     * on every navigation and refresh. To act on elements that appear later, use a
     * MutationObserver. On WebView versions too old to run scripts that early (before WebView 87),
     * it runs once the page first paints instead.
     * @property javaScriptOrigins The origins [javaScript] may run in, such as
     * `https://example.com`, so a redirect to a sign-in page elsewhere doesn't get it. `*` allows
     * every origin. Null, the default, allows the page's own origin for http and https pages and
     * every origin otherwise.
     * @property waitForPageReady The page isn't ready to be shown when it first paints but when it
     * calls `gapless.ready()`, for example once a dashboard has loaded its data or a sign-in has
     * finished. The page itself or [javaScript] can make the call. A page that never calls it is
     * shown anyway when [GaplessController.play] times out waiting, as an unpainted page is. Any
     * page in the WebView can call `gapless.ready()`, but it only ever decides when to show the page.
     * @property muted Keep the page silent while it is on screen, as it already is while it loads
     * out of sight. Off by default. A page has no volume level, only sound or none. It needs a
     * WebView that supports muting; on an older one the page is not muted.
     * @property requestHeaders Sent with the request for the page itself, and again on each
     * refresh, not with the scripts, images or frames it loads; those use the page's cookies.
     */
    public data class Web(
        override val id: String,
        override val uri: String,
        val viewportWidth: Int? = null,
        val viewportHeight: Int? = null,
        val refreshIntervalMs: Long? = null,
        val javaScript: String? = null,
        val javaScriptOrigins: Set<String>? = null,
        val waitForPageReady: Boolean = false,
        val muted: Boolean = false,
        override val fit: GaplessFit = GaplessFit.Contain,
        override val backgroundColor: Int = BLACK,
        override val requestHeaders: Map<String, String> = emptyMap(),
        override val placement: GaplessPlacement = GaplessPlacement.Full,
        override val layer: Int = 0,
        override val revision: Int = 0,
    ) : GaplessAsset

    /**
     * A TV input, such as an HDMI port with a set-top box on it, shown live in a [android.media.tv.TvView].
     * Only devices whose maker provides a TV input service have inputs: most TVs do, sticks and
     * boxes don't. List them with [android.media.tv.TvInputManager.getTvInputList]; only
     * passthrough inputs such as HDMI and composite can be shown, not tuner channels.
     *
     * An input can't be staged ahead of its cut: tuning one takes the TV's video path. The layer
     * keeps showing what it showed until the input's picture arrives, usually within a second,
     * and [GaplessEvent.Started] comes then. An input that shows no picture within 10 seconds, or
     * loses it later, is reported with [GaplessEvent.Error]. Like a video on a SurfaceView, an
     * input is drawn beneath every other layer, it can't be shown in a rotated player, and only
     * one can be shown at a time. Playing the same input again keeps it tuned.
     *
     * @property inputId The input's id, from [android.media.tv.TvInputInfo.getId]. It is also the
     * asset's [uri].
     * @property volume The input's sound, from 0.0 (silent) to 1.0 (full). Defaults to 0.0.
     */
    public data class Input(
        override val id: String,
        val inputId: String,
        val volume: Float = 0f,
        override val fit: GaplessFit = GaplessFit.Contain,
        override val backgroundColor: Int = BLACK,
        override val placement: GaplessPlacement = GaplessPlacement.Full,
        override val layer: Int = 0,
        override val revision: Int = 0,
    ) : GaplessAsset {
        override val uri: String get() = inputId

        /** An input makes no HTTP requests. */
        override val requestHeaders: Map<String, String> get() = emptyMap()
    }

    /**
     * The app's own Compose UI shown as an asset: a clock, a queue panel, a menu board, the song
     * now playing. It is cut to, placed and layered like any other asset, and it costs far less
     * than a web page: no WebView, no page load. The app keeps what it shows current itself.
     *
     * The next content is composed out of sight in the layer's second slot when it is staged, so
     * the cut to it is seamless, and [GaplessEvent.Started] comes once it has been drawn. It fills
     * its [placement] on [backgroundColor]; [fit] has no effect.
     *
     * Two `Content` assets with the same [id], [revision], [backgroundColor], [placement] and
     * [layer] are the same, whatever their [content]: playing the layer again with
     * [GaplessController.play] keeps the one on screen, composable and all. Bump [revision] to
     * replace it with a new one.
     *
     * @property content What to show. It fills the asset's placement.
     */
    public data class Content(
        override val id: String,
        val content: @Composable () -> Unit,
        override val backgroundColor: Int = BLACK,
        override val placement: GaplessPlacement = GaplessPlacement.Full,
        override val layer: Int = 0,
        override val revision: Int = 0,
    ) : GaplessAsset {
        /** App content has no address: this is `content:` and the [id]. */
        override val uri: String get() = "content:$id"

        /** App content fills its placement; fit has no effect. */
        override val fit: GaplessFit get() = GaplessFit.Contain

        /** App content makes no requests of its own through the library. */
        override val requestHeaders: Map<String, String> get() = emptyMap()
    }

    /** Which asset type plays a MIME type, or which a layer allows; see [GaplessAsset.kindOf]. */
    public enum class Kind { Video, Image, Web, Input, Content }

    public companion object {
        private const val BLACK = 0xFF000000.toInt()

        private val STREAMING_MIMES = setOf(
            "application/x-mpegurl",
            "application/vnd.apple.mpegurl",
            "application/dash+xml",
            "application/vnd.ms-sstr+xml",
            "application/x-rtsp",
        )
        private val WEB_MIMES = setOf("text/html", "application/xhtml+xml")

        /**
         * The asset type that plays [mimeType], or null if none does: [Kind.Video] for `video/`
         * types and HLS, DASH, SmoothStreaming and RTSP streams, [Kind.Image] for `image/` types,
         * and [Kind.Web] for `text/html` and `application/xhtml+xml`. Matching ignores case and
         * parameters such as `; charset=utf-8`.
         */
        public fun kindOf(mimeType: String): Kind? {
            val base = mimeType.substringBefore(';').trim().lowercase()
            return when {
                base.startsWith("video/") || base in STREAMING_MIMES -> Kind.Video
                base.startsWith("image/") -> Kind.Image
                base in WEB_MIMES -> Kind.Web
                else -> null
            }
        }
    }
}
