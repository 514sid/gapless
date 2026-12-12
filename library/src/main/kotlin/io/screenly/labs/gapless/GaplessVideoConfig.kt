package io.screenly.labs.gapless

/**
 * Configuration for the two ExoPlayers the library plays video with. One plays while the other
 * loads the next clip, so a cut only swaps which one is on screen.
 *
 * @param enableDecoderFallback When the preferred (usually hardware) decoder fails to open, try the
 * device's other decoders, typically a software one, instead of failing. Off by default: a hardware
 * decoder usually fails to open because the device's decoders are all in use, and a software decoder
 * taking over then decodes on the CPU, which stutters on the weak CPUs of TVs and signage players.
 * Off, a second decoder that can't open makes the player switch to hard cuts instead, which keep
 * every clip on the hardware decoder but hold the last frame briefly at each cut. Formats that only
 * a software decoder supports play in software either way; this only decides what happens when the
 * first choice won't open.
 * @param minBufferMs Minimum duration of media to buffer before playback can start, in milliseconds.
 * @param maxBufferMs Maximum duration of media to buffer at any point, in milliseconds.
 * @param bufferForPlaybackMs Duration of media buffered before playback starts or resumes, in milliseconds.
 * @param bufferForPlaybackAfterRebufferMs Duration of media buffered to resume after a rebuffer, in milliseconds.
 * @param stallTimeoutMs How long the playing video may sit without advancing (stuck buffering a
 * stream, a hung decoder), or advance with no new frame on screen, before the player restarts it,
 * in milliseconds. Repeated stalls end in a [GaplessEvent.PlaybackError]. Zero or negative
 * disables the check. Separately, a video decoder that opens and draws nothing within 5 seconds
 * counts as one that failed to open, which is how many TV chips fail when their video memory runs
 * out.
 * @param targetBufferBytes The most media each player buffers, in bytes, whatever the durations
 * above allow. Buffers are on the Java heap, and there are two players, so this
 * bounds video memory at about twice this value. Defaults to 32 MB, about 5 seconds of 50 Mbps 4K.
 * Zero or negative uses Media3's own limit of up to about 144 MB per player.
 * @param hardCuts Never load the next clip while another one plays: every cut from one video to
 * another is a hard cut, where the outgoing clip holds its last frame while the next clip's decoder
 * opens. [GaplessController.prepareNext] still accepts a video and opens its file or stream, so the
 * cut only has to open the decoder.
 * Off by default. The player switches to hard cuts on its own only when a second decoder fails to
 * open or draws nothing, since the next clip can't be staged then, and reports that as a
 * [GaplessEvent.Recovered]. Running two decoders can also go wrong in ways that don't fail outright,
 * such as glitches, a crashed media service, a hung decoder or the clip on screen losing its
 * decoder; the player doesn't guess from those, and reports what it can as
 * [GaplessEvent.Recovered] for the app to decide. Cuts to images and web
 * pages are unaffected, as is the first clip given to [GaplessController.start].
 * @param maxVideoDecoders The most video decoders the player uses at once, across all its layers,
 * or null for no limit. Each layer that plays video uses up to two: one for the clip on screen and
 * one for the next clip, which is what makes its cuts seamless. Two layers of video would use four,
 * and most TV and signage chips have fewer; without a limit each layer finds that out by failing,
 * and a clip playing in one layer can lose its decoder to a clip another layer is staging. With a
 * limit, the clip on screen in each layer always gets a decoder, taking one from a clip that is
 * only staged if none is spare, and a next clip gets one only while one is spare. Without one its
 * cut is a hard cut, decided clip by clip. Set it to what the device runs reliably at the
 * resolution you play.
 * @param maxLargeVideoDecoders The most video decoders the player holds at once, across all its
 * layers, for clips larger than 1080p (more than 1920 x 1088 pixels), or null for no limit.
 * Defaults to 1. A 4K decoder takes four times the video memory of a 1080p one, and many TV and
 * signage chips can't fit two: the second opens and never draws, or freezes partway, and on some
 * the memory stays taken until the device restarts. With the limit, a large clip is staged with a
 * decoder only while fewer large clips than this hold one; otherwise its cut is a hard cut, where
 * the outgoing clip's last frame holds while the next clip's decoder opens. Cuts between clips at
 * 1080p or below are unaffected. The size comes from the asset's declared width and height, or
 * from the file itself when it declares none. Raise it on a device you have seen play two large
 * clips at once, cut after cut.
 * @param playBeyondDecoderCapabilities Off by default. A video whose size, frame rate or profile is
 * beyond what the device's decoder declares it can play, such as 4K H.264 on a decoder that
 * declares 1080p, fails at once with a [GaplessEvent.PlaybackError] instead of being tried. Such a
 * decoder may play a clip or two and then fail to open, or hang, and on some TV chips (Amlogic S4)
 * the video memory it took stays taken until the device restarts. On, the video is played anyway,
 * as ExoPlayer does by default; for a device whose decoders declare less than they play. Either
 * way, a decoder error on such a video is reported at once, not retried.
 * @param rejectOverDecoderLimit Off by default. What happens when more layers want to show video
 * than [maxVideoDecoders] allows. Off, the clip is played anyway, one decoder over the limit, and
 * the device decides what happens. On, the clip is not played: the layer keeps what it was showing
 * and the clip gets a [GaplessEvent.PlaybackError]. Either way a
 * [GaplessEvent.DecoderLimitReached] says so. It does nothing without [maxVideoDecoders].
 * @param surfaceView Off by default. Draw video on a `SurfaceView`, which the system composites by
 * itself, so that a web page or anything else redrawn in the player can't hold video frames back.
 * On TV chips a busy page beside a `TextureView` video, the default, can make the video stutter.
 * A layer's two players then take turns on one `SurfaceView`. A cut between videos shows no black,
 * but the outgoing clip's last frame holds a little longer than with `TextureView`. A hard cut shows black
 * where `TextureView` holds the last frame, which is every video cut when [maxVideoDecoders] or
 * the device leaves no spare decoder. It only applies while the player's rotation is [GaplessRotation.Deg0]: a
 * `SurfaceView` can't be turned, so a rotated player keeps using `TextureView`. Video then sits
 * beneath everything else the player draws: an image or page in a higher layer still covers it,
 * but two layers of video must not overlap.
 * Frames go to a `SurfaceView` about 100 ms ahead of their time instead of Media3's 50, rounded
 * to whole refreshes of the display, which keeps 60 fps smooth on sticks that drop most of its
 * frames at the default.
 * @param reuseDecoder Off by default. A video file that follows another video file in a layer, with
 * the same codec, profile, colour, size and frame rate, and unless muted the same audio codec,
 * sample rate and channels, is queued behind it in the same player and plays on the same decoders.
 * Such a cut loses no frame, and no second decoder runs while the clip on screen plays, which on a
 * slow TV costs the clip on screen frames as the next one starts. The next clip's formats are read
 * when it is prepared, without a decoder; one that differs is staged on its own decoder as usual.
 * Encode a playlist alike to get the most from it. Streams (HLS, DASH, RTSP), clips with other
 * request headers, and a clip that plays sound after a muted one, or the other way round, take the
 * usual way, and so does a clip prepared after the clip on screen has ended. The player plays on
 * into the queued clip when the clip on screen ends, so its first frame is on time; its `Started`
 * comes once [GaplessController.play] asks for it, with the time it really began. A `play()` more
 * than half a second before the end cuts at once, on the same decoder.
 */
