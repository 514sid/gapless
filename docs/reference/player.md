# `GaplessPlayer`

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
[Several things on screen at once](layers.md).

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

## Video resolution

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
