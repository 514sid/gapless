# Synced playback (experimental)

Several devices can show the same content in step, for a video wall or screens side by side. This
API is experimental: it works and is tested, but it may change in any release, so using it needs
an explicit opt-in with `@OptIn(ExperimentalGaplessApi::class)`. Everything else in the library
works the same without it.

The host supplies two things: a clock all devices agree on, and a schedule worked out from it.
Give the clock to the controller and play each asset at its slot's start time:

```kotlin
@OptIn(ExperimentalGaplessApi::class)
val manager = GaplessController(lifecycleScope, clock = GaplessClock { sharedClock.nowMs() })

// At each slot boundary on the shared clock:
manager.play(next, startAtMs = slotStart)
```

An asset of any kind whose start time is still ahead waits for it, so call `play` a few hundred
milliseconds early, and stage the asset with `prepareNext` before then so the cut is seamless. A
`start`, `play` or `stop` called meanwhile replaces it. An image, a page or another asset that
isn't a video is cut slightly before its start time, by as long as the layer's recent staged cuts
to such assets took to reach the screen, so it appears on time rather than a frame late. A video
is cut at its start time, and then kept on that timeline while it plays:

- A clip that started late plays up to 5% faster until it has caught up, over about two seconds.
- A clip that drifts from the shared clock is sped up or slowed down by a fraction of a percent.
- A clip off by half a second or more seeks, at most once every five seconds. A seek briefly
  freezes the picture.
- A speed-up never asks the decoder for more than 60 frames a second, so a 60 fps clip is only
  ever slowed down; a clip that stalls while sped up goes back to normal speed for the rest of it.

Images and web pages only need the cut on time. Clips played without a start time, and every
clip on a controller without a clock, play exactly as before.

## Layout changes at a time

`play(assets, startAtMs)` changes the whole screen at a time on the shared clock, so screens that
switch layouts do it together rather than each as soon as its own assets have loaded:

```kotlin
manager.prepareNext(nextLayout)                       // a few seconds ahead
manager.play(nextLayout, startAtMs = slotStart)       // a few hundred ms ahead
```

Nothing is cut before the start time. At it, every layer is cut together, and a video is kept on
that timeline. Layers left out of the list are cleared at the start time, and an asset already on
screen, unchanged, keeps playing. An asset that isn't ready by then is waited for, up to
`readyTimeoutMs` from the call. A `play`, `start` or `stop` of a layer's own in the meantime
replaces that layer's part of the change.

## Asking for an image or page early

A cut reaches the screen a little after it's made. Each `Started` says how long that took in
`cutLatencyMs`, measured from the cut to the asset on screen, or null if the player never confirmed
it. A video doesn't need to be asked for early, because its timeline catches it up. For an image or
page to appear on time, keep a running figure of the latency and ask for it that much earlier:

```kotlin
var stillLeadMs = 0L
controller.events.collect { event ->
    if (event is GaplessEvent.Started && event.asset !is GaplessAsset.Video) {
        event.cutLatencyMs?.takeIf { it <= 500 }?.let { stillLeadMs = (stillLeadMs * 2 + it) / 3 }
    }
}
// for each slot
val lead = if (next is GaplessAsset.Video) 0L else stillLeadMs
controller.play(next, startAtMs = slotStart - lead)
```

The sample app's `SyncedRunner` does this. A timed layout change cuts every layer at the one start
time it's given.

## A video's own timeline

A start time given to `play` belongs to that cut. A video can instead carry its own, which keeps
it to the shared clock wherever it plays: through `play`, `start` or a layout's `play(list)`,
where no start time can be given:

```kotlin
val wall = GaplessAsset.Video(
    id = "wall-loop",
    uri = "file:///sdcard/wall.mp4",
    durationMs = 30_000,
    timeline = GaplessTimeline(startAtMs = scheduleStart, loop = true),
)
manager.play(listOf(wall, ticker))   // the wall stays on the shared clock; the ticker plays freely
```

At any moment such a clip should be at the time since `startAtMs`, and with `loop` that time
modulo its length, so every screen shows the same frame however long ago it started. A screen
that joins late, after a restart or a lost connection, prepares the clip at that position
instead of from its beginning. Give `durationMs` with `loop`, so the position can be worked out
before the clip's own length is known. A looping clip repeats in its own player and isn't queued
with `reuseDecoder`.

The timeline isn't part of what makes two assets the same: a layout that states a kept clip's
timeline again keeps the clip on screen and takes the new timeline. A start time given to `play`
doesn't replace a video's own timeline. `GaplessTimeline` is experimental like the rest of synced
playback, but carries no opt-in marker.

Screens in step should use the same video path and the same hardware. On two TCL TVs of one
model, video was 4 ms apart at the median on TextureView, and looser on SurfaceView; with one on
each path the SurfaceView screen's reported timing ran 25 to 45 ms behind.

The library doesn't synchronize clocks or carry the schedule between devices. The sample app
has a complete example over UDP on the LAN, with a script that measures how far apart two
devices are: see `samples/README.md`. On two identical TVs it kept the pictures within one frame
(33 ms) of each other, with a median gap of about 5 ms. Muted playback was tested; with audio on,
its start-up delay differs between devices and isn't compensated yet.
