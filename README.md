# Gapless

A Jetpack Compose library for seamless, gapless media playback on Android. Designed for digital signage, kiosks, and any display that must never show a black frame between assets.

Plays video, images, and web content in a continuous loop. Transitions are preloaded before the current asset ends, so the switch is instantaneous.

Gapless was created by [514sid](https://github.com/514sid), who wrote and maintained it as `io.github.514sid:gapless` before it moved to Screenly Labs. See [Credits](#credits).

Building a signage player on it? [docs/signage](docs/signage/README.md) is a guide to doing that well: what the library leaves to your app, how to configure it per device, preparing content, and the traps found on real devices.

Working on the library itself? [docs/development](docs/development/README.md) covers its principles, how it is built, and how to test a change.

## Tested on

Amazon Fire TV Stick 4K, Xiaomi TV Stick 4K, a TCL Android TV, and boxes on Rockchip RK3528 and Allwinner H616 chips. [Tested devices](docs/devices/README.md) has what works on each, a config to start from and the known issues.

---

## Features

- **Zero black frames** — next asset is buffered before the current one finishes
- **Mixed media** — video (MP4, HLS, DASH, RTSP via ExoPlayer), images (Coil), web pages (WebView), a TV's HDMI inputs (TvView) and the app's own Compose UI in the same playlist, plus background audio on a channel of its own
- **Rotation** — built-in 0/90/180/270 degree content rotation without affecting the composable's layout bounds

---

## Installation

```kotlin
dependencies {
    implementation("io.screenly.labs:gapless:2026.12.0")
}
```

> Up to 0.2.0 the library was published as `io.github.514sid:gapless`. From 2026.11.0 it is `io.screenly.labs:gapless`, with [calendar versions](VERSIONING.md) like the other Screenly Labs projects. From 2026.12.0 the Kotlin package moved from `io.github._514sid.gapless` to `io.screenly.labs.gapless` (2026.11.0 still used the old package). When upgrading, change your imports along with the dependency.

Also available via **GitHub Packages** and **JitPack** (see [setup notes](#alternative-repositories) below).

---

## Quick Start

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        data class Asset(val spec: GaplessAsset, val durationMs: Long)

        val assets = listOf(
            Asset(GaplessAsset.Video(id = "promo-video", uri = "https://example.com/promo.mp4"), 15_000L),
            Asset(GaplessAsset.Image(id = "poster",      uri = "https://example.com/poster.jpg"), 8_000L),
        )

        var index = 0
        var timerJob: Job? = null
        val manager = GaplessController(scope = lifecycleScope)
        manager.start(assets[index++].spec)

        lifecycleScope.launch {
            manager.events.collect { event ->
                if (event is GaplessEvent.Started) {
                    timerJob?.cancel()
                    val current = assets.first { it.spec.id == event.asset.id }
                    val next = assets[index++ % assets.size]
                    manager.prepareNext(next.spec)
                    // Started can arrive a little after the clip began; time from its timestamp.
                    val elapsed = System.currentTimeMillis() - event.timestamp
                    timerJob = launch {
                        delay(current.durationMs - elapsed)
                        manager.play(next.spec)
                    }
                }
            }
        }

        setContent {
            GaplessPlayer(modifier = Modifier.fillMaxSize(), controller = manager)
        }
    }
}
```

---

## API

### `GaplessController`

Owns the playback state. Create it once; the host decides what plays next and when.

```kotlin
val manager = GaplessController(
    scope     = lifecycleScope, // cancelled automatically with the scope
    preloadMs = 3_000,          // how early to buffer the next asset
)
```

Call `start` with the first asset. On each `Started` event, call `prepareNext` to begin buffering the next asset and `play` when it is time to transition. The host controls all timing.

`Started` fires once the asset is really on screen, and for a video once its frames are moving, which with audio on can be a few hundred milliseconds after the cut. Its `timestamp` is when the clip's position was zero, so time each slot from `event.timestamp` rather than from when the event arrives. `Ended` for the previous asset fires just before it.

```kotlin
val durations = mapOf("promo-video" to 15_000L, "poster" to 8_000L)
manager.start(firstAsset)

lifecycleScope.launch {
    manager.events.collect { event ->
        if (event is GaplessEvent.Started) {
            val next = nextAsset()
            manager.prepareNext(next)
            val elapsed = System.currentTimeMillis() - event.timestamp
            launch {
                delay((durations[event.asset.id] ?: return@launch) - elapsed)
                manager.play(next)
            }
        }
    }
}
```

| Method / Property | Description |
| :---------------- | :---------- |
| `start(asset)` | Begin playback with the given asset. |
| `prepareNext(asset)` | Start buffering the next asset. Call this early — as soon as `Started` fires — so it is ready when `play` is called. |
| `play(asset)` | Transition to the asset. If already preloading, transitions immediately. If not, prepares it first and plays as soon as the renderer is ready. |
| `play(asset, startAtMs)` | Experimental. Like `play`, held until `startAtMs`, and keeps a video on a timeline while it plays; see [Synced playback](#synced-playback-experimental). |
| `stop()` | Halt playback in every layer: the player goes black and silent, and the current and staged assets are forgotten. `start` resumes. |
| `stop(layer)` | Halt playback in one layer and leave the others playing. |
| `close()` | Stop and shut the controller down for good. |
| `events: SharedFlow<GaplessEvent>` | Stream of playback events (collect in a coroutine). |
| `currentState: StateFlow<GaplessPlaybackState?>` | Currently-playing asset, playback ID, and start timestamp. |
| `currentState(layer)` | The same for one layer; `currentState` is layer 0. |
| `videoPosition(layer = 0)` | How far into the video on screen playback is, or null when no video plays there. Main thread. |

---

### `GaplessPlayer`

The Compose entry point. Pair it with a `GaplessController`.

```kotlin
GaplessPlayer(
    modifier     = Modifier.fillMaxSize(),
    controller   = manager,
    rotation     = GaplessRotation.Deg90,
    videoConfig  = GaplessVideoConfig(         // optional; shown with non-default values
        enableDecoderFallback               = true,
        stallTimeoutMs                      = 30_000,
        minBufferMs                         = 2_000,
        maxBufferMs                         = 8_000,
        bufferForPlaybackMs                 = 1_000,
        bufferForPlaybackAfterRebufferMs    = 2_000,
        targetBufferBytes                   = 64 * 1024 * 1024,
        hardCuts                            = true,
        maxVideoDecoders                    = 2,   // shared by the layers; null (default) is no limit
        rejectOverDecoderLimit              = true, // don't play a video past that limit; off by default
        surfaceView                         = true, // off by default; see "Video beside a web page"
        reuseDecoder                        = true, // off by default; see "Reusing one decoder"
    ),
    webConfig    = GaplessWebConfig(           // optional; shown with non-default values
        enableChromeDebugging  = true,         // enable for development builds
        allowThirdPartyCookies = true,
        mixedContentMode       = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW,
        userAgent              = DESKTOP_UA,   // null (default) keeps the WebView's own
        configureWebView       = { view -> view.settings.allowFileAccess = true },
    ),
    layerKinds   = mapOf(1 to setOf(GaplessAsset.Kind.Image)),   // optional; what each layer may play
)
```

`placement`, `layer`, `maxVideoDecoders` and `layerKinds` are explained in
[Several things on screen at once](#several-things-on-screen-at-once).

When the asset list is empty, the player renders nothing (transparent/black).

Pages get the WebView's own user agent unless `userAgent` says otherwise. It tells sites they are on an
Android device, and some then serve their mobile layout, which on a TV is a narrow column. To get the
layout a desktop browser gets, give a desktop browser's string, and keep its version current:

```kotlin
const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
```

**`configureWebView`** is for WebView settings the config doesn't cover: file access, cookies, a
`WebChromeClient` for console messages or permission prompts, or a JavaScript interface of your own. It runs
for each WebView once the library has set it up and before it loads anything, and again for the fresh WebView
that replaces one whose renderer crashed. If the function throws, the error is logged and the WebView is used
as the library set it up.

A `WebViewClient` of your own works too, for example to serve pages offline from `shouldInterceptRequest` or to
answer basic auth in `onReceivedHttpAuthRequest`. The library keeps its own client on the WebView and passes
every callback on to yours, including the paint, error and navigation callbacks it also watches.
`onRenderProcessGone` is the one it keeps: the library replaces the crashed WebView itself. A page whose
certificate is bad is cancelled and reported as a `PreloadError` or `PlaybackError`, unless your client
overrides `onReceivedSslError`, in which case the answer is yours. It also needs
JavaScript and the `gapless` JavaScript interface, so it turns those back on if the function removes them and
logs a warning.

A `WebChromeClient` of your own is kept behind the library's in the same way. The library's client answers a
page's `alert()`, `confirm()`, `prompt()` and "leave this page?" dialogs without showing them, because a dialog
nobody dismisses covers the player and stops every page: `alert()` returns, `confirm()` returns false and
`prompt()` returns null. To answer one differently, return true from `onJsAlert`, `onJsConfirm`, `onJsPrompt`
or `onJsBeforeUnload` in your client.

Pages don't get key events. The WebViews can't take focus, so a remote control, a keyboard or a CEC key press
can't move through a page's links or follow one. Touch still works on the page on screen. If your pages need
keys, set `view.isFocusable = true` in `configureWebView`; focus then goes to whichever WebView asks for it
first, which can be the hidden one that is preloading the next page.

The players are rebuilt whenever the web config changes, and a function is only equal to itself, so create
the config once rather than on every recomposition. A rebuild blanks each layer for a moment and reloads its
page; a video on screen goes on from where it was. Of the video config, `stallTimeoutMs`, `hardCuts`,
`reuseDecoder` and `playBeyondDecoderCapabilities` apply to the running players without a rebuild.

```kotlin
val webConfig = remember {
    GaplessWebConfig(configureWebView = { view -> view.addJavascriptInterface(MyBridge(), "app") })
}
```

---

### `GaplessAsset`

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
[docs/surfaceview-cuts.md](docs/surfaceview-cuts.md). `volume` is read when the clip is loaded and can't be
changed while it plays. A web page has no volume level, because Android gives a WebView none, only sound or
no sound: it plays its own sound while it is on screen unless the asset sets `muted = true`.

**`durationMs` (video only).** Without it, a clip plays its full natural length and ExoPlayer only begins
buffering the next clip in the final `maxBufferMs` window, so a long clip can transition with a rebuffer.
Setting `durationMs` clips the video to that length, which lets ExoPlayer start loading the next clip far
earlier. For the largest benefit, pair it with a [`GaplessVideoConfig.maxBufferMs`](#gaplessplayer) at least as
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
and `viewportHeight` (see [Laying a page out at its own size](#laying-a-page-out-at-its-own-size)), and otherwise fill the player.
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

---

### `GaplessEvent`

Collect from `manager.events`:

```kotlin
lifecycleScope.launch {
    manager.events.collect { event ->
        when (event) {
            is GaplessEvent.Started       -> log("Playing: ${event.asset.id} [${event.playbackId}]")
            is GaplessEvent.Ended         -> log("Replaced: ${event.asset.id}")
            is GaplessEvent.Completed     -> log("Played to its end: ${event.asset.id}")
            is GaplessEvent.Preloading    -> log("Buffering next: ${event.asset.id}")
            is GaplessEvent.PlaybackError -> log("Error on ${event.asset.id}: ${event.message}")
            is GaplessEvent.PreloadError  -> log("Could not load ${event.asset.id}: ${event.message}")
            is GaplessEvent.PreloadMissed -> log("Preload not ready for ${event.asset.id}: took ${event.elapsedMs}ms")
            is GaplessEvent.DecoderLimitReached ->
                log("No decoder within the limit of ${event.maxVideoDecoders} for ${event.asset.id}")
            is GaplessEvent.Recovered     -> log("Retried ${event.asset.id} after ${event.cause}: ${event.message}")
            is GaplessEvent.Ready         -> log("Staged and ready: ${event.asset.id} after ${event.elapsedMs}ms")
        }
    }
}
```

#### Cut ids

`start`, `play(asset)` and `play(list)` return a cut id, a `UUID`. The events that cut causes carry it in
`cutId`: the `Started` of what it cut to, the `Ended` of what it replaced, and a `PreloadMissed`,
`PreloadError` or `PlaybackError` of the asset it was cutting to. Every layer cut by one `play(list)` has
the same id, so an app can tell one layout change from several layer changes, and match each event to the
call that caused it.

```kotlin
val cut = controller.play(listOf(video, ticker))
controller.events.filter { it is GaplessEvent.Started && it.cutId == cut }.take(2).collect { /* the new layout is up */ }
```

`cutId` is null for events no call of the app's caused, such as the player picking up where it was after
its activity was recreated, and on a `PreloadError` of an asset that was only staged.

#### Deciding when to cut with `Ready`

An asset staged with `prepareNext` reports `Ready` once it can be shown, that is, once a `play` of it would
cut at once. With that, the app chooses what to do at a slot's end:

- Cut as soon as the next asset is ready, for content that should change as early as it can.
- Cut at the scheduled time whatever happens, and accept a hard cut or a late start.
- Cut at the scheduled time if the next asset is ready, otherwise wait for `Ready` up to a limit, then cut.

`Ready` comes once per staging, and not for an asset cut to or replaced before it was ready, or one that
fails to load (`PreloadError` instead). With `prepareNext(list)` each asset reports its own, and one already
on screen that the list's `play` keeps is ready at once. A TV input can't be staged, so it is ready at once
too. With hard cuts, a staged video is ready at once as well: its decoder opens only at the cut, so the cut
doesn't wait for it, but it still holds the last frame while that decoder opens.

Every `play(asset)` ends in `Started` for that asset, in `PreloadError` for it, or in `PlaybackError` if it
fails after the cut but before it shows, unless a later call supersedes it. A host whose schedule runs off `Started` must also move on after `PlaybackError` and after a
`PreloadError` for the asset it just asked to play, or the schedule stops there. The sample app's
`PlayerActivity` shows the pattern.

`Ended` means the asset was replaced on screen. `Completed` means a video played to its end, a clip
reaching its last frame or a stream that finished, while it is still on screen: its last frame
stays up until the next `play()`, so a host can cut to the next asset at once instead of waiting for
its own timer. That matters for streams of unknown length and clips shorter than their slot. A live
stream that simply stops arriving doesn't complete; it stalls, is retried and ends in
`PlaybackError`. Images and web pages have no end, so they never complete.

`DecoderLimitReached` means more layers want to show video than `maxVideoDecoders` allows. With `rejected`
false the clip was played anyway, one decoder over the limit. With `rejected` true, which needs
`rejectOverDecoderLimit`, it was not played and a `PlaybackError` for it follows. See
[Sharing video decoders](#sharing-video-decoders).

`Recovered` means a video hit a fault and the player retried it on its own: a stall, a decoder that
failed or was taken from it, a live stream that fell behind, or a network or server error. The clip
goes on, so nothing needs doing, and a `PlaybackError` follows only if the retries run out. `cause`
says which fault, `attempt` how many retries the clip has had, and `otherDecoderOpen` whether the layer
had a second decoder open for another clip at the time, usually the next one staged.

That last one is for devices that can't run two decoders at once. On some of them the staged clip's
decoder stalls the clip on screen, or takes its decoder, with no error. The library only switches to
hard cuts by itself when the second decoder won't open or draws nothing, since the next clip can't be
staged then; that comes as a `Recovered` with `attempt` 0 for the staged clip. It doesn't guess from
the other faults. If they keep coming on a device with `otherDecoderOpen` set, turn on `hardCuts` for it. It applies to the running player, and
the app can keep the choice for that device:

```kotlin
var faultsWithTwoDecoders = 0
manager.events.collect { event ->
    if (event is GaplessEvent.Recovered && event.otherDecoderOpen && ++faultsWithTwoDecoders >= 3) {
        videoConfig = videoConfig.copy(hardCuts = true)
        prefs.edit { putBoolean("hardCuts", true) }
    }
}
```

The same events show what goes wrong on screens in the field while everything still plays, so they
are worth sending to monitoring.

### Failure handling

The library is built so that a bad asset or a flaky device costs one asset, not the app.

Video failures are retried inside the player before you hear about them:

- Network errors, HTTP timeouts, rate limits and 5xx responses, decoders that fail to open or are
  reclaimed, and audio output errors are retried up to three times with a growing delay. The last retry
  rebuilds that slot's ExoPlayer. Other HTTP errors, such as 404, are reported at once.
- A decoding error mid-stream, which usually means a damaged file, gets one retry on a new player before
  it is reported.
- A live stream that falls behind its window jumps back to the live edge.
- A clip that stops advancing for `stallTimeoutMs` (15 seconds by default) is restarted.
- Each video player buffers at most `targetBufferBytes` (32 MB by default), whatever the buffer durations
  allow. There are two players, so video buffers take at most about twice that.
- `enableDecoderFallback` is off by default, so a hardware decoder that won't open is not replaced by a
  software one. It usually won't open because the device's decoders are all in use, and decoding on the CPU
  instead stutters on TV-class hardware. A second decoder that won't open means hard cuts (below), and a clip
  that gets no decoder at all is retried and then reported. Turn it on to let a software decoder take over
  instead. Formats that only a software decoder supports play in software either way.
- Muted clips (`volume = 0`) don't select an audio track at all, so they need no audio decoder and an audio
  output failure can't stop them.
- Some devices can't run two hardware decoders at once, which seamless cuts need. When the second decoder fails to
  open or draws nothing, the player switches to hard cuts, and says so with a `Recovered`: the old clip
  holds its last frame while the new one starts, instead of failing. If the new clip's decoder still won't
  open once the old one is released, the clip was the problem: it is reported and seamless cuts resume.
  The clip on screen losing its decoder to the staged one is reported too, but doesn't switch anything:
  whether that device should get `hardCuts` is the app's call.
- A file with sound and no video track, such as an MP3 given as a video, plays over the asset's
  `backgroundColor`, holds no video decoder and is reported started once it plays. Whether to give the
  library such files is the app's choice.
- On some devices two decoders open but running them together goes wrong in other ways, such as glitches, a
  crashed media service or a hung decoder. For those, `hardCuts = true` makes every video-to-video cut a hard
  cut from the start: while another clip plays, the next clip's file or stream is opened but its decoder is
  not, and the decoder opens at the cut.
- Each ExoPlayer does its playback work on a thread the library owns. If something inside Media3 throws
  there past the player's own error handling, which on ExoPlayer's own thread would end the process, the
  library catches it, replaces that player and reports the clip as failed. A stream from a misbehaving
  RTSP server is one way to get there.
- When several layers play video, set `maxVideoDecoders` so they don't take each other's decoders; see
  [Several things on screen at once](#several-things-on-screen-at-once).

What still reaches you:

- `PlaybackError` when retries run out or the video can't play on this device at all, including video in a
  format no decoder on the device handles (which ExoPlayer would otherwise play with no picture and no
  error), and when the clip on screen is the one whose player was replaced after an exception. A failed video stays frozen on its last frame. An image that decoded during preload but fails to
  decode on screen (out of memory, for example) also ends in `PlaybackError`, instead of a silent black screen.
- `PreloadError` for an asset that failed to load, including a staged clip whose player was replaced after
  an exception. For web assets this includes a device with no usable
  WebView, and a WebView whose renderer process crashed; the library replaces the crashed WebView instead
  of letting Android kill the app. A page that doesn't paint within 5 seconds gets a quick script check:
  if the renderer doesn't run it either, it has hung, so the library kills it, starts both web slots on a
  fresh one and reports `PlaybackError` for the page instead of showing it. A hung renderer otherwise
  stops painting every page while its memory keeps growing.

The library doesn't react to memory pressure itself: what to give up when memory runs low is the app's
call. A staged clip holds a second decoder, tens of megabytes and more for 4K, and a staged page holds a
renderer, so on a 1 to 2 GB box staging can be what gets the app killed. Two levers cost the least:
`hardCuts`, which stages clips without their decoders and applies to a running player, and not calling
`prepareNext()`, which costs the next asset its quick start. For example, in the activity:

```kotlin
override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
        videoConfig = videoConfig.copy(hardCuts = true)
    }
}
```

`ActivityManager.getMemoryInfo()` says how close the device is before Android starts killing apps. Judge
"close" per device: a 1 GB TV can run with a few hundred megabytes free and still play two decoders.

#### Resuming a long clip after a restart

A clip that fails while the app runs is retried where it was, and a `GaplessPlayer` that is torn down
and built again carries on where its clip was. A process that dies, or a device that reboots, loses
that: the library keeps nothing on disk. To carry on mid-clip, save the position every few seconds and
start from it next time:

```kotlin
// While playing, on the main thread:
lifecycleScope.launch {
    while (true) {
        delay(2_000)
        manager.videoPosition()?.let { prefs.save(it.asset.id, it.positionMs) }
    }
}

