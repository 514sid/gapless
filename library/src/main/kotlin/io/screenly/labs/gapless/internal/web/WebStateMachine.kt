package io.screenly.labs.gapless.internal.web

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.screenly.labs.gapless.GaplessWebConfig
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * A/B web slots. The WebViews are created on the first web asset, not up front: constructing one
 * throws when the device has no usable WebView provider (common on TV boxes while WebView updates),
 * and that must fail only the web asset, not every playlist. A slot whose renderer process dies is
 * destroyed and replaced, since an unhandled renderer death kills the app. A renderer that stops
 * responding (it no longer paints pages or runs scripts, while its memory keeps growing) is killed
 * and replaced the same way; see [onPaintTimeout].
 *
 * @param respondsToScript Whether the renderer behind a WebView still runs scripts. Replaced in tests.
 */
@MainThread
@SuppressLint("SetJavaScriptEnabled")
internal class WebStateMachine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: GaplessWebConfig = GaplessWebConfig(),
    private val respondsToScript: suspend (WebView) -> Boolean = ::runsScript,
) {
    var onError: ((String) -> Unit)? = null
    var onPreloadError: ((assetId: String, message: String) -> Unit)? = null
    companion object {
        private const val TAG = "WebStateMachine"
        private const val PAINT_TIMEOUT_MS = 5_000L
        // Kept short so the paint timeout and this check end before the controller's default
        // readyTimeoutMs of 10 seconds, which would report the hung page as started.
        private const val SCRIPT_TIMEOUT_MS = 3_000L

        /** How long a killed renderer gets to report its death before it is replaced anyway. */
        private const val RENDERER_DEATH_TIMEOUT_MS = 2_000L
        internal const val RENDERER_HUNG = "WebView renderer stopped responding"

        /** Runs a trivial script in [view]'s page; false when the renderer doesn't answer in time. */
        private suspend fun runsScript(view: WebView): Boolean {
            val answered = CompletableDeferred<Unit>()
            view.evaluateJavascript("1") { answered.complete(Unit) }
            return withTimeoutOrNull(SCRIPT_TIMEOUT_MS) { answered.await() } != null
        }
        /** Tells the page it is on screen now; see [reveal]. */
        internal const val SHOWN_EVENT_SCRIPT = "window.dispatchEvent(new Event('gaplessshown'));"
        private const val BLANK_PAGE =
            "<html><head><style>body { background-color: black; margin: 0; padding: 0; }</style></head><body></body></html>"
    }

    private val views = arrayOfNulls<WebView>(2)

    /** Views of a renderer [onPaintTimeout] killed, whose death hasn't been reported yet. */
    private val dying = mutableSetOf<WebView>()
    private var rendererDied: CompletableDeferred<Unit>? = null

    /** The URL each slot was last asked to load, or null while it shows the blank page. */
    private val loadedUrls = arrayOfNulls<String>(2)

    /** The page each slot is loading or showing, for its script and readiness; null when blank. */
    private val slotItems = arrayOfNulls<PlaybackItem.Web>(2)

    /** Per slot: the document-start scripts registered for its page, removed when the page goes. */
    private val scriptHandlers = arrayOf(mutableListOf<ScriptHandler>(), mutableListOf<ScriptHandler>())

    /** Per slot: the page has painted. */
    private val painted = BooleanArray(2)

    /** Per slot: the page has called `gapless.ready()` since it started loading. */
    private val pageReady = BooleanArray(2)

    private val documentStartScripts: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)
    }

    private val canMuteAudio: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO) }.getOrDefault(false)
    }

    /** The WebView whose page is on screen. Read by `gapless.isShown()` on a WebView thread. */
    @Volatile private var shownView: WebView? = null

    private var debuggingConfigured = false

    /**
     * How far the player is turned, in degrees clockwise. Pages loaded from then on are told the
     * screen is turned too; see [screenRotationScript].
     */
    var pageRotation: Int = 0

    var renderState by mutableStateOf(WebPlayerState())
        private set

    private var pendingItem: PlaybackItem.Web? = null
    private var transitionJob: Job? = null
    /** Checks the renderer of a page a play() gave up waiting for, before staging over it; see [prepare]. */
    private var prepareJob: Job? = null
    private var refreshJob: Job? = null
    private var commitDeferred: CompletableDeferred<Unit>? = null

    /** True while the refresh loop is loading a new copy of the current page into the hidden slot. */
    private var isRefreshing = false

    /** The page on screen, for restarting its refresh loop. */
    private var shownItem: PlaybackItem.Web? = null

    /** Whether a page is staged or shown. Its WebViews outlive it, blanked, for the next page. */
    val holdsPage: Boolean get() = pendingItem != null || shownItem != null

    /** True while play() waits for the hidden slot to paint before swapping to it. */
    private var awaitingSwap = false

    /** The page passed to [play] has been swapped in, painted (or after the paint timeout). */
    var onShown: ((playbackId: UUID) -> Unit)? = null

    var pageCommitted: Boolean = false
        private set

    private val inactiveSlot: Int
        get() = if (renderState.activeSlot == 0) 1 else 0

    private val inactiveWebView: WebView?
        get() = views[inactiveSlot]

    /**
     * Debug logging, off unless enabled with `adb shell setprop log.tag.WebStateMachine DEBUG`.
     * These lines include page URLs, which may carry tokens, so they stay out of release logs.
     */
    private fun logDebug(message: String) {
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, message)
    }

    private fun WebView.slotName(): String = if (this === views[0]) "Slot A" else "Slot B"

    private fun slotOf(view: WebView): Int = views.indexOfFirst { it === view }

    /** Creates any missing WebView. Returns an error message when WebView can't be created. */
    private fun ensureViews(): String? {
        if (views[0] != null && views[1] != null) return null
        try {
            if (!debuggingConfigured && config.enableChromeDebugging) {
                WebView.setWebContentsDebuggingEnabled(true)
                logDebug("WebView remote debugging enabled via Chrome.")
            }
            debuggingConfigured = true
            for (slot in views.indices) {
                if (views[slot] == null) {
                    views[slot] = createWebView(slot)
                    setMuted(slot, true)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "WebView is unavailable", e)
            return "WebView is unavailable: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            publishViews()
        }
        return null
    }

    private fun publishViews() {
        renderState = renderState.copy(webViewA = views[0], webViewB = views[1])
    }

    private fun WebView.loadPage(item: PlaybackItem.Web) {
        val slot = slotOf(this)
        if (slot >= 0) {
            loadedUrls[slot] = item.url
            setSlotItem(slot, item)
        }
        post {
            // A clear() in the same turn has already blanked the slot. Loading now would leave a
            // page running in a slot the state machine counts as empty.
            if (slot >= 0 && (views[slot] !== this || slotItems[slot] !== item)) return@post
            if (item.requestHeaders.isEmpty()) loadUrl(item.url) else loadUrl(item.url, item.requestHeaders)
        }
    }

    /**
     * Gives [slot] the script and readiness rules of [item], or none for a blank page. A document
     * start script registered for the slot's previous page is removed first, so it can't run in
     * the next one.
     */
    private fun setSlotItem(slot: Int, item: PlaybackItem.Web?) {
        scriptHandlers[slot].forEach { it.remove() }
        scriptHandlers[slot].clear()
        slotItems[slot] = item
        painted[slot] = false
        pageReady[slot] = false
        setLayout(slot, WebLayout(item?.viewport, item?.framing ?: Framing()))
        val view = views[slot] ?: return
        val scripts = listOfNotNull(
            pageRotation.takeIf { item != null && it != 0 }?.let { screenRotationScript(it) to setOf("*") },
            item?.viewport?.let { viewportScript(it) to setOf("*") },
            item?.javaScript?.let { it to item.javaScriptOrigins },
        )
        if (scripts.isEmpty()) return
        if (documentStartScripts) {
            for ((script, origins) in scripts) {
                try {
                    scriptHandlers[slot] += WebViewCompat.addDocumentStartJavaScript(view, script, origins)
                } catch (e: IllegalArgumentException) {
                    // A malformed origin rule. The page plays without its script rather than not at all.
                    Log.e(TAG, "Can't add the script for ${item?.assetId}: ${e.message}")
                }
            }
        } else if (!scriptFallbackWarned) {
            scriptFallbackWarned = true
            Log.w(TAG, "This WebView can't run scripts at document start; they run once the page paints")
        }
    }

    private var scriptFallbackWarned = false

    private fun setLayout(slot: Int, layout: WebLayout) {
        renderState = if (slot == 0) renderState.copy(layoutA = layout) else renderState.copy(layoutB = layout)
    }

    /** Whether [url] is in one of [origins], as the document start script rules match it. */
    private fun originAllowed(url: String, origins: Set<String>): Boolean {
        if ("*" in origins) return true
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val port = if (uri.port == -1) "" else ":${uri.port}"
        return "${uri.scheme?.lowercase()}://${uri.host?.lowercase()}$port" in origins
    }

    /**
     * [slot]'s page may be shown once it has painted and, if it asked to be waited for, called
     * `gapless.ready()`. Only the hidden slot being prepared counts.
     */
    private fun maybeCommit(slot: Int) {
        if (slot != inactiveSlot || !painted[slot]) return
        if (slotItems[slot]?.waitForReady == true && !pageReady[slot]) return
        // A refresh borrows the hidden slot for a new copy of the page on screen. That painting
        // doesn't make the staged page ready.
        if (!isRefreshing) pageCommitted = true
        commitDeferred?.complete(Unit)
    }

    /** `gapless.ready()`, called by the page. Main thread. */
    private fun onPageReady(view: WebView) {
        val slot = slotOf(view)
        if (slot < 0 || slotItems[slot] == null || pageReady[slot]) return
        logDebug("${view.slotName()} page called gapless.ready()")
        pageReady[slot] = true
        maybeCommit(slot)
    }

    /**
     * Puts [slot] on screen. A page is loaded and running in the hidden slot before it is shown,
     * and nothing in the web platform tells it so: `document.visibilityState` is "visible"
     * throughout. So the hidden slot is kept silent, and the page is told when its turn comes:
     * `gapless.isShown()` turns true and a `gaplessshown` event fires on its window. It gets its
     * sound unless its item is [muted].
     */
    private fun reveal(slot: Int, muted: Boolean) {
        renderState = renderState.copy(activeSlot = slot)
        shownView = views[slot]
        for (s in views.indices) setMuted(s, muted || s != slot)
        views[slot]?.evaluateJavascript(SHOWN_EVENT_SCRIPT, null)
    }

    private fun setMuted(slot: Int, muted: Boolean) {
        val view = views[slot] ?: return
        if (!canMuteAudio) return
        runCatching { WebViewCompat.setAudioMuted(view, muted) }
            .onFailure { Log.w(TAG, "Can't mute ${view.slotName()}: ${it.message}") }
    }

    /** The `gapless` object pages see. Its calls arrive on a WebView thread. */
    private inner class PageBridge(private val view: WebView) {
        @JavascriptInterface
        fun isShown(): Boolean = shownView === view

        @JavascriptInterface
        fun ready() {
            // Not view.post(): that waits until the view is attached to a window.
            mainHandler.post { onPageReady(view) }
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    fun prepare(item: PlaybackItem.Web) {
        // A play() still waiting for its page to paint, in the slot this page is about to take.
        val abandoned = awaitingSwap
        transitionJob?.cancel()
        prepareJob?.cancel()
        // The page on screen goes on refreshing while the next one is staged. A refresh that is
        // loading right now gives the hidden slot up and waits for its next turn.
        if (isRefreshing) restartRefreshLoop()

        ensureViews()?.let { message ->
            pendingItem = null
            pageCommitted = false
            onPreloadError?.invoke(item.assetId, message)
            return
        }

        pendingItem = item
        if (abandoned) {
            // That page never showed and the app has moved on. Its renderer may have hung, and so
            // would this page in it, so check it as play() would have. Both slots share the
            // renderer: a hung one is replaced, and the page play() waited for is reported.
            val slot = inactiveSlot
            prepareJob = scope.launch {
                if (!onPaintTimeout(slot)) onError?.invoke(RENDERER_HUNG)
                if (pendingItem === item) load(item)
            }
            return
        }
        load(item)
    }

    private fun load(item: PlaybackItem.Web) {
        commitDeferred = CompletableDeferred()
        pageCommitted = false
        val targetView = inactiveWebView ?: return
        logDebug("prepare(): Preloading URL into ${targetView.slotName()} -> ${item.url}")
        targetView.loadPage(item)
    }

    fun play(item: PlaybackItem.Web) {
        transitionJob?.cancel()
        prepareJob?.cancel()
        refreshJob?.cancel()
        isRefreshing = false

        ensureViews()?.let { message ->
            pendingItem = null
            onError?.invoke(message)
            return
        }

        val target = inactiveSlot
        // Staged, and still in the hidden slot: a refresh of the page on screen may have borrowed it.
        val staged = pendingItem?.playbackId == item.playbackId && slotItems[target]?.playbackId == item.playbackId
        val alreadyCommitted = staged && pageCommitted

        if (!staged) {
            Log.w(TAG, "play(): Item was NOT pending! Forcing immediate load.")
            commitDeferred = CompletableDeferred()
            pageCommitted = false
            inactiveWebView?.loadPage(item)
        }

        pendingItem = null

        if (alreadyCommitted) {
            // The preloaded page has already painted, so swap synchronously. Deferring to a
            // coroutine here would let a following prepare() of a non-web asset clear the web
            // slots before the swap applies, leaving a blank slot on screen.
            logDebug("play(): Already committed, swapping immediately to slot $target.")
            show(item, target)
            transitionJob = scope.launch {
                delay(150)
                if (renderState.activeSlot == target) {
                    inactiveWebView?.loadBlank()
                }
            }
            return
        }

        transitionJob = scope.launch {
            logDebug("play(): Waiting for page to visually commit before swapping...")

            awaitingSwap = true
            val swap = try {
                withTimeout(PAINT_TIMEOUT_MS) { commitDeferred?.await() }
                logDebug("play(): Pixels painted! Swapping instantly to slot $target.")
                true
            } catch (_: TimeoutCancellationException) {
                if (onPaintTimeout(target)) {
                    Log.w(TAG, "play(): Page did not paint in time; swapping anyway.")
                    true
                } else {
                    onError?.invoke(RENDERER_HUNG)
                    false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The page failed or its renderer died, and that was already reported. Swapping
                // would put a blank slot on screen and blank the page still showing.
                Log.w(TAG, "play(): Page failed before painting; keeping the current page: ${e.message}")
                false
            } finally {
                awaitingSwap = false
            }
            if (!swap) return@launch

            show(item, target)

            delay(150)
            if (renderState.activeSlot == target) {
                inactiveWebView?.loadBlank()
            }
        }
    }

    /** Puts [item], loaded in [slot], on screen and starts refreshing it if it asks for that. */
    private fun show(item: PlaybackItem.Web, slot: Int) {
        reveal(slot, item.muted)
        shownItem = item
        onShown?.invoke(item.playbackId)
        // Its own job, not part of the transition: staging the next page cancels that one.
        if (item.refreshIntervalMs > 0L) startSeamlessRefreshLoop(item)
    }

    private fun restartRefreshLoop() {
        refreshJob?.cancel()
        isRefreshing = false
        shownItem?.takeIf { it.refreshIntervalMs > 0L }?.let { startSeamlessRefreshLoop(it) }
    }

    /**
     * Gives the hidden slot back after a refresh used it: to the staged page, which is loaded
     * again, or to the blank page when nothing is staged.
     */
    private fun restoreHiddenSlot() {
        val view = inactiveWebView ?: return
        val staged = pendingItem
        when {
            staged == null -> view.loadBlank()
            slotItems[inactiveSlot] === staged -> Unit // staged again while the refresh finished
            else -> {
                commitDeferred = CompletableDeferred()
                pageCommitted = false
                view.loadPage(staged)
            }
        }
    }

    /**
     * Reloads [item] every [PlaybackItem.Web.refreshIntervalMs] while it is on screen: a new copy
     * loads in the hidden slot and is swapped in once it has painted. There is one hidden slot, so
     * while the next page is staged in it the refresh borrows the slot and the staged page is
     * loaded again afterwards. A play() that arrives in between loads the page itself.
     */
    private fun startSeamlessRefreshLoop(item: PlaybackItem.Web) {
        logDebug("Refresh loop started. Interval: ${item.refreshIntervalMs}ms")

        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (true) {
                delay(item.refreshIntervalMs)

                val target = inactiveSlot
                val targetView = inactiveWebView ?: continue

                logDebug("Refresh triggered: Preloading ${item.url} into ${targetView.slotName()}")
                commitDeferred = CompletableDeferred()
                pageCommitted = false
                isRefreshing = true
                targetView.loadPage(item)

                try {
                    withTimeout(PAINT_TIMEOUT_MS) { commitDeferred?.await() }
                    isRefreshing = false

                    logDebug("Refresh ready! Swapping instantly to slot $target.")
                    reveal(target, item.muted)

                    delay(150)
                    if (renderState.activeSlot == target) restoreHiddenSlot()
                } catch (_: TimeoutCancellationException) {
                    isRefreshing = false
                    if (!onPaintTimeout(target)) {
                        // The page on screen ran in the same renderer, so it is gone too.
                        onError?.invoke(RENDERER_HUNG)
                        break
                    }
                    Log.w(TAG, "Refresh timed out. Keeping current page visible.")
                    restoreHiddenSlot()
                } catch (e: CancellationException) {
                    // prepare() or play() took the hidden slot for the next page. Touching it here
                    // would wipe that page and its scripts.
                    throw e
                } catch (_: Exception) {
                    isRefreshing = false
                    Log.w(TAG, "Refresh failed. Keeping current page visible.")
                    restoreHiddenSlot()
                }
            }
        }
    }

    fun clear() {
        logDebug("clear(): Blanking both slots and resetting state.")
        transitionJob?.cancel()
        prepareJob?.cancel()
        refreshJob?.cancel()
        commitDeferred?.cancel()
        isRefreshing = false
        pendingItem = null
        shownItem = null
        // Only a slot that holds a page. This runs on every cut to a video or an image, and
        // loading the blank page again is a full navigation each time.
        for (s in views.indices) if (loadedUrls[s] != null) views[s]?.loadBlank()
        shownView = null
        for (s in views.indices) setMuted(s, true)
        renderState = renderState.copy(activeSlot = 0)
    }

    fun release() {
        logDebug("release(): Destroying WebViews to free memory.")
        clear()
        for (slot in views.indices) {
            val view = views[slot] ?: continue
            // Destroyed while still in the window, the WebView took down the renderer it shares
            // with the WebViews of the players that replace these ones: their page then failed
            // with "renderer gone" on a TCL TV each time the players were rebuilt.
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            views[slot] = null
        }
        publishViews()
    }

    /**
     * The renderer behind [view] crashed or was killed to reclaim memory. Returning false from
     * [WebViewClient.onRenderProcessGone] makes Android kill the app, so replace the WebView and
     * report the loss against whatever asset that slot was showing or loading.
     */
    private fun onRendererGone(view: WebView) {
        // A view of a renderer this machine killed: it is replaced once the renderer is gone.
        if (dying.remove(view)) {
            if (dying.isEmpty()) rendererDied?.complete(Unit)
            return
        }
        val slot = slotOf(view)
        if (slot < 0) return
        val hadPage = loadedUrls[slot] != null
        val wasActive = slot == renderState.activeSlot
        // Read before the deferred completes below, which lets play() resume and clear the flag.
        val swapPending = awaitingSwap
        val message = "WebView renderer gone on ${view.slotName()}"
        Log.e(TAG, message)

        replaceView(slot)
        publishViews()

        if (!hadPage) return
        if (!wasActive) commitDeferred?.completeExceptionally(Exception(message))
        val pending = pendingItem
        when {
            wasActive -> {
                refreshJob?.cancel()
                onError?.invoke(message)
            }
            // A refresh had the slot, not the staged page; the refresh loop puts that one back.
            isRefreshing -> Unit
            pending != null -> {
                pendingItem = null
                onPreloadError?.invoke(pending.assetId, message)
            }
            swapPending -> onError?.invoke(message)
            // A refresh or a page already swapped out: the visible page is unaffected.
            else -> Unit
        }
    }

    private fun replaceView(slot: Int) {
        val view = views[slot] ?: return
        // A dead WebView must leave the hierarchy before it is destroyed.
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        views[slot] = null
        loadedUrls[slot] = null
        scriptHandlers[slot].clear() // went with the destroyed WebView
        setLayout(slot, WebLayout())
        slotItems[slot] = null
        painted[slot] = false
        pageReady[slot] = false
        if (shownView === view) shownView = null
        try {
            views[slot] = createWebView(slot)
            setMuted(slot, true)
        } catch (e: Exception) {
            Log.e(TAG, "Could not replace WebView on slot $slot", e)
        }
    }

    /**
     * A page in [slot] did not paint within [PAINT_TIMEOUT_MS]. A slow page still runs scripts, so
     * the caller goes on as before. A renderer that doesn't is hung: on a TV in a soak test one
     * stopped painting every page for hours while it grew past 500 MB, until the system killed it.
     * Kill it now and start both slots on a fresh one. Returns whether the renderer is responsive.
     */
    private suspend fun onPaintTimeout(slot: Int): Boolean {
        val view = views[slot] ?: return true
        if (respondsToScript(view)) return true
        // Checked again: the renderer may have died and been replaced while the script was pending.
        if (views[slot] !== view) return false
        Log.e(TAG, "$RENDERER_HUNG; restarting it")
        // Both slots share one renderer. Kill it, or the new WebViews could attach to it again, and
        // wait for it to go: views made while it is still dying join it and die with it, taking the
        // next page down. On a TCL TV that next page was reported lost every time.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && view.webViewRenderProcess?.terminate() == true) {
            val died = CompletableDeferred<Unit>()
            rendererDied = died
            dying.clear()
            views.filterNotNullTo(dying)
            withTimeoutOrNull(RENDERER_DEATH_TIMEOUT_MS) { died.await() }
            dying.clear()
            rendererDied = null
        }
        commitDeferred?.cancel()
        for (s in views.indices) replaceView(s)
        publishViews()
        return false
    }

    private fun createWebView(slot: Int) = PlayerWebView(context).apply {
        logDebug("createWebView(): Instantiating slot $slot")
        // What shows behind a page that sets no background, or one only in CSS an older WebView
        // drops: white, as in a browser, until WebPlayer sets it for the slot's asset (see
        // pageBackground). The blank page an empty slot shows sets its own black.
        setBackgroundColor(android.graphics.Color.WHITE)

        // Keys from a remote, a keyboard or CEC would otherwise go into a page: the D-pad moves
        // through its links and Enter follows one. Worse, focus sits in whichever WebView took it
        // first, often the hidden slot, so the page that navigates away is the one being preloaded.
        // Touch still reaches the page on screen. An app with pages that need keys turns this back
        // on in configureWebView.
        isFocusable = false
        isFocusableInTouchMode = false

        // Passes what it doesn't need, and what it only watches, on to the app's own client.
        val client = object : ForwardingWebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                logDebug("${view.slotName()} redirecting to: ${request.url}")
                return super.shouldOverrideUrlLoading(view, request)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                super.onPageCommitVisible(view, url)
                if (!url.startsWith("data:text/html")) {
                    logDebug("onPageCommitVisible(): ${view.slotName()} has successfully painted pixels! -> $url")
                    val slot = slotOf(view)
                    if (slot < 0) return
                    val item = slotItems[slot]
                    // Without document start scripts, this is the earliest the script can run.
                    if (item != null && !documentStartScripts) {
                        if (pageRotation != 0) view.evaluateJavascript(screenRotationScript(pageRotation), null)
                        item.viewport?.let { view.evaluateJavascript(viewportScript(it), null) }
                        val script = item.javaScript
                        if (script != null && originAllowed(url, item.javaScriptOrigins)) {
                            view.evaluateJavascript(script, null)
                        }
                    }
                    painted[slot] = true
                    maybeCommit(slot)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) {
                    val message = "Web Error on ${view.slotName()}: ${error.description}"
                    Log.e(TAG, message)
                    reportMainFrameError(view, message)
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request.isForMainFrame) {
                    val message = "HTTP Error on ${view.slotName()}: ${errorResponse.statusCode}"
                    Log.e(TAG, message)
                    reportMainFrameError(view, message)
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) {
                // An app's client that handles certificate errors decides for itself, and may go on.
                if (handlesSslErrors(target)) return super.onReceivedSslError(view, handler, error)
                // The default cancels the request and nothing else is reported for it, so the page
                // would stay blank with no error for the host.
                handler.cancel()
                val slot = slotOf(view)
                val url = error?.url
                if (slot >= 0 && url != null && (sameAddress(url, loadedUrls[slot]) || sameAddress(url, view.url))) {
                    val message = "SSL Error on ${view.slotName()}: ${sslErrorName(error.primaryError)}"
                    Log.e(TAG, message)
                    reportMainFrameError(view, message)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onRendererGone(view)
                return true
            }
        }
        webViewClient = client

        // Answers JavaScript dialogs without showing them; see [ForwardingWebChromeClient].
        val chrome = ForwardingWebChromeClient()
        webChromeClient = chrome

        // gapless.ready(), for pages shown only once they say so (waitForPageReady).
        val bridge = PageBridge(this)
        addJavascriptInterface(bridge, "gapless")

        CookieManager.getInstance().setAcceptThirdPartyCookies(this, config.allowThirdPartyCookies)

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            mixedContentMode = config.mixedContentMode
            useWideViewPort = true
            loadWithOverviewMode = true
            minimumFontSize = 1
            minimumLogicalFontSize = 1
            if (config.userAgent != null) userAgentString = config.userAgent
        }

        config.configureWebView?.let { configure ->
            try {
                configure(this)
            } catch (e: Exception) {
                Log.e(TAG, "configureWebView failed; using the WebView as the library set it up", e)
            }
            // Paint detection, page scripts, the viewport, readiness and hang recovery all run
            // through these, so the app's function can't take them away. A client of the app's own
            // goes behind the library's, which passes its callbacks on. The same goes for a
            // WebChromeClient, so a page's dialogs stay off the screen.
            val appClient = webViewClient
            if (appClient !== client) {
                client.target = appClient
                webViewClient = client
            }
            val appChrome = webChromeClient
            if (appChrome !== chrome) {
                if (appChrome != null) chrome.target = appChrome
                webChromeClient = chrome
            }
            if (!settings.javaScriptEnabled) {
                Log.w(TAG, "configureWebView turned JavaScript off; the library needs it and turned it back on")
                settings.javaScriptEnabled = true
            }
            addJavascriptInterface(bridge, "gapless")
        }

        loadBlank()
    }

    /**
     * The main frame of the page in [view] failed to load. Which asset that is depends on the slot:
     * the one on screen, or the hidden one that is being preloaded, refreshed or waited on by play().
     */
    private fun reportMainFrameError(view: WebView, message: String) {
        val slot = slotOf(view)
        // A blank slot has no page to fail: this is a late error from one already cleared.
        if (slot < 0 || slotItems[slot] == null) return
        if (slot == renderState.activeSlot) {
            // The page on screen reloaded or navigated itself and that failed.
            refreshJob?.cancel()
            // While play() waits to swap, the host's current asset is already the next page, and
            // that one is about to replace this.
            if (!awaitingSwap) onError?.invoke(message)
        } else {
            commitDeferred?.completeExceptionally(Exception(message))
            val pending = pendingItem
            when {
                // A failed refresh leaves the current page on screen; nothing for the host to act on.
                // The slot held the refresh, not the staged page, which the refresh loop puts back.
                isRefreshing -> Unit
                pending != null -> {
                    pendingItem = null
                    onPreloadError?.invoke(pending.assetId, message)
                }
                // play() of a page that wasn't staged is waiting for it.
                awaitingSwap -> onError?.invoke(message)
                // A page already swapped out and about to be blanked.
                else -> Unit
            }
        }
        view.loadBlank()
    }

    private fun WebView.loadBlank() {
        val slot = slotOf(this)
        if (slot >= 0) {
            loadedUrls[slot] = null
            setSlotItem(slot, null)
        }
        this.loadData(BLANK_PAGE, "text/html", "UTF-8")
    }
}

