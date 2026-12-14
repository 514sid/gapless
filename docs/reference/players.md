# Several players

A `GaplessPlayer` shows one asset at a time. For several things on screen at once, such as a video with a
ticker under it, use a controller and a player for each, laid out with Compose:

```kotlin
val decoders = remember { GaplessDecoders(maxVideoDecoders = 3) }

Column(Modifier.fillMaxSize()) {
    GaplessPlayer(promoController, Modifier.weight(4f).fillMaxWidth(), decoders = decoders)
    GaplessPlayer(tickerController, Modifier.weight(1f).fillMaxWidth(), decoders = decoders)
}
```

Each controller has its own schedule, events and state, so nothing needs to say which part of the screen an
event belongs to. Give every player on the screen the same [`GaplessDecoders`](#sharing-video-decoders):
the decoders are the device's, not the player's.

Players can also be stacked, and then a later one in the composition is drawn over an earlier one. Each
asset's `placement` is the part of its player it fills, in fractions of the player's width and height, and
nothing is drawn outside it, so a stacked player shows only its asset's placement and the player beneath
shows everywhere else. That is how a clock goes in a corner of a full-screen video, or a strip over its
bottom:

```kotlin
Box(Modifier.fillMaxSize()) {
    GaplessPlayer(videoController, Modifier.fillMaxSize(), decoders = decoders)
    GaplessPlayer(overlayController, Modifier.fillMaxSize(), decoders = decoders)   // drawn over it
}
overlayController.play(GaplessAsset.Web(id = "clock", uri = clockUrl, placement = GaplessPlacement(x = 0.75f, width = 0.25f, height = 0.2f)))
```

Each asset has its own placement, so the layout inside a player isn't fixed either: the next asset can sit
somewhere else or fill the player, and the cut to it is still one frame. An asset with a transparent
`backgroundColor` lets what is beneath show where it draws nothing, a web page included.

With a `rotation`, give each player the same one. Placements turn with the content, so they are always as
the viewer sees them.

[docs/split-screen.md](../split-screen.md) is a guide to building a screen this way: a schedule for each
player, switching layouts, and what to set when more than one player plays video.

## Changing the whole layout

Changing several players at once is the app's job. A few seconds before the change is due, for each
player whose asset changes:

1. Call `prepareNext(asset)` to stage it.
2. Wait for its `GaplessEvent.Ready`, but no later than the change is due.
3. Call [`play(asset, startAtMs = cutAt)`](controller.md) with the same `cutAt` on every player.

At `cutAt`, call `stop()` on any player with nothing in the new layout, and leave alone a player whose asset
is already on screen.

```kotlin
controller.prepareNext(asset)
withTimeoutOrNull(cutAt - System.currentTimeMillis()) {
    controller.events.first { it is GaplessEvent.Ready && it.asset == asset }
}
controller.play(asset, startAtMs = cutAt)
```

Start waiting for `Ready` before calling `prepareNext` when the players are staged together, so an asset
that is ready at once isn't missed. A controller holds a timed cut until its start time, so the players
change together, each as close to that time as its cut allows, and each cut's `Started` says how late it
reached the screen (`cutLatencyMs`). An asset that isn't ready by then cuts as soon as it is. On screens
synced to a shared clock, the same steps with times on that clock change the layout on every screen at once.

What counts as unchanged is the app's choice; leave alone a player whose asset is the same as the one it
shows, and it keeps playing. Calling `play` with the asset already on screen loads it again and cuts to it.
Assets are compared by value, except a `Content`'s composable (see [`GaplessAsset`](assets.md)). An asset
with anything changed, its `placement` included, is a new item: it is loaded at its new place and cut to, so a
video starts from the beginning and a page is loaded again. To restart an asset that hasn't changed, a page to
load afresh say, give it a new `id`.

## Sharing video decoders

A player that plays video uses up to two decoders: one for the clip on screen and one for the next clip,
which is what makes its cuts seamless. Two players of video would use four, and most TV and signage chips
have fewer. Left alone, each player finds that out by failing, and the clip playing in one player can lose its
decoder to a clip another player is staging.

`GaplessDecoders(maxVideoDecoders = 3)`, given to every player on the screen, is a count they share:

- The clip on screen in each player always gets a decoder. If the others are all in use, it takes one from
  a clip that is only staged, in whichever player.
- A next clip gets a decoder only while one is spare. Otherwise its cut is a hard cut: the outgoing clip
  holds its last frame while the new clip's decoder opens. `prepareNext()` still opens that clip's file or
  stream ahead of time, so the decoder is all that is left to open. That is decided clip by clip, so a player
  goes back to seamless cuts when a decoder is spare again, for example while the other player shows an image
  or a web page.

With two players of video, 2 means hard cuts in both whenever both show video, 3 lets one player at a time
cut seamlessly, and 4 is the same as no limit. Pick what the device runs reliably at the resolution you play.
`MediaCodecInfo.CodecCapabilities.getMaxSupportedInstances()` is a starting point, though many devices
report more than they manage. A player that only ever shows images, pages or app content opens no decoder.

The limit holds. A video that would need a decoder past it is not played: the player keeps showing what it
had, and the clip gets `GaplessEvent.DecoderLimitReached` followed by `PlaybackError`, so a schedule moves
on as it does after any failed clip. The player that already has the decoder is unaffected and goes on
cutting between its own clips. A clip that is only staged still gives its decoder up to another player's
first clip, so nothing is refused while a decoder is merely being held for a next clip. Set the limit to the
number of players that play video for hard cuts throughout.

Both limits can be changed while playing, on the main thread, and a new limit applies to the running
players from the next clip:

```kotlin
decoders.maxVideoDecoders = 1   // hard cuts from now on
```

`maxLargeVideoDecoders`, 1 by default, is the same for clips larger than 1080p, which take four times the
video memory. Many TV and signage chips can't hold two 4K decoders: the second opens and never draws, or
stops partway, without an error. Within the limit a large clip is staged as usual; beyond it the cut to it is
a hard cut. Raise it only on a device tested with that many 4K decoders at once.

The decoder limit helps a single player too, on a device that opens two decoders but can't keep both
running at the size you play. A Fire TV Stick 4K reports five 4K decoders, yet with one 4K clip playing and
the next 4K clip staged, playback stalled for seconds at a time and the device ran short of memory. A 4K
clip staged behind a Full HD one, or the other way round, was fine. Two ways around it:

- `maxVideoDecoders = 1` makes every video cut a hard cut.
- Leave the limit alone and don't call `prepareNext()` for a 4K clip while another 4K clip plays. `play()`
  then loads it at the cut, and the other cuts in the playlist are unaffected.

A player given no `GaplessDecoders` has its own, with no limit on decoders and one large decoder.

## Reusing one decoder

By default the next clip plays on a second decoder, staged on its first frame while the clip on screen
plays. On a slow TV that second decoder costs the clip on screen frames while it starts, and the cut
itself drops a frame or two on TextureViews. `GaplessVideoConfig(reuseDecoder = true)` instead queues a
video file behind the one on screen in the same player, so it plays on the same decoder.

When the next clip is prepared, gapless reads its formats without opening a decoder. It's queued only if it
matches the clip on screen: the same codec, profile, colour, size and frame rate, and, unless muted, the
same audio codec, sample rate and channels. Any other clip is staged on its own decoder as usual, because
playing it on the same one would make the decoder reopen at the cut, holding the last frame for 200 to
300 ms. So the setting is safe for any playlist, and it pays off in a playlist encoded alike, for example
H.264 High at 1920x1080 and 30 fps with AAC at 48 kHz for every clip. A keyframe every second or two also
keeps seeks and late starts in synced playback cheap.

Measured on TextureViews, two H.264 1080p30 clips in turn, frames lost per clip:

| Device | Default | `reuseDecoder` |
| --- | --- | --- |
| TCL TV (MediaTek, Android 14) | 4.3 | 1.8 |
| Xiaomi TV Stick 4K (Amlogic, Android 11) | 1.0 | 0 |

With `reuseDecoder` the picture held for one frame at each of those cuts, and the new clip began at its first
frame.

A `play()` that comes well before the clip on screen ends, from a button, a sensor or a message, cuts by a
seek on the same decoder. The decoder has to start on the new clip from its first keyframe, so the last
frame holds a little longer than with a second decoder, and the new clip waits on its first frame until it's
shown. A `play()` within the last half second waits for the end and plays on. Triggered cuts with two
H.264 1080p30 clips, on TextureViews:

| Device | Freeze, default | Freeze, `reuseDecoder` |
| --- | --- | --- |
| TCL TV (MediaTek, Android 14) | 54 to 105 ms | 41 to 82 ms |
| Xiaomi TV Stick 4K (Amlogic, Android 11) | 26 to 64 ms | 85 to 134 ms |

For a screen driven mostly by triggers, the default mode cuts sooner and as cleanly; `reuseDecoder` suits
scheduled playlists, where the next clip starts as the last one ends.

Streams (HLS, DASH, RTSP), clips with other request headers, a change between sound and muted, and a clip
prepared after the one on screen ended take the usual way. Images and pages between videos are unaffected.

## Video beside a web page

Video is drawn through a `TextureView`, in the same window as everything else. Each video frame redraws
that window, pages included, and the device's GPU scales every frame. That has two costs on TV-class
hardware:

- A busy page beside a video can make the video stutter. On the test TV, about one video frame in four
  arrived late next to a page that animates every frame.
- Video larger than the GPU handles comfortably drops frames. On a Fire TV Stick 4K, a 4K clip through a
  `TextureView` showed between a quarter and two thirds of its frames, and almost none beside an animated
  page.

`GaplessVideoConfig(surfaceView = true)` draws video on a `SurfaceView`, which the system composites by
itself, on most TV chips straight from the decoder to a hardware video plane. On the test TV that brought
late frames beside the page down to about one in forty, and on the stick the same 4K clip played at its
full 30 frames a second. Each player then has one `SurfaceView` that its two ExoPlayers take turns on:
the next clip is prepared with no surface and takes it over at the cut.

It is off by default because it trades some things away, and how much depends on the device:

- At a cut from one video to the next, the incoming decoder takes the surface, and some decoders have to
  start over after that. The test TV's does, and its cuts hold the outgoing clip's last frame about 0.25 s
  longer than with `TextureView`. The stick's doesn't, and its cuts take the same time in both modes.
- A layout change that gives the video a different size can show the new clip at the old size for about
  half a second, while the surface is resized.
- It applies only while `rotation` is `Deg0`; a rotated player keeps using `TextureView`.
- Video sits beneath every view in the window, whichever player it is in, so two players of video on
  `SurfaceView`s must not overlap, and a page or image can be laid over a video but not the other way round.
- On a Fire TV Stick 4K every clip leaks 1 to 2 MB of video memory that only a reboot returns ([androidx/media#3634](https://github.com/androidx/media/issues/3634)).
  Keep `TextureView` there.
- The picture isn't in screenshots taken from inside the app (`PixelCopy` of the window, or drawing the view
  to a bitmap): the video is black there. An app that captures its screen for proof of play or monitoring
  needs `TextureView`, or a system screenshot (`adb shell screencap`, `MediaProjection`).

The other way round, a `TextureView` is drawn by the app at the size of its window. Many 4K TV boxes run their
interface at 1080p and scale it up, so a 4K clip on a `TextureView` reaches the screen at 1080p. Only a
`SurfaceView` can show it at 4K there.

A player is given the surface only once its decoder exists. On some TV chips a decoder that is created on
the `SurfaceView` itself is wired to the chip's hardware video plane, and the chip blanks that plane when
the decoder lets go of the surface at the next cut. On the test TV that was a black blink at every second
video cut. A decoder that gets the surface after it is created draws like any other surface, and the cuts
are clean. [docs/surfaceview-cuts.md](../surfaceview-cuts.md) has the measurements behind this and the ideas
not yet tried for making these cuts faster.

Turn it on for 4K video on a device that can't scale it through the GPU, or for a player that plays only
videos next to a busy page, and when the device's cuts look right with it.