// After the restart:
manager.start(clip.copy(startPositionMs = prefs.positionFor(clip.id)))
```

A clip that should instead be wherever the time of day puts it, skipping the time the screen was down,
needs no saving: give it a `timeline` (see [a video's own timeline](#a-videos-own-timeline)).
`startPositionMs` applies each time the clip is loaded, so a playlist that loops back to the clip
should play it without one. A clip with a start position is staged on its own decoder rather than
queued with `reuseDecoder`.

Native crashes inside a vendor codec, and ANRs, can't be caught in-process. Run the player in its own
process with a watchdog, as the sample app does, if that matters for your deployment.

### Video resolution

The library is built and tested for video up to 4K. It doesn't cap resolution itself: a clip plays if
a decoder on the device declares it can play it, and is refused with `PlaybackError` (or `PreloadError`
while staged) if none does. What a decoder declares covers the clip's size, frame rate, profile and
level, so a device can play 4K HEVC and refuse 4K H.264 at a level its H.264 decoder doesn't take.

4K in other shapes follows the same rule. Cinema 4K (4096x2160) and ultrawide clips such as 3840x1600
play where the decoder declares their size: on a Xiaomi TV Stick 4K, 3840x1600 plays and 4096x2160 is
refused, since its HEVC decoder declares 3840 wide at most. A portrait clip (2160x3840) is tried wherever its landscape
size is declared, since most decoders handle a size either way round without saying so.

Anything above 1080p counts as large for the decoder limit below, whatever its shape, and 8K counts the
same as 4K. Above 4K, a clip plays only on a device that declares it (some RK3588 boxes and 8K TVs do),
and two decoders that size at once are beyond most of them, so expect hard cuts.

`playBeyondDecoderCapabilities = true` tries a clip past what its decoder declares instead of refusing
it. The decoder may manage, fail to open, or open and never put out a frame. On a Xiaomi TV Stick 4K an
8K clip did the last: it was reported started after the 10 second ready timeout with nothing on screen,
and the clip staged behind it couldn't start either until the 8K decoder was released. Use it only on a
device you have tested with the files you play.

### Several things on screen at once

One `GaplessPlayer` and one `GaplessController` cover the whole screen. Each asset says where it goes:

```kotlin
val main = GaplessPlacement(x = 0f, y = 0f, width = 1f, height = 0.8f)
val strip = GaplessPlacement(x = 0f, y = 0.8f, width = 1f, height = 0.2f)