/** Whether [client] has its own `onReceivedSslError`, and so its own answer to a bad certificate. */
internal fun handlesSslErrors(client: WebViewClient): Boolean = runCatching {
    client.javaClass.getMethod(
        "onReceivedSslError", WebView::class.java, SslErrorHandler::class.java, SslError::class.java,
    ).declaringClass != WebViewClient::class.java
}.getOrDefault(false)

/** Whether two URLs name the same page, leaving out a fragment and a trailing slash. */
internal fun sameAddress(a: String?, b: String?): Boolean {
    if (a == null || b == null) return false
    fun bare(url: String) = url.substringBefore('#').trimEnd('/')
    return bare(a) == bare(b)
}

internal fun sslErrorName(primaryError: Int): String = when (primaryError) {
    SslError.SSL_NOTYETVALID -> "certificate is not valid yet"
    SslError.SSL_EXPIRED -> "certificate has expired"
    SslError.SSL_IDMISMATCH -> "certificate is for another host"
    SslError.SSL_UNTRUSTED -> "certificate authority is not trusted"
    SslError.SSL_DATE_INVALID -> "certificate date is invalid"
    else -> "certificate is invalid"
}

/**
 * Lays the page out [viewport] CSS pixels wide, whatever its own viewport tag says: sets
 * every viewport tag to that width, adds one if there is none, and keeps them so if the page
 * changes them. With wide viewport and overview mode on, WebView then zooms the page to the
 * view's width. The view has the viewport's shape, so the height comes out right too.
 */