public data class GaplessVideoConfig(
    val enableDecoderFallback: Boolean = false,
    val minBufferMs: Int = 1_000,
    val maxBufferMs: Int = 3_000,
    val bufferForPlaybackMs: Int = 500,
    val bufferForPlaybackAfterRebufferMs: Int = 1_000,
    val stallTimeoutMs: Long = 15_000,
    val targetBufferBytes: Int = 32 * 1024 * 1024,
    val hardCuts: Boolean = false,
    val maxVideoDecoders: Int? = null,
    val surfaceView: Boolean = false,
    val rejectOverDecoderLimit: Boolean = false,
    val maxLargeVideoDecoders: Int? = 1,
    val playBeyondDecoderCapabilities: Boolean = false,
    val reuseDecoder: Boolean = false,
) {
    init {
        require(maxVideoDecoders == null || maxVideoDecoders >= 1) { "maxVideoDecoders must be at least 1, was $maxVideoDecoders" }
        require(maxLargeVideoDecoders == null || maxLargeVideoDecoders >= 1) {
            "maxLargeVideoDecoders must be at least 1, was $maxLargeVideoDecoders"
        }
    }
}

/**
 * This config with the settings that apply to running players reset to their defaults. Two
 * configs that differ only in those need no new players: [stallTimeoutMs], [hardCuts],
 * [reuseDecoder] and [playBeyondDecoderCapabilities] take effect at the next clip or cut.
 */
internal fun GaplessVideoConfig.withoutLiveSettings(): GaplessVideoConfig = copy(
    stallTimeoutMs = 0,
    hardCuts = false,
    reuseDecoder = false,
    playBeyondDecoderCapabilities = false,
)