controller.start(GaplessAsset.Video(id = "promo", uri = promoUri, placement = main))
controller.start(GaplessAsset.Web(id = "ticker", uri = tickerUrl, placement = strip, layer = 1))
```

`placement` is the part of the player the asset fills, in fractions of its width and height. The default is
the whole player. `fit` and `backgroundColor` apply inside the placement, and nothing is drawn outside it.
Each asset has its own, so the layout isn't fixed: the next asset can sit somewhere else or be full screen,
and the cut to it is still one frame.

`layer` is what lets two assets show together. A layer shows one asset at a time and has its own next asset,
so `prepareNext` and `play` act on the layer of the asset they are given and leave the other layers playing.
Higher layers are drawn over lower ones. Run one schedule per layer, all on the same controller:

- `events` reports every layer; `event.asset.layer` says which.
- `currentState(layer)` is what a layer is playing, and `stop(layer)` clears one layer. `stop()` clears all.
- With a `rotation`, placements turn with the content, so they are always as the viewer sees them.

A layer costs nothing until it is used, and a layer that never plays video never creates video players.

[docs/regions.md](docs/regions.md) is a guide to building a screen out of layers this way: a schedule
for each layer, switching layouts, and what to set when more than one layer plays video.

#### Changing the whole layout

Give `prepareNext` and `play` a list, one asset per layer, to change every layer in one cut:

```kotlin
val next = listOf(
    GaplessAsset.Video(id = "trailer", uri = trailerUri),                                 // full screen
    GaplessAsset.Web(id = "ticker", uri = tickerUrl, placement = strip, layer = 1),
)
controller.prepareNext(next)
// ...when it's time
controller.play(next)
```

`play(list)` describes the whole screen:

- Every new asset is loaded behind what is showing, and the layers cut together once all of them can be
  shown. After `readyTimeoutMs` they cut with what is ready, and a late one is reported with `PreloadMissed`.
- A layer with no asset in the list is cleared at the cut.
- An asset that is the same as the one on screen in its layer keeps playing (see
  [`GaplessAsset`](#gaplessasset) for what counts as the same).
- An asset with anything changed, its `placement` included, is a new item: it is loaded at its new place
  and cut to, so a video starts from the beginning and a page is loaded again. To restart an asset that
  hasn't changed, a page to load afresh say, bump its `revision`.
- An asset that fails to load is reported with `PreloadError` and its layer is left empty.

`play(asset)` changes one layer and `play(list)` changes the layout; mix them freely.

#### Sharing video decoders

Each layer that plays video uses up to two decoders: one for the clip on screen and one for the next clip,
which is what makes its cuts seamless. Two layers of video would use four, and most TV and signage chips
have fewer. Left alone, each layer finds that out by failing, and the clip playing in one layer can lose its
decoder to a clip another layer is staging.

`GaplessVideoConfig(maxVideoDecoders = 3)` gives the player a count to share between its layers:

- The clip on screen in each layer always gets a decoder. If the others are all in use, it takes one from
  a clip that is only staged, in whichever layer.
- A next clip gets a decoder only while one is spare. Otherwise its cut is a hard cut: the outgoing clip
  holds its last frame while the new clip's decoder opens. `prepareNext()` still opens that clip's file or
  stream ahead of time, so the decoder is all that is left to open. That is decided clip by clip, so a layer goes
  back to seamless cuts when a decoder is spare again, for example while the other layer shows an image or
  a web page.

With two layers of video, 2 means hard cuts in both whenever both show video, 3 lets one layer at a time cut
seamlessly, and 4 is the same as no limit. Pick what the device runs reliably at the resolution you play.
`MediaCodecInfo.CodecCapabilities.getMaxSupportedInstances()` is a starting point, though many devices
report more than they manage.

The limit counts decoders for next clips. It doesn't by itself stop more layers showing video than it
allows: with `maxVideoDecoders = 1` and two layers of video, both clips on screen get a decoder, one over
the limit, and the device decides what happens. Each clip that goes over is reported with
`GaplessEvent.DecoderLimitReached`.

`rejectOverDecoderLimit = true` makes the limit firm. A video that would need a decoder past it is not
played: the layer keeps showing what it had, and the clip gets `DecoderLimitReached` with `rejected` set,
followed by `PlaybackError`, so a schedule moves on as it does after any failed clip. The layer that
already has the decoder is unaffected and goes on cutting between its own clips. A clip that is only
staged still gives its decoder up to a layer's first clip, so nothing is refused while a decoder is merely
being held for a next clip. Use it when a device really can't run more decoders than the limit, where going
over means a failed or frozen video instead of a slow one.

The same limit helps a single layer on a device that opens two decoders but can't keep both running at the
size you play. A Fire TV Stick 4K reports five 4K decoders, yet with one 4K clip playing and the next 4K
clip staged, playback stalled for seconds at a time and the device ran short of memory. A 4K clip staged
behind a Full HD one, or the other way round, was fine. Two ways around it:

- `maxVideoDecoders = 1` makes every video cut a hard cut.
- Leave the limit alone and don't call `prepareNext()` for a 4K clip while another 4K clip plays. `play()`
  then loads it at the cut, and the other cuts in the playlist are unaffected.

#### Reusing one decoder

By default the next clip plays on a second decoder, staged on its first frame while the clip on screen
plays. On a slow TV that second decoder costs the clip on screen frames while it starts, and the cut
itself drops a frame or two on TextureViews. `GaplessVideoConfig(reuseDecoder = true)` instead queues a
video file behind the one on screen in the same player, so it plays on the same decoder.

When the next clip is prepared, gapless reads its formats without opening a decoder. It's queued only if it
matches the clip on screen: the same codec, profile, colour, size and frame rate, and, unless muted, the
same audio codec, sample rate and channels. Any other clip is staged on its own decoder as usual, because
playing it on the same one would make the decoder reopen at the cut, holding the last frame for 200 to
300 ms. So the setting is safe for any playlist, and it pays off in a playlist encoded alike, for example
H.264 High at 1920x1080 and 30 fps with AAC at 48 kHz for every clip. A keyframe every second or two also
keeps seeks and late starts in synced playback cheap.

Measured on TextureViews, two H.264 1080p30 clips in turn, frames lost per clip:

| Device | Default | `reuseDecoder` |
| --- | --- | --- |
| TCL TV (MediaTek, Android 14) | 4.3 | 1.8 |
| Xiaomi TV Stick 4K (Amlogic, Android 11) | 1.0 | 0 |

With `reuseDecoder` the picture held for one frame at each of those cuts, and the new clip began at its first
frame.

A `play()` that comes well before the clip on screen ends, from a button, a sensor or a message, cuts by a
seek on the same decoder. The decoder has to start on the new clip from its first keyframe, so the last
frame holds a little longer than with a second decoder, and the new clip waits on its first frame until it's
shown. A `play()` within the last half second waits for the end and plays on. Triggered cuts with two
H.264 1080p30 clips, on TextureViews:

| Device | Freeze, default | Freeze, `reuseDecoder` |
| --- | --- | --- |
| TCL TV (MediaTek, Android 14) | 54 to 105 ms | 41 to 82 ms |
| Xiaomi TV Stick 4K (Amlogic, Android 11) | 26 to 64 ms | 85 to 134 ms |

For a screen driven mostly by triggers, the default mode cuts sooner and as cleanly; `reuseDecoder` suits
scheduled playlists, where the next clip starts as the last one ends.

Streams (HLS, DASH, RTSP), clips with other request headers, a change between sound and muted, and a clip
prepared after the one on screen ended take the usual way. Images and pages between videos are unaffected.

#### Video beside a web page

Video is drawn through a `TextureView`, in the same window as everything else. Each video frame redraws
that window, pages included, and the device's GPU scales every frame. That has two costs on TV-class
hardware:

- A busy page beside a video can make the video stutter. On the test TV, about one video frame in four
  arrived late next to a page that animates every frame.
- Video larger than the GPU handles comfortably drops frames. On a Fire TV Stick 4K, a 4K clip through a
  `TextureView` showed between a quarter and two thirds of its frames, and almost none beside an animated
  page.

`GaplessVideoConfig(surfaceView = true)` draws video on a `SurfaceView`, which the system composites by
itself, on most TV chips straight from the decoder to a hardware video plane. On the test TV that brought
late frames beside the page down to about one in forty, and on the stick the same 4K clip played at its
full 30 frames a second. Each layer then has one `SurfaceView` that its two players take turns on: the
next clip is prepared with no surface and takes it over at the cut.

It is off by default because it trades some things away, and how much depends on the device:

- At a cut from one video to the next, the incoming decoder takes the surface, and some decoders have to
  start over after that. The test TV's does, and its cuts hold the outgoing clip's last frame about 0.25 s
  longer than with `TextureView`. The stick's doesn't, and its cuts take the same time in both modes.
- A layout change that gives the video a different size can show the new clip at the old size for about
  half a second, while the surface is resized.
- It applies only while `rotation` is `Deg0`; a rotated player keeps using `TextureView`.
- Video sits beneath everything else the player draws, so two layers of video must not overlap.
- On a Fire TV Stick 4K every clip leaks 1 to 2 MB of video memory that only a reboot returns ([androidx/media#3634](https://github.com/androidx/media/issues/3634)).
  Keep `TextureView` there.
- The picture isn't in screenshots taken from inside the app (`PixelCopy` of the window, or drawing the view
  to a bitmap): the video is black there. An app that captures its screen for proof of play or monitoring
  needs `TextureView`, or a system screenshot (`adb shell screencap`, `MediaProjection`).

The other way round, a `TextureView` is drawn by the app at the size of its window. Many 4K TV boxes run their
interface at 1080p and scale it up, so a 4K clip on a `TextureView` reaches the screen at 1080p. Only a
`SurfaceView` can show it at 4K there.

A player is given the surface only once its decoder exists. On some TV chips a decoder that is created on
the `SurfaceView` itself is wired to the chip's hardware video plane, and the chip blanks that plane when
the decoder lets go of the surface at the next cut. On the test TV that was a black blink at every second
video cut. A decoder that gets the surface after it is created draws like any other layer, and the cuts are
clean. [docs/surfaceview-cuts.md](docs/surfaceview-cuts.md) has the measurements behind this and the ideas
not yet tried for making these cuts faster.

Turn it on for 4K video on a device that can't scale it through the GPU, or for a layer that plays only
videos next to a busy page, and when the device's cuts look right with it.

#### Limiting what a layer plays

`layerKinds` on `GaplessPlayer` names the kinds of asset a layer accepts:

```kotlin
GaplessPlayer(
    controller = controller,
    layerKinds = mapOf(1 to setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web)),   // no video in the ticker
)
```

An asset of another kind is not loaded. It is reported as a `PreloadError` if it was given to `prepareNext`,
or a `PlaybackError` if it went to `play` or `start`, with a message such as "Video assets are not allowed in
this layer", so a schedule that skips failed items moves on by itself. A layer that doesn't allow video never
creates video players and never takes a decoder from the layers that do.

### Synced playback (experimental)

Several devices can show the same content in step, for a video wall or screens side by side. This
API is experimental: it works and is tested, but it may change in any release, so using it needs
an explicit opt-in with `@OptIn(ExperimentalGaplessApi::class)`. Everything else in the library
works the same without it.

The host supplies two things: a clock all devices agree on, and a schedule worked out from it.
Give the clock to the controller and play each asset at its slot's start time:

```kotlin
@OptIn(ExperimentalGaplessApi::class)
val manager = GaplessController(lifecycleScope, clock = GaplessClock { sharedClock.nowMs() })

