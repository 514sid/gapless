package io.screenly.labs.gapless.internal.video

import androidx.annotation.MainThread

/**
 * How many video decoders the players sharing one [io.screenly.labs.gapless.GaplessDecoders] may
 * use between them; every such player's video engine is given the same instance.
 *
 * A player alone uses up to two decoders: one for the clip on screen and one for the next clip, which
 * is what makes its cuts seamless. Two players would use four, and most TV and signage chips have
 * fewer. Without a budget each player finds that out by failing: a decoder doesn't open, or the clip
 * playing in one player loses its decoder to a clip another player is staging.
 *
 * With a budget:
 * - The clip on screen in each player always gets a decoder. If the others are all in use, it takes
 *   one from a clip that is only staged, in whichever player.
 * - A next clip gets a decoder only while one is spare. Otherwise it is staged without one and its
 *   cut is a hard cut. That is decided clip by clip, so a player goes back to gapless cuts when a
 *   decoder is spare.
 *
 * If more players want to show video than [maxVideoDecoders], a clip that would go over is refused.
 * The limit can change while clips play; it applies from the next decoder asked for. Main thread
 * only.
 */
internal class DecoderBudget(maxVideoDecoders: Int) {

    var maxVideoDecoders: Int = maxVideoDecoders
        set(value) {
            require(value >= 1) { "maxVideoDecoders must be at least 1, was $value" }
            field = value
        }

    init {
        require(maxVideoDecoders >= 1) { "maxVideoDecoders must be at least 1, was $maxVideoDecoders" }
    }

    companion object {
        /** No limit: every clip gets a decoder. */
        const val UNLIMITED = Int.MAX_VALUE
    }

    /** One decoder held by a clip. [onRevoke] takes it back from a staged clip. */
    class Lease(var playing: Boolean, val onRevoke: () -> Unit)

    private val leases = mutableListOf<Lease>()

    /** Decoders in use right now. */
    val inUse: Int get() = leases.size

    /** Whether a clip that is about to play can have a decoder without going over the budget. */
    fun hasRoomToPlay(): Boolean = leases.size < maxVideoDecoders || leases.any { !it.playing }

    /**
     * Asks for a decoder. For a clip that is [playing], or about to with nothing else on screen in
     * its player, this succeeds, taking a staged clip's decoder if none is spare; when every
     * decoder is held by a clip on screen it returns null. For a staged clip it returns null when
     * none is spare. [onRevoke] is called if the decoder is taken back while the clip is still
     * staged; the lease is already released by then.
     */
    @MainThread
    fun acquire(playing: Boolean, onRevoke: () -> Unit): Lease? {
        if (leases.size >= maxVideoDecoders) {
            if (!playing) return null
            // The most recently staged clip is the furthest from its cut.
            val staged = leases.lastOrNull { !it.playing }
            if (staged != null) {
                leases.remove(staged)
                staged.onRevoke()
            } else {
                return null
            }
        }
        return Lease(playing, onRevoke).also { leases += it }
    }

    /** The staged clip holding [lease] is now the one on screen, so its decoder can't be taken. */
    @MainThread
    fun promote(lease: Lease) {
        lease.playing = true
    }

    @MainThread
    fun release(lease: Lease) {
        leases.remove(lease)
    }
}
