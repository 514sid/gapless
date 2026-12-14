# Principles

## Infrastructure, not a player

Gapless is what signage players are built on. It plays what it's given, as close to on time as the device allows, keeps it playing through faults, and reports what happened. It doesn't decide what to play, when, or what a fault should cost. [Responsibilities](../signage/responsibilities.md) has the line in detail, from the app's side.

When a change adds behaviour, ask whether it depends on the content, the customer or the device fleet. If it does, it belongs in the app, and the library's job is to give the app what it needs to decide: an event, a field on an event, or an option.

Things that were tried in the library and moved out:

- Switching a device to hard cuts after repeated decoder losses. The library forgot on restart and the app never heard. Now it's reported as `Recovered`, and the app lowers `maxVideoDecoders` on its `GaplessDecoders`.
- Switching a player to hard cuts for good after one staged decoder failed to open or drew nothing. One failure, sometimes from a bug of the library's own, settled the player's cuts until it was rebuilt. Now only that clip gets a hard cut, and the app decides about the rest.
- Staging without a decoder when memory looked low. The library's guess was wrong on a TV that plays fine with little free memory. Now the [player reference](../reference/player.md) shows apps how to react to `onTrimMemory`.
- Layers: several assets on screen at once inside one player, with layout changes made in one call. Which players a layout needs, where they go and when they change are the app's choices, and Compose already lays them out. Now each part of the screen is its own controller and player, and the app coordinates them. The one piece they share is `GaplessDecoders`, because decoders belong to the device, not to any one player.
- A desktop user agent for pages. That's a choice per site, so the default is the WebView's own.

Things that stay in, because the app couldn't do them without reaching inside the player:

- Retrying network and decoder faults, restarting stalls, replacing crashed or hung renderers.
- Falling back to a hard cut when a second decoder won't open, since the clip can't play any other way. It's reported.
- Refusing a clip no decoder declares, instead of playing black.
- Working around Media3 bugs, such as RTSP audio it can't read.

## Safe by default, opt out on purpose

A default should never be the thing that breaks a device. `maxLargeVideoDecoders = 1` and `playBeyondDecoderCapabilities = false` exist because the opposite left decoders broken until a reboot. An option that trades safety for quality is off by default and says what it risks.

## Report everything the library does on its own

If the library works around a fault, the app should be able to see it. A silent recovery hides a device that is about to fail for good. `Recovered` carries the cause, the attempt and whether a second decoder was open, so an app can tell a flaky network from a chip that can't run two decoders.

## Measure on devices

Playback bugs live in the gap between what a decoder declares and what it does, and between when a frame is released and when it's seen. Neither shows up in a unit test. A change to playback isn't done until it has run on a device, and the numbers it changes are compared with a run before it. See [testing](testing.md).

## Keep the public API small

`explicitApi()` is on, so everything public is declared public on purpose. Internal parts live under `internal/`. An experimental API needs `@OptIn(ExperimentalGaplessApi::class)` until it has settled; synced playback is one. The diagnostics hooks need `@OptIn(GaplessDiagnosticsApi::class)` because they expose the engine's inner timings.