// At each slot boundary on the shared clock:
manager.play(next, startAtMs = slotStart)
```

An asset of any kind whose start time is still ahead waits for it, so call `play` a few hundred
milliseconds early, and stage the asset with `prepareNext` before then so the cut is seamless. A
`start`, `play` or `stop` called meanwhile replaces it. An image, a page or another asset that
isn't a video is cut slightly before its start time, by as long as the layer's recent staged cuts
to such assets took to reach the screen, so it appears on time rather than a frame late. A video
is cut at its start time, and then kept on that timeline while it plays:

- A clip that started late plays up to 5% faster until it has caught up, over about two seconds.
- A clip that drifts from the shared clock is sped up or slowed down by a fraction of a percent.
- A clip off by half a second or more seeks, at most once every five seconds. A seek briefly
  freezes the picture.
- A speed-up never asks the decoder for more than 60 frames a second, so a 60 fps clip is only
  ever slowed down; a clip that stalls while sped up goes back to normal speed for the rest of it.

Images and web pages only need the cut on time. Clips played without a start time, and every
clip on a controller without a clock, play exactly as before.

#### Layout changes at a time

`play(assets, startAtMs)` changes the whole screen at a time on the shared clock, so screens that
switch layouts do it together rather than each as soon as its own assets have loaded:

```kotlin
manager.prepareNext(nextLayout)                       // a few seconds ahead
manager.play(nextLayout, startAtMs = slotStart)       // a few hundred ms ahead
```

Nothing is cut before the start time. At it, each layer is cut as a single timed `play` would be:
an image or page a little early so it appears on time, a video at the start time and kept on that
timeline. Layers left out of the list are cleared at the start time, and an asset already on
screen, unchanged, keeps playing. An asset that isn't ready by then is waited for, up to
`readyTimeoutMs` from the call. A `play`, `start` or `stop` of a layer's own in the meantime
replaces that layer's part of the change.

#### A video's own timeline

A start time given to `play` belongs to that cut. A video can instead carry its own, which keeps
it to the shared clock wherever it plays: through `play`, `start` or a layout's `play(list)`,
where no start time can be given:

```kotlin
val wall = GaplessAsset.Video(
    id = "wall-loop",
    uri = "file:///sdcard/wall.mp4",
    durationMs = 30_000,
    timeline = GaplessTimeline(startAtMs = scheduleStart, loop = true),
)
manager.play(listOf(wall, ticker))   // the wall stays on the shared clock; the ticker plays freely
```

At any moment such a clip should be at the time since `startAtMs`, and with `loop` that time
modulo its length, so every screen shows the same frame however long ago it started. A screen
that joins late, after a restart or a lost connection, prepares the clip at that position
instead of from its beginning. Give `durationMs` with `loop`, so the position can be worked out
before the clip's own length is known. A looping clip repeats in its own player and isn't queued
with `reuseDecoder`.

The timeline isn't part of what makes two assets the same: a layout that states a kept clip's
timeline again keeps the clip on screen and takes the new timeline. A start time given to `play`
doesn't replace a video's own timeline. `GaplessTimeline` is experimental like the rest of synced
playback, but carries no opt-in marker.

Screens in step should use the same video path and the same hardware. On two TCL TVs of one
model, video was 4 ms apart at the median on TextureView, and looser on SurfaceView; with one on
each path the SurfaceView screen's reported timing ran 25 to 45 ms behind.

The library doesn't synchronize clocks or carry the schedule between devices. The sample app
has a complete example over UDP on the LAN, with a script that measures how far apart two
devices are: see `samples/README.md`. On two identical TVs it kept the pictures within one frame
(33 ms) of each other, with a median gap of about 5 ms. Muted playback was tested; with audio on,
its start-up delay differs between devices and isn't compensated yet.

---

## Shuffle

Manage the shuffled order in the host and push assets via `prepareNext`.

**Shuffle, reshuffle every cycle:**

```kotlin
data class Asset(val spec: GaplessAsset, val durationMs: Long)

