package io.screenly.labs.gapless.internal.web

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PageBackgroundTest {
    @Test
    fun `a page shows on white behind any opaque or part-transparent asset background`() {
        assertEquals(Color.WHITE, pageBackground(Color.BLACK))
        assertEquals(Color.WHITE, pageBackground(Color.argb(128, 0, 0, 0)))
    }

    @Test
    fun `a fully transparent asset background makes the page see-through`() {
        assertEquals(Color.TRANSPARENT, pageBackground(Color.TRANSPARENT))
        assertEquals(Color.TRANSPARENT, pageBackground(Color.argb(0, 255, 255, 255)))
    }
}
