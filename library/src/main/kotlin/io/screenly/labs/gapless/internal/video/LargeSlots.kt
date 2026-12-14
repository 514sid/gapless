package io.screenly.labs.gapless.internal.video

import io.screenly.labs.gapless.internal.ContentSize

/**
 * A video engine's two slots as the [guard] it shares with other players sees them: whether each
 * slot's clip is above 1080p, and whether the slot counts as holding a decoder for one. Main thread
 * only.
 */
internal class LargeSlots(private val guard: LargeVideoGuard) {

    // What each slot counts as in the guard.
    private val holders = arrayOf(Any(), Any())

    /** Whether each slot's clip is above 1080p, or null while its size isn't known. */
    private val large = arrayOfNulls<Boolean>(2)

    /** Whether each slot's parked clip waits only to learn its size; see [learn]. */
    private val sizing = BooleanArray(2)

    fun isLarge(slot: Int): Boolean? = large[slot]

    fun isSizing(slot: Int): Boolean = sizing[slot]

    /** A new clip, of [sizeHint] if declared, is in [slot]. */
    fun reset(slot: Int, sizeHint: ContentSize?) {
        large[slot] = LargeVideoGuard.isLarge(sizeHint)
        sizing[slot] = false
    }

    /** [slot] holds no clip. */
    fun forget(slot: Int) {
        large[slot] = null
        sizing[slot] = false
    }

    /** [slot]'s clip has no picture, so it needs no decoder for a large one. */
    fun markNotLarge(slot: Int) {
        large[slot] = false
        sizing[slot] = false
    }

    /** [slot]'s clip waits to learn its size, or no longer does. */
    fun setSizing(slot: Int, value: Boolean) {
        sizing[slot] = value
    }

    /**
     * Whether a clip staged in [slot] behind another must wait without a decoder: it is above
     * 1080p and the guard has no room, or its size is unknown while another large clip holds one.
     */
    fun mustWait(slot: Int): Boolean = when (large[slot]) {
        true -> !guard.hasRoom(holders[slot])
        null -> guard.anyHeldBesides(holders[slot])
        false -> false
    }

    /** Whether the guard has room for [slot] to open a decoder for a large clip. */
    fun hasRoom(slot: Int): Boolean = guard.hasRoom(holders[slot])

    /** Tells the guard whether [slot] holds a decoder, which counts only for a large clip. */
    fun holdsDecoder(slot: Int, holds: Boolean) {
        guard.set(holders[slot], holds && large[slot] == true)
    }

    /**
     * Records that [slot]'s clip is [isLarge], from its tracks. Returns what that settles: null if
     * nothing changed, else whether the clip was waiting only to learn it.
     */
    fun learn(slot: Int, isLarge: Boolean): Boolean? {
        val wasSizing = sizing[slot]
        if (large[slot] == isLarge && !wasSizing) return null
        large[slot] = isLarge
        sizing[slot] = false
        return wasSizing
    }

    fun addListener(listener: () -> Unit) = guard.addListener(listener)

    fun removeListener(listener: () -> Unit) = guard.removeListener(listener)
}
