package io.screenly.labs.gapless.internal.video

import androidx.annotation.MainThread
import io.screenly.labs.gapless.internal.ContentSize

/**
 * How many video decoders the players sharing a [io.screenly.labs.gapless.GaplessDecoders] may
 * hold at once for clips larger than 1080p; every one of their video engines is given the same
 * instance.
 *
 * A 4K decoder takes four times the video memory of a 1080p one, and on TV chips that memory is a
 * fixed pool, often too small for two. When it runs out the decoder doesn't fail: it opens and
 * never draws, or stops partway, and the memory it held may stay taken until the device restarts.
 * So a large clip is staged with a decoder only while fewer than [maxLarge] large clips hold one.
 * Otherwise its cut is a hard cut, made once the large clip before it has let go of its decoder.
 * Clips on screen always get their decoder: the guard only holds back clips that are staged.
 *
 * Holders are the engine slots that hold a decoder for a large clip. Main thread only.
 */
internal class LargeVideoGuard(maxLarge: Int) {

    /** The limit; [UNLIMITED] holds nothing back. It can change while clips play. */
    var maxLarge: Int = maxLarge
        set(value) {
            require(value >= 1) { "maxLarge must be at least 1, was $value" }
            field = value
        }

    init {
        require(maxLarge >= 1) { "maxLarge must be at least 1, was $maxLarge" }
    }

    private val limited: Boolean get() = maxLarge != UNLIMITED

    private val holders = mutableSetOf<Any>()
    private val listeners = mutableListOf<() -> Unit>()

    /** Whether [holder] may open a decoder for a large clip, counting only the others. */
    @MainThread
    fun hasRoom(holder: Any): Boolean = !limited || holders.count { it !== holder } < maxLarge

    /** Whether a holder other than those in [except] holds a decoder for a large clip. */
    @MainThread
    fun anyHeldBesides(except: Collection<Any>): Boolean = limited && holders.any { h -> except.none { it === h } }

    /** [holder] holds a decoder for a large clip, or no longer does. Others are told of a new one. */
    @MainThread
    fun set(holder: Any, large: Boolean) {
        val changed = if (large) holders.add(holder) else holders.remove(holder)
        if (changed && large) listeners.toList().forEach { it() }
    }

    /** [listener] is called when a holder takes a decoder for a large clip. */
    @MainThread
    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    @MainThread
    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    companion object {
        /** No limit. */
        const val UNLIMITED = Int.MAX_VALUE

        /** A clip with more pixels than this, 1920 x 1088, counts as large. */
        const val LARGE_PIXELS = 1920 * 1088

        /** True for a clip above 1080p, false for one at or below it, null when the size is unknown. */
        fun isLarge(size: ContentSize?): Boolean? =
            size?.let { it.width * it.height > LARGE_PIXELS }
    }
}