val all: List<Asset> = listOf(/* ... */)
val shuffled = all.shuffled().toMutableList()
var index = 0
val durations = all.associate { it.spec.id to it.durationMs }

fun nextShuffled(): Asset {
    if (index >= shuffled.size) {
        shuffled.shuffle()
        index = 0
    }
    return shuffled[index++]
}

manager.start(nextShuffled().spec)

lifecycleScope.launch {
    manager.events.collect { event ->
        if (event is GaplessEvent.Started) {
            val next = nextShuffled()
            manager.prepareNext(next.spec)
            val elapsed = System.currentTimeMillis() - event.timestamp
            launch {
                delay((durations[event.asset.id] ?: return@launch) - elapsed)
                manager.play(next.spec)
            }
        }
    }
}
```

**Prevent the last-played asset from appearing first after a reshuffle:**

```kotlin
fun nextShuffled(): Asset {
    if (index >= shuffled.size) {
        val last = shuffled.last()
        shuffled.shuffle()
        if (shuffled.size > 1 && shuffled.first().spec.id == last.spec.id) Collections.swap(shuffled, 0, 1)
        index = 0
    }
    return shuffled[index++]
}
```

Wire it up the same way as above — `prepareNext` + delayed `play`.

---

## Sample App

The included sample demonstrates a production-style digital signage setup where **the player runs in a completely separate OS process** from the launcher activity.

```
app process                           :player process
+-----------------------------------------+    +------------------------------+
|  MainActivity (thin launcher)           |    |  PlayerActivity              |
|                                         |    |  GaplessPlayer composable    |
|  WatchdogService (foreground) --- bind -+----+  GaplessController           |
|  detects crash, restarts player         |    |                              |
+-----------------------------------------+    |  PlayerService               |
                                               |  (keepalive stub)            |
                                               +------------------------------+
