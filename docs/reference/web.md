# Web pages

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

## Laying a page out at its own size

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

## Scripts in the page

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

## Showing a page only when it is ready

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

## Knowing when the page is on screen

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

## HTML and JavaScript apps

To play an app shipped as files, such as an archive from a CMS with an `index.html`, its scripts
and its data, serve it with androidx `WebViewAssetLoader` under an https domain of its own and play
that address. [docs/web-apps.md](../web-apps.md) shows how, how to let such an app call APIs that
don't allow CORS through a proxy in the host app, and why loading it from `file://` or turning CORS
off isn't recommended.
