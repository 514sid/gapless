# Building a signage player with gapless

These pages are for people, and AI agents, building a digital signage player on top of gapless. Working on the library itself? See [docs/development](../development/README.md). The API reference is in [docs/reference](../reference/README.md); this is what we've learned from running the library on real TVs, sticks and boxes about how to use it well. Each page states what was measured and on what, so you can tell a rule from an observation.

- [What gapless does, and what your player does](responsibilities.md): where the line between library and app sits, and why.
- [Choosing a configuration](configuration.md): TextureView or SurfaceView, decoder limits, hard cuts, decoder reuse, with a starting config for each kind of device.
- [Preparing content](content.md): codecs, resolutions, frame rates and file shapes that play well, and what to refuse before it reaches a screen.
- [Reacting to events](events.md): what each event means for a player, and recipes for the decisions the library leaves to you.
- [Running on a device](devices.md): keeping a player alive on an unattended screen: processes, memory, sleep, displays and the device's own quirks.
- [Known traps](traps.md): things that look like library bugs and aren't, or that only show up on some devices.
- [Reporting a problem](reporting-issues.md): what to send with an issue, and a script that gathers a device's details and logs.

[Tested devices](../devices/README.md) has what works on each device we've checked. [Device scenarios](../device-scenarios.md) explains how to check a new one.

## The short version

- Start with the defaults. They are TextureView, seamless cuts on two decoders, and at most one decoder above 1080p.
- Listen to `GaplessEvent`. A `PlaybackError` means skip the asset. A `Recovered` means the library fixed something on its own, and repeated ones on a device are your cue to change its config.
- Encode for the weakest screen you ship to: 1080p, H.264 or HEVC, 30 or 60 fps. Keep 4K for devices you've tested with 4K.
- Encode every clip alike and turn on `reuseDecoder`. Clips then follow each other on one decoder, which gives the cleanest cuts on every device, and turns hard cuts into clean ones on devices that need them.
- For several things on screen at once, use a controller and a `GaplessPlayer` for each, laid out with Compose, and give every player the same `GaplessDecoders` so they share the device's decoders. See [split screen](../split-screen.md).
- Decide memory, device and content policy in your app. The library will play what it's given, and tell you what happened.
- Before shipping on a new device model, run the device scenarios on it.
