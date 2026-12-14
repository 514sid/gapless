# `GaplessPlayer`

The Compose entry point. Pair it with a `GaplessController`.

```kotlin
GaplessPlayer(
    modifier     = Modifier.fillMaxSize(),
    controller   = controller,
    rotation     = GaplessRotation.Deg90,
    videoConfig  = GaplessVideoConfig(         // optional; shown with non-default values
        enableDecoderFallback               = true,
        stallTimeoutMs                      = 30_000,
        minBufferMs                         = 2_000,
        maxBufferMs                         = 8_000,
        bufferForPlaybackMs                 = 1_000,
        bufferForPlaybackAfterRebufferMs    = 2_000,
        targetBufferBytes                   = 64 * 1024 * 1024,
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
    decoders     = decoders,                   // optional; the decoder limits, shared with other players
)
```

A player shows one asset at a time. For several things on screen at once, use a controller and a player
for each, laid out with Compose, and give them all the same `decoders`; see [Several players](players.md).
`placement` is explained there too. Use one `GaplessPlayer` per controller: two on the same controller would
split its commands between them.

When nothing is playing, the player draws nothing, and what is behind it shows: the window's background, or another player stacked beneath it.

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
the config once rather than on every recomposition. A rebuild blanks the player for a moment and reloads its
page; a video on screen goes on from where it was. Of the video config, `stallTimeoutMs`, `reuseDecoder` and
`playBeyondDecoderCapabilities` apply to the running players without a rebuild, and so does a new limit set on
`decoders`. Passing a different `GaplessDecoders` instance rebuilds them.

```kotlin
val webConfig = remember {
    GaplessWebConfig(configureWebView = { view -> view.addJavascriptInterface(MyBridge(), "app") })
}
```

## `GaplessDecoders`

A device has a fixed number of video decoders, whatever the layout. A player of video uses up to two, one
for the clip on screen and one for the next, so two players of video would want four. `GaplessDecoders`
holds the limits the players given the same instance share:

```kotlin
val decoders = remember { GaplessDecoders(maxVideoDecoders = 2, maxLargeVideoDecoders = 1) }
```

- `maxVideoDecoders` is the most video decoders the players use at once; null (the default) is no limit.
  The clip on screen in each player always gets a decoder, and a next clip gets one only while one is
  spare, otherwise its cut is a hard cut. A clip that needs a decoder when every one is held by a clip on
  screen in another player isn't played: `DecoderLimitReached` then `PlaybackError` say so. Set it to the
  number of players that play video for hard cuts throughout.
- `maxLargeVideoDecoders` is the most decoders held at once for clips larger than 1080p. It defaults to 1,
  since many chips can't hold two 4K decoders. Beyond it the cut to a large clip is a hard cut.

Create one for the screen, `remember`ed so it outlives recomposition, and pass it to every player. A player
given none gets its own, with these defaults. Both are `var`s: set them on the main thread while playing and
they apply from the next clip, without new players. A player that only shows images, pages or app content
opens no decoder. [Sharing video decoders](players.md#sharing-video-decoders) has the details.

## Video resolution

The library is built and tested for video up to 4K. It doesn't cap resolution itself: a clip plays if
a decoder on the device declares it can play it, and is refused with `PlaybackError` (or `PreloadError`
while staged) if none does. What a decoder declares covers the clip's size, frame rate, profile and
level, so a device can play 4K HEVC and refuse 4K H.264 at a level its H.264 decoder doesn't take.

4K in other shapes follows the same rule. Cinema 4K (4096x2160) and ultrawide clips such as 3840x1600
play where the decoder declares their size: on a Xiaomi TV Stick 4K, 3840x1600 plays and 4096x2160 is
refused, since its HEVC decoder declares 3840 wide at most. A portrait clip (2160x3840) is tried wherever its landscape
size is declared, since most decoders handle a size either way round without saying so.

Anything above 1080p counts as large for [`maxLargeVideoDecoders`](#gaplessdecoders), whatever its shape, and 8K counts the
same as 4K. Above 4K, a clip plays only on a device that declares it (some RK3588 boxes and 8K TVs do),
and two decoders that size at once are beyond most of them, so expect hard cuts.

`playBeyondDecoderCapabilities = true` tries a clip past what its decoder declares instead of refusing
it. The decoder may manage, fail to open, or open and never put out a frame. On a Xiaomi TV Stick 4K an
8K clip did the last: it was reported started after the 10 second ready timeout with nothing on screen,
and the clip staged behind it couldn't start either until the 8K decoder was released. Use it only on a
device you have tested with the files you play.
