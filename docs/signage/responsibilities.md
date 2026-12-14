# What gapless does, and what your player does

Gapless is infrastructure for a signage player, not the player. It makes sure that what it's asked to play actually plays, as close to on time as the device allows, and it tells the app what happened. Everything about what to play, when, and at what cost is the app's.

That line decides where new behaviour belongs. If a choice depends on the content, the customer or the device fleet, it goes in the app. If the app couldn't do it without reaching inside the player, it goes in the library.

## The library

- **Playing an asset.** It plays a video, image or page in a player, at a placement, and cuts between them. A seamless cut needs a second decoder, and the next asset is staged on it while the current one plays.
- **Keeping it playing.** It retries network errors, failed decoders and stalls. It rebuilds a player that fails, reconnects a live stream that stops sending, and replaces a web renderer that crashes or hangs.
- **Refusing what can't play.** A clip no decoder declares it can handle fails at once with a reason, instead of playing a black screen.
- **Protecting the device.** By default it opens at most one decoder above 1080p, and it doesn't try clips beyond what a decoder declares. Both are opt-outs.
- **Reporting.** `Started`, `Ended`, `Completed`, `PlaybackError`, `PreloadError`, `PreloadMissed`, `DecoderLimitReached` and `Recovered` report every outcome and every fault the library worked around.
- **Mechanism the app can't reach.** For example, an RTSP stream whose audio Media3 can't read plays without its audio.

## The app

- **The schedule.** What plays next, for how long, shuffling, dayparting, and when to call `prepareNext()` and `play()`. The library never moves on by itself.
- **The layout.** How many players a screen has, where each sits, and when the layout changes. Each player has its own controller, and the app changes a layout by cutting each one at the same time; see [changing the whole layout](../reference/players.md#changing-the-whole-layout).
- **Device policy.** Whether a device gets hard cuts (a decoder limit of one per player of video, set on the shared `GaplessDecoders`), `surfaceView` or `reuseDecoder`, and remembering that per device. `Recovered` events are the evidence.
- **Memory policy.** What to give up when memory runs low. See [events](events.md#low-memory).
- **Content policy.** Which files to accept, which to transcode, and what to do with one that fails. A sound-only file plays if you give it to the library, and filtering it out is your call.
- **Page policy.** The user agent, cookies and scripts a page gets.
- **The device.** Starting on boot, staying in front, the display mode, the screen's power, a watchdog. See [devices](devices.md).
- **Carrying on after a restart.** The library keeps nothing on disk. To resume a long clip where it was, save `videoPositionMs()` every few seconds and start the clip with `startPositionMs`; to put it where the time of day says, give it a `timeline`. See [resuming a long clip after a restart](../reference/failures.md#resuming-a-long-clip-after-a-restart).
- **The look of everything around the content.** Overlays, tickers, song information.

## Why

A rule inside the library applies to every customer and every device, and the library knows less than the app does. When the library guessed that a device was low on memory, it guessed wrong on a TV that plays fine with a few hundred megabytes free. When it learned that a device needed hard cuts, it forgot on the next restart, and the app never heard about it. The app knows the fleet, the content and what a degraded screen costs, and it can remember. So the library reports and the app decides.