internal fun viewportScript(viewport: ContentSize): String {
    val content = "width=${viewport.width.toInt()}"
    return """
        (function () {
          if (window !== window.top) return;
          var content = '$content';
          function apply() {
            var tags = document.querySelectorAll('meta[name="viewport"]');
            if (!tags.length) {
              var tag = document.createElement('meta');
              tag.name = 'viewport';
              (document.head || document.documentElement).appendChild(tag);
              tags = [tag];
            }
            for (var i = 0; i < tags.length; i++) if (tags[i].content !== content) tags[i].content = content;
          }
          apply();
          new MutationObserver(apply).observe(document.documentElement,
              { childList: true, subtree: true, attributes: true, attributeFilter: ['content'] });
        })();
    """.trimIndent()
}

/**
 * Tells a page the screen is turned [degrees] clockwise, as the player shows it.
 *
 * WebView only knows the display, so in a player turned 90 or 270 degrees a page laid out portrait
 * still read a landscape `screen.width` and `screen.height`, `screen.orientation` and
 * `window.orientation`. This swaps the screen's width and height for a quarter turn and moves the
 * orientation on by [degrees]: on a landscape TV, 90 reads `portrait-primary` and 180
 * `landscape-secondary`. Media queries on the device's size can't be changed from a script and
 * still describe the display; `orientation` and the other viewport queries were already right.
 */