```

**Why a separate process?**

- A crash in the player (ExoPlayer, WebView, Coil) cannot take down the watchdog.
- The watchdog (`WatchdogService`) is a foreground service in the main process. It holds a Binder to `PlayerService` in `:player`. When `:player` dies, `onServiceDisconnected` fires and the watchdog automatically restarts both the service and the activity.
- Android 10 and later block activity starts from the background, so the watchdog can only reopen the player if the app may draw over other apps: `adb shell appops set io.screenly.labs.gapless.sample SYSTEM_ALERT_WINDOW allow`. Without it, tapping the watchdog's notification brings the player back.
- When the system kills the main process for memory, it restarts the watchdog with its original launch extras, so the player comes back on the same playlist. Android delays that restart, by up to several minutes after repeated kills, and the main process ranks below the player when memory runs out. On a device that runs out of memory often, make the player the home app instead, which Android restarts at once.
- `PlayerActivity` uses `singleInstance` launch mode, so only one player instance ever exists.
- `MainActivity` immediately calls `finish()` after starting the watchdog. It has no logic of its own.

**Running the sample:**

The app plays generated test media from `app/src/main/assets/samples/`: clips with an on-screen timer, frame counter and first and last frame markers, still images, a web page, and deliberately broken files. Pick a playlist with a launch extra:

```sh
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --es playlist codecs
```

`samples/README.md` lists every asset and playlist, the other extras (volume, device clock overlay), and how to regenerate the media.

**Not seeing the `Started`/`Ended`/`Preloading` logs?** Some locked-down devices (e.g. Fire TV) ship with
`persist.log.tag = I`, which raises the global logcat level to `INFO` and drops every `Log.d` call. Playback
still runs; the debug logs are just filtered. Whitelist the tag to see them:

```sh
adb shell setprop log.tag.GaplessPlayer VERBOSE   # app sample tag; lasts until reboot
```

---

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

## Background audio

`GaplessAudio` plays sound with no picture, such as background music or announcements, apart from the layers
of any player. Tracks follow each other with no gap, and the app chooses each next one, as it does for a
layer.

```kotlin
val music = GaplessAudio(applicationContext)
val tracks = listOf(
    GaplessAudioTrack("song-1", "https://example.com/music/1.mp3"),
    GaplessAudioTrack("song-2", "https://example.com/music/2.mp3"),
)
var next = 0

