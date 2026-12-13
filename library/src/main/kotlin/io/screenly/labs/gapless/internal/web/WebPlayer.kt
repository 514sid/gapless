package io.screenly.labs.gapless.internal.web

import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.fittedByScaling
import io.screenly.labs.gapless.internal.placed

/**
 * The two web slots. A slot is null until its WebView is first needed, and stays null if WebView
 * is unavailable on the device; a slot whose renderer crashed gets a fresh WebView.
 */
internal data class WebPlayerState(
    val webViewA: WebView? = null,
    val webViewB: WebView? = null,
    val activeSlot: Int = 0,
    val layoutA: WebLayout = WebLayout(),
    val layoutB: WebLayout = WebLayout(),
)

/** How a slot's page is sized: at [viewport] CSS pixels, fitted to the player; or at its size. */
internal data class WebLayout(
    val viewport: ContentSize? = null,
    val framing: Framing = Framing(),
)

@Composable
internal fun WebPlayer(
    state: WebPlayerState,
    modifier: Modifier = Modifier
) {
    // No background of its own: each slot paints its page's colour inside its placement, and
    // the rest stays see-through for the layers below.
    Box(modifier = modifier) {
        WebSlot(view = state.webViewA, layout = state.layoutA, isActive = state.activeSlot == 0)
        WebSlot(view = state.webViewB, layout = state.layoutB, isActive = state.activeSlot == 1)
    }
}

@Composable
private fun WebSlot(view: WebView?, layout: WebLayout, isActive: Boolean) {
    if (view == null) return
    // Keyed on the instance: AndroidView only runs its factory once, so a replacement WebView
    // needs a new node to be attached at all.
    key(view) {
        Box(
            modifier = Modifier
                .zIndex(if (isActive) 1f else 0f)
                .placed(layout.framing.placement)
                // The hidden slot is see-through, so it isn't drawn at all. Drawn under the page on
                // screen it would cost a second WebView composite on every frame, which on a TV chip
                // makes video in another layer stutter, and placed elsewhere it would cover the
                // layers below. Its page still loads and renders, ready for its cut.
                .graphicsLayer { alpha = if (isActive) 1f else 0f }
                .background(Color(layout.framing.backgroundColor))
                .clipToBounds()
        ) {
            AndroidView(
            factory = {
                view.apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            modifier = Modifier.fittedByScaling(layout.viewport, layout.framing.fit),
            // Set on every slot change: one WebView plays many pages, see-through or not.
            update = { it.setBackgroundColor(pageBackground(layout.framing.backgroundColor)) },
            )
        }
    }
}

/**
 * What shows behind a page that sets no background of its own. White, as in a browser, unless the
 * asset's background is fully transparent: then the page is see-through too, and the layers below
 * show wherever it draws nothing.
 */
internal fun pageBackground(assetBackground: Int): Int =
    if (android.graphics.Color.alpha(assetBackground) == 0) android.graphics.Color.TRANSPARENT
    else android.graphics.Color.WHITE