internal fun screenRotationScript(degrees: Int): String {
    val turn = ((degrees / 90) % 4 + 4) % 4
    return """
        (function () {
          var turn = $turn;
          if (!turn) return;
          function getter(obj, name) {
            for (var p = obj; p; p = Object.getPrototypeOf(p)) {
              var d = Object.getOwnPropertyDescriptor(p, name);
              if (d && d.get) return function () { return d.get.call(obj); };
            }
            return null;
          }
          function define(obj, name, get) {
            try { Object.defineProperty(obj, name, { get: get, configurable: true, enumerable: true }); } catch (e) {}
          }
          var s = window.screen;
          if (turn % 2) {
            var w = getter(s, 'width'), h = getter(s, 'height');
            var aw = getter(s, 'availWidth'), ah = getter(s, 'availHeight');
            if (w && h) { define(s, 'width', h); define(s, 'height', w); }
            if (aw && ah) { define(s, 'availWidth', ah); define(s, 'availHeight', aw); }
          }
          var types = ['landscape-primary', 'portrait-primary', 'landscape-secondary', 'portrait-secondary'];
          var o = s.orientation, type = o && getter(o, 'type'), angle = o && getter(o, 'angle');
          if (type && angle) {
            define(o, 'type', function () {
              var i = types.indexOf(type());
              return i < 0 ? type() : types[(i + turn) % 4];
            });
            define(o, 'angle', function () { return (angle() + turn * 90) % 360; });
          }
          var wo = typeof window.orientation === 'number' && getter(window, 'orientation');
          if (wo) {
            define(window, 'orientation', function () {
              var a = (wo() + turn * 90) % 360;
              return a > 180 ? a - 360 : a;
            });
          }
        })();
    """.trimIndent()
}