scope.launch {
    music.events.collect { event ->
        // Stage the next track as each one starts, so it follows with no gap.
        if (event is GaplessAudioEvent.Started) music.prepareNext(tracks[++next % tracks.size])
    }
}
music.play(tracks[0])

// Later, when the screen goes away:
music.close()
```

- `prepareNext` stages the track that follows the one playing. Media3 plays the two as one playlist, so the
  join has no gap, and an encoder's padding is trimmed where the file records it (MP3 with a LAME or iTunes
  header, AAC in MP4). `play` cuts to a track at once and forgets the staged one. Staging again replaces
  the staged track.
- `events` reports `Started`, `Completed`, `Ended` and `Error` for each track, each with its `playbackId`.
  A track that fails is reported, and the staged track, if any, plays instead; with none, the channel falls
  silent until the next `play`.
- `current` is the track playing with what its file says about itself: title, artist, album and cover art
  from its tags, and its length. With `positionMs`, that is enough for a now-playing card, for example a
  `GaplessAsset.Content` in a layer. A file without tags gives nulls.
- It takes no audio focus. It plays alongside the sound of videos, pages and TV inputs, and nothing pauses
  it but the app. `volume` sets the channel's volume, multiplying each track's own. To duck the music under
  an announcement, play the announcement on a second `GaplessAudio` and lower the first one's `volume`
  while it plays.
- It plays whatever Media3 plays as audio: MP3, AAC, FLAC, Opus, WAV and audio streams over HLS. A video
  file plays its sound only; no video decoder is opened. A live stream has no length.
- It lives as long as the app keeps it, independent of any `GaplessPlayer`. Create it on the main thread
  with an application context, and close it when done. To keep music playing across an activity being
  recreated, hold it somewhere that outlives the activity, such as a `ViewModel`.

## Web Page Support

Web assets use Android WebView and work out of the box for most sites. For **PWAs and service-worker-dependent pages** (common in digital signage platforms), you must configure `ServiceWorkerController` before any `WebView` is created in your process. Add this to your `Activity.onCreate()` or `Application.onCreate()`:

```kotlin
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse

