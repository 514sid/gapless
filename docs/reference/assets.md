# `GaplessAsset`

An asset is a `GaplessAsset.Video`, a `GaplessAsset.Image`, a `GaplessAsset.Web` page, a TV's
`GaplessAsset.Input` (see [TV inputs](#tv-inputs)) or the app's own `GaplessAsset.Content` (see
[App content](#app-content)). Each has only the fields that apply to it. All of them share these:

```kotlin
id              = "unique-id",          // stable across list updates
uri             = "https://...",        // local path, content://, or remote URL
fit             = GaplessFit.Contain,   // Contain (default), Cover, Stretch or Original
backgroundColor = 0xFF000000.toInt(),   // ARGB colour of the bars around content that doesn't fill the player
requestHeaders  = mapOf("Authorization" to "Bearer ..."), // sent with the asset's requests
placement       = GaplessPlacement.Full, // the part of the player it fills, as fractions; the default is all of it
layer           = 0,                    // assets in different layers show at the same time
revision        = 0,                    // bump to make an otherwise unchanged asset count as new
```

Two assets are the same when they are equal in every field, `revision` included, except a `Content`'s
composable and a video's `timeline` and `startPositionMs`, which say where it plays from rather than what
it is. That decides two things: `play(list)` keeps an asset that is the same as the one on screen in
its layer, and `play` cuts to a staged asset only if it is the same as the one played. A staged asset with
the same `id` but anything else changed, a new `uri` say, is loaded again rather than cut to.

The rest belong to one type:

```kotlin
GaplessAsset.Video(
    id = "promo", uri = "https://example.com/promo.m3u8",
    mimeType   = "application/x-mpegURL", // optional; only for a stream whose URL doesn't show its type
    width      = 1920,                    // optional; sizes the slot before the first frame decodes
    height     = 1080,
    volume     = 0f,                      // 0.0 (silent, the default) to 1.0 (full)
    durationMs = 10_000,                  // optional; clip the video so the next one can preload early
    startPositionMs = 42_000,             // optional; start there each time it's loaded, to resume after a restart
)

GaplessAsset.Image(
    id = "poster", uri = "https://example.com/poster.gif",
    animationLoops = 3,                   // optional; play 3 times, hold the last frame, emit Completed
)

GaplessAsset.Web(
    id = "board", uri = "https://example.com/board",
    viewportWidth     = 1920,             // optional; the CSS pixel size the page is laid out at
    viewportHeight    = 1080,
    refreshIntervalMs = 60_000,           // optional; reload every minute
    javaScript        = "...",            // optional; runs before the page's own scripts
    javaScriptOrigins = null,             // optional; where javaScript may run
    waitForPageReady  = false,            // show the page when it calls gapless.ready()
    muted             = false,            // keep the page silent while it is on screen
)
```

A video's `mimeType` is optional. ExoPlayer recognises `.m3u8`, `.mpd` and `.ism` URLs and `rtsp://` by
themselves, and works out a file's format from its content, so it's only needed for a stream at a URL that
doesn't say what it is. When set, it must be a `video/*` type or an HLS, DASH, SmoothStreaming or RTSP stream
type.

If your content source gives you MIME types, `GaplessAsset.kindOf(mimeType)` says which type plays it:
`Kind.Video` for `video/*` and stream types, `Kind.Image` for `image/*`, `Kind.Web` for `text/html` and
`application/xhtml+xml`, or null for anything else. It ignores case and parameters such as `; charset=utf-8`.
It never returns `Kind.Input` or `Kind.Content`, which exist for `layerKinds`.

```kotlin
val asset = when (GaplessAsset.kindOf(item.mimeType)) {
    GaplessAsset.Kind.Video -> GaplessAsset.Video(item.id, item.url, mimeType = item.mimeType)
    GaplessAsset.Kind.Image -> GaplessAsset.Image(item.id, item.url)
    GaplessAsset.Kind.Web -> GaplessAsset.Web(item.id, item.url, refreshIntervalMs = 60_000)
    GaplessAsset.Kind.Input, GaplessAsset.Kind.Content, null -> return // not something the player shows
}
```

A blank `id` or `uri`, malformed `requestHeaders`, a video `mimeType` that isn't a video type, an
out-of-range `volume`, a non-positive `durationMs`, `refreshIntervalMs` or `animationLoops`, or an empty
`javaScriptOrigins` makes `start`, `prepareNext` and `play` throw `IllegalArgumentException`.

Sound is set per video with `volume`, and a video is muted unless you give it one. There's no separate
mute flag: `volume = 0f` is mute. A muted video doesn't open an audio decoder or an audio output at all, so
it also cuts faster, by about 0.2 to 0.7 s on the devices measured in
[docs/surfaceview-cuts.md](../surfaceview-cuts.md). `volume` is read when the clip is loaded and can't be
changed while it plays. A web page has no volume level, because Android gives a WebView none, only sound or
no sound: it plays its own sound while it is on screen unless the asset sets `muted = true`.

**`durationMs` (video only).** Without it, a clip plays its full natural length and ExoPlayer only begins
buffering the next clip in the final `maxBufferMs` window, so a long clip can transition with a rebuffer.
Setting `durationMs` clips the video to that length, which lets ExoPlayer start loading the next clip far
earlier. For the largest benefit, pair it with a [`GaplessVideoConfig.maxBufferMs`](player.md) at least as
large as the clip:

```kotlin
GaplessPlayer(
    controller  = manager,
    videoConfig = GaplessVideoConfig(maxBufferMs = 12_000), // >= the clip length
)
```

The host still drives the transition with `play()`. If a clip reaches its `durationMs` end before then, it holds
on the last frame and never auto-advances. Leave `durationMs` null for live streams (HLS/DASH/RTSP).

An RTSP stream's video comes over UDP unless the asset says otherwise. That suits a camera on the same network.
Where UDP doesn't get through, as with a stream on the internet or behind a firewall, the player waits about
eight seconds before it connects again over TCP, so the stream starts that much later. Ask for TCP from the
start with `rtspTransport`:

```kotlin
GaplessAsset.Video(
    id = "lobby-camera",
    uri = "rtsp://camera.example/live",
    rtspTransport = GaplessRtspTransport.Tcp,
)
```

A live stream takes a few seconds to connect whatever the transport, so call `prepareNext()` for it well before
its cut.

Media3 can't read Opus audio from most IP cameras: it expects two header packets that cameras don't send,
and fails the whole stream, picture included, on the first audio packet. A stream with sound on that fails
this way, or on any other audio format Media3 can't read, is played again without its audio, so the picture
shows with no sound, and a `Recovered` event says so. A muted stream never selects its audio track, so it
plays from the start.

**`fit` and `backgroundColor`.** Content rarely has the screen's exact shape. `fit`
says what to do about it:

| `fit` | Result |
| :---- | :----- |
| `Contain` (default) | All of it shows, as large as fits, with bars of `backgroundColor` on two sides. |
| `Cover` | It fills the screen, keeping its shape. Whatever sticks out at the edges is cut off. |
| `Stretch` | It fills the screen and is distorted to its shape. |
| `Original` | It shows at its own size in pixels, centred and not scaled: cropped when larger than the screen, with bars when smaller. |

`Original` counts the player's layout pixels, so on a TV whose UI runs at 1080p on a 4K panel a pixel is four
of the panel's. Images are decoded whole for it, so keep them no larger than needed.

`backgroundColor` is ARGB and defaults to opaque black. Both fields are per asset, so each item you play brings its own: a white still can sit on
white bars while the video after it keeps black ones. Web pages follow both fields when they have a `viewportWidth`
and `viewportHeight` (see [Laying a page out at its own size](web.md#laying-a-page-out-at-its-own-size)), and otherwise fill the player.
A page that sets no background of its own shows on white, as in a browser; `backgroundColor` only colours the bars around it.

A fully transparent `backgroundColor`, such as `android.graphics.Color.TRANSPARENT`, makes the asset see-through, so the
layers below show wherever it draws nothing. That is how to lay a lower third, a clock or a ticker over a video in a
lower layer: a page whose `html` and `body` set no background, or `background: transparent`, played with
`backgroundColor = Color.TRANSPARENT` in a higher layer. An image with transparency works the same way.

A video asset is always opaque, even one encoded with alpha and played with a transparent `backgroundColor`: Android's
decoders drop the alpha plane of VP9 and HEVC, and Media3 has no support for it
([androidx/media#1388](https://github.com/androidx/media/issues/1388)). For an animated overlay with transparency, play
a WebM with VP9 alpha in a `<video autoplay muted loop>` tag inside a see-through page. The WebView decodes the alpha
itself. That video uses a decoder the library doesn't count, and it can't sit above a SurfaceView video, which is
always beneath other layers.

**Animated images and SVG.** GIF, animated WebP and SVG load like any other image. Animated WebP needs
Android 9 or newer; older versions show its first frame. An animation always starts from its first frame when
it comes on screen, even if its preload decoded it long before. By default it loops until the next `play()`.
With `animationLoops` it plays that many times, stops on its last frame and emits `Completed`, as a video does
at its end, so the host can move on right away. SVG is drawn at the size the image is shown at, so it stays
sharp at any size.

**`requestHeaders`.** For media behind authentication, set the headers its server expects, such as
`Authorization` or a cookie. A video sends them with every request it makes: the file, or a stream's manifest,
segments and keys, which an app couldn't add itself. An image sends them with its download. A web page sends
them only with the request for the page itself, and again on each refresh; the scripts, images and frames it
loads use the page's cookies instead. RTSP streams and local files ignore them. Header names can't be blank or
contain spaces or colons, and values can't contain line breaks. A token in the URL's query string needs nothing
extra: put it in `uri`.

For offline playback, download the files yourself and pass their local paths as `uri`; that also lets the app
decide what to keep and when to delete it.

**MIME type to renderer mapping:**

| MIME type | Renderer |
| :-------- | :------- |
| `video/*`, HLS, DASH, RTSP | ExoPlayer |
| `image/*`, including GIF, animated WebP and SVG | Coil |
| anything else | WebView |

## App content

`GaplessAsset.Content` shows a composable from the app as an asset: a clock, a queue panel, a menu board, the
song now playing. It is placed, layered and cut to like any other asset, and it costs far less than a web page
on a low-end stick: no WebView, no renderer process, no page load.

```kotlin
// One object for as long as the playlist uses it; see below.
val clock = GaplessAsset.Content("clock", content = { Clock() }, placement = GaplessPlacement(x = 0.7f, width = 0.3f), layer = 1)

controller.play(listOf(
    GaplessAsset.Video("promo", "https://example.com/promo.mp4", placement = GaplessPlacement(width = 0.7f)),
    clock,
))
```

- The app keeps what it shows current itself, from its own state or data source. The library only places it,
  cuts to it and reports it.
- It is staged like an image: composed out of sight in the layer's second slot when prepared, so the cut to
  it is seamless. `Started` comes once it has been drawn.
- It fills its `placement` on its `backgroundColor`, clipped to that area. `fit` has no effect; size the
  composable to its space yourself.
- Two `Content` assets with the same `id`, `revision`, `backgroundColor`, `placement` and `layer` count as the
  same whatever their composable, so building one afresh at every `play(list)` call is fine: the one on
  screen stays, with the composable it was first given. Bump `revision` to replace it with a new composable.
- The composable runs in the player's composition, so it sees the app's `CompositionLocal`s, such as its theme.
- It draws above SurfaceView video, like images and pages, and it rotates with the player.

## TV inputs

On a TV, `GaplessAsset.Input` shows one of its inputs live, such as an HDMI port with a set-top box on it, in
a layer like any other asset. Signage around live TV is the usual use: the input in one part of the screen,
pages and images in the rest.

```kotlin
val manager = context.getSystemService(TvInputManager::class.java)
val hdmi = manager?.tvInputList?.firstOrNull { it.type == TvInputInfo.TYPE_HDMI && it.parentId == null } ?: return

controller.play(listOf(
    GaplessAsset.Input("live-tv", inputId = hdmi.id, volume = 1f, placement = GaplessPlacement(width = 0.75f)),
    GaplessAsset.Web("side", "https://example.com/side", placement = GaplessPlacement(x = 0.75f, width = 0.25f), layer = 1),
))
```

- Only devices whose maker ships a TV input service have inputs. Most TVs do; sticks and boxes don't. An
  input the device doesn't list is reported as an error at its cut. Only passthrough inputs (HDMI,
  composite) can be shown, not tuner channels. An HDMI device that HDMI-CEC knows also appears as its own
  input under its port, named after the device; either id shows that port.
- An input can't be staged: tuning one takes the TV's video path. At its cut the layer keeps showing what it
  showed until the input's picture arrives, then `Started` follows. On the TCL TV tested this took 0.55 to
  0.86 s. An input with no picture after 10 seconds, or one that loses its picture later, is reported with
  `PlaybackError`.
- Playing the same input again, as `play(list)` does for a layer whose asset didn't change, keeps it tuned
  and reports `Started` at once.
- The input is a SurfaceView, so like SurfaceView video it is drawn beneath every other layer, wherever it
  is placed, and it can't be shown in a rotated player. Only one input can be shown at a time.
- `volume` defaults to 0, as for video. The TV routes the input's sound itself.
- Another device on the same TV can take the screen back with HDMI-CEC: a stick that announces itself as
  the active source when the TV switches to its port makes the TV open its own input app over yours.
  Turn HDMI-CEC off on the source device, or on the TV, for the input to stay inside the app.
