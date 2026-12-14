package io.screenly.labs.gapless

import androidx.annotation.MainThread
import io.screenly.labs.gapless.internal.video.DecoderBudget
import io.screenly.labs.gapless.internal.video.LargeVideoGuard

/**
 * The video decoders of a device, shared by the [GaplessPlayer]s given the same instance.
 *
 * A device has a fixed number of video decoders, whatever the app's layout. A player that plays
 * video uses up to two: one for the clip on screen and one for the next clip, which is what makes
 * its cuts seamless. Two players of video would use four, and most TV and signage chips have
 * fewer. Without a shared limit each player finds that out by failing, and a clip playing in one
 * player can lose its decoder to a clip another player is staging. Create one instance for the
 * screen and give it to every player on it. A player given none has its own, with the defaults.
 *
 * Both limits can be changed while the players run, on the main thread. A new limit applies from
 * the next clip, without new players.
 *
 * @param maxVideoDecoders The most video decoders the players use at once, or null for no limit.
 * With a limit, the clip on screen in each player always gets a decoder, taking one from a clip
 * that is only staged if none is spare, and a next clip gets one only while one is spare. Without
 * one its cut is a hard cut, decided clip by clip. The limit holds: when every decoder it allows
 * is held by a clip on screen in another player, a video that needs one is not played. That
 * player keeps what it was showing, and a [GaplessEvent.DecoderLimitReached] and a
 * [GaplessEvent.PlaybackError] for the clip say so. Set it to what the device runs reliably at the
 * resolution you play. Set it to the number of players that play video for hard cuts throughout,
 * for a device whose decoders fail or glitch when two run at once.
 * @param maxLargeVideoDecoders The most video decoders the players hold at once for clips larger
 * than 1080p (more than 1920 x 1088 pixels), or null for no limit. Defaults to 1. A 4K decoder
 * takes four times the video memory of a 1080p one, and many TV and signage chips can't hold two:
 * the second decoder opens and never draws, or stops partway, without an error, and the memory may
 * stay taken until the device restarts. Within the limit a large clip is staged with its decoder
 * as usual. Beyond it the cut to it is a hard cut: its decoder opens once the large clip before it
 * has let go of its own. A clip whose size isn't known until its file is read counts as large if
 * it turns out to be. Raise it only on a device tested with that many 4K decoders at once.
 * @throws IllegalArgumentException if a limit is below 1.
 */
public class GaplessDecoders(
    maxVideoDecoders: Int? = null,
    maxLargeVideoDecoders: Int? = 1,
) {
    internal val budget = DecoderBudget(maxVideoDecoders?.also(::checkLimit) ?: DecoderBudget.UNLIMITED)
    internal val largeGuard = LargeVideoGuard(maxLargeVideoDecoders?.also(::checkLimit) ?: LargeVideoGuard.UNLIMITED)

    /** See the constructor. Set on the main thread. */
    public var maxVideoDecoders: Int? = maxVideoDecoders
        @MainThread set(value) {
            value?.let(::checkLimit)
            field = value
            budget.maxVideoDecoders = value ?: DecoderBudget.UNLIMITED
        }

    /** See the constructor. Set on the main thread. */
    public var maxLargeVideoDecoders: Int? = maxLargeVideoDecoders
        @MainThread set(value) {
            value?.let(::checkLimit)
            field = value
            largeGuard.maxLarge = value ?: LargeVideoGuard.UNLIMITED
        }

    private fun checkLimit(limit: Int) {
        require(limit >= 1) { "A decoder limit must be at least 1, was $limit" }
    }
}