ServiceWorkerController.getInstance().apply {
    serviceWorkerWebSettings.allowContentAccess = true
    serviceWorkerWebSettings.allowFileAccess = true
    setServiceWorkerClient(object : ServiceWorkerClient() {
        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = null
    })
}
```

Without this, service workers will fail to make network requests and the page will appear to load but never display content.

### Laying a page out at its own size

A page lays itself out at the player's size in CSS pixels, which is the player's size in pixels divided by the
screen's density. A TV running its interface at 1280x720 with a density of 1.33 gives pages 960x540, so a
dashboard designed for 1920x1080 wraps, overflows or shows its mobile layout.

Give the asset the size it was designed for:

```kotlin
GaplessAsset.Web(
    id = "board", uri = "https://example.com/board",
    viewportWidth = 1920, viewportHeight = 1080, // laid out at 1920x1080 CSS pixels on any screen
)
```

The page then lays out at exactly that size and is scaled to the player, as `fit` says, with `backgroundColor`
around it, just like an image of that size. The library sets the page's `<meta name="viewport">` to the width
before the page's own scripts run, and keeps it there if the page changes it. The page still draws at the
player's own resolution, so text stays sharp and nothing larger than the player is rendered (except with
`Cover` or `Original`, where the parts outside the player are cut off). On WebView versions older than 87 the
width is set when the page first paints, so the page may lay out once at the player's size first.

### Scripts in the page

`javaScript` on a `GaplessAsset.Web` runs in every document the page loads, before the page's own scripts
and before anything is drawn. Styles it adds apply from the first paint, so a hidden cookie
banner never flashes up. It runs again on each navigation and refresh.

```kotlin
GaplessAsset.Web(
    id = "news",
    uri = "https://news.example.com",
    javaScript = """
        const style = document.createElement('style');
        style.textContent = '#cookie-banner { display: none !important } ::-webkit-scrollbar { display: none }';
        (document.head || document.documentElement).appendChild(style);
    """,
)
```

At document start the page's elements don't exist yet, so act on them through CSS, a
`MutationObserver`, or an event such as `load`. The script runs only in the page's own origin
(scheme, host and port), so a redirect to a sign-in page elsewhere doesn't get it; set
`javaScriptOrigins` to allow others, or `setOf("*")` for all. Pages that aren't http or https
allow every origin by default. On WebView versions before 87, which can't run scripts that early,
the script runs once the page first paints instead.

### Showing a page only when it is ready

A page is normally shown as soon as it first paints, which for a dashboard can be an empty frame
while its data loads. With `waitForPageReady = true` it is shown when it calls `gapless.ready()`
instead. The page can make the call itself, or a `javaScript` can, for example on `load`:

```kotlin
GaplessAsset.Web(
    id = "dashboard",
    uri = "https://dashboard.example.com",
    waitForPageReady = true,
    javaScript = "window.addEventListener('load', () => gapless.ready())",
)
```

The page loads while the asset before it plays, so it is normally ready at its turn. A page that
never calls `gapless.ready()` is shown anyway once `play()` stops waiting, the same as a page
that never paints. Any page in the WebView can call `gapless.ready()`, but all it decides is when
the page is shown.

### Knowing when the page is on screen

A page is loaded and running while the asset before it still plays, and the web platform doesn't tell
it so: `document.visibilityState` is `visible` the whole time. Two things cover that.

The hidden page is silent. Its audio is muted until it is shown, so a page with an unmuted video
doesn't play over the asset before it. `GaplessAsset.Web(muted = true)` keeps it silent after it is shown
as well. Both need a WebView that supports muting; on an older one the page is not muted.

The page is told when it is shown. `gapless.isShown()` returns true from then on, and a `gaplessshown`
event fires on `window`. Use them to start a video or an animation from its beginning:

```js
function start() { document.querySelector('video').play(); }
if (gapless.isShown()) start();
else window.addEventListener('gaplessshown', start, { once: true });
```

Check `gapless.isShown()` first, as above: a page that is cut to before it has finished loading is
shown before its script has added the listener. A page that is refreshed gets the event when its new
copy is shown.

### HTML and JavaScript apps

To play an app shipped as files, such as an archive from a CMS with an `index.html`, its scripts
and its data, serve it with androidx `WebViewAssetLoader` under an https domain of its own and play
that address. [docs/web-apps.md](docs/web-apps.md) shows how, how to let such an app call APIs that
don't allow CORS through a proxy in the host app, and why loading it from `file://` or turning CORS
off isn't recommended.

---

## How It Works

Each media type uses a different strategy to eliminate the gap:

**Video** uses two ExoPlayers, each drawing to its own `TextureView`. While one plays, the other loads the next clip and waits, paused, on its first frame, already sized to the clip's shape. The cut swaps which view is visible in one UI frame and clears the old player, so nothing is copied or resized on screen. On a device that can't open a second decoder, the player switches to hard cuts: the outgoing clip's last frame stays up while the next clip's decoder opens.

**Images** maintain two Coil slots (A and B) in the Compose hierarchy at all times. While one slot is visible, the other enqueues the next image with Coil in the background. On transition, the active slot index flips. Both slots stay composed so Coil keeps the decoded bitmap warm.

**Web pages** keep two WebView instances (A always-on, B created lazily). While one is visible, the other loads the next URL. On transition, the active slot flips and the previous WebView is either blanked (`about:blank`) or destroyed, so only one view holds live content at a time.

---

## Alternative Repositories

**GitHub Packages** (requires a token even for public packages):

```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/Screenly-Labs/gapless")
        credentials {
            username = System.getenv("GITHUB_ACTOR")
            password = System.getenv("GITHUB_TOKEN")
        }
    }
}
```

**JitPack:**

```kotlin
repositories {
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("com.github.Screenly-Labs:gapless:v2026.12.0")
}
```

---

## Releasing

Releases are published from git tags: merge a PR that sets `VERSION` in `gradle.properties`, then push a matching `v<VERSION>` tag from `master` (e.g. `v2026.11.0`). The **Publish** workflow checks the tag against `VERSION`, publishes to Maven Central and GitHub Packages, and creates the GitHub Release with generated notes and the AAR attached. See [VERSIONING.md](VERSIONING.md#releasing) for the full steps.

---

## Credits

Gapless was written by **[514sid](https://github.com/514sid)**, its original author, who designed the playback engine and maintained the library up to 0.2.0 under [`514sid/gapless`](https://github.com/514sid/gapless) and the `io.github.514sid` Maven group. It is now developed at Screenly Labs, with 514sid's work as its foundation. Thank you!

---

## License

MIT. See [LICENSE.md](LICENSE.md).
