# Layers

One `GaplessPlayer` and one `GaplessController` cover the whole screen. Each asset says where it goes:

```kotlin
val main = GaplessPlacement(x = 0f, y = 0f, width = 1f, height = 0.8f)
val strip = GaplessPlacement(x = 0f, y = 0.8f, width = 1f, height = 0.2f)

controller.start(GaplessAsset.Video(id = "promo", uri = promoUri, placement = main))
controller.start(GaplessAsset.Web(id = "ticker", uri = tickerUrl, placement = strip, layer = 1))
```

`placement` is the part of the player the asset fills, in fractions of its width and height. The default is
the whole player. `fit` and `backgroundColor` apply inside the placement, and nothing is drawn outside it.
Each asset has its own, so the layout isn't fixed: the next asset can sit somewhere else or be full screen,
and the cut to it is still one frame.

`layer` is what lets two assets show together. A layer shows one asset at a time and has its own next asset,
so `prepareNext` and `play` act on the layer of the asset they are given and leave the other layers playing.
Higher layers are drawn over lower ones. Run one schedule per layer, all on the same controller:

- `events` reports every layer; `event.asset.layer` says which.
- `currentState(layer)` is what a layer is playing, and `stop(layer)` clears one layer. `stop()` clears all.
- With a `rotation`, placements turn with the content, so they are always as the viewer sees them.

A layer costs nothing until it is used, and a layer that never plays video never creates video players.

[docs/regions.md](../regions.md) is a guide to building a screen out of layers this way: a schedule
for each layer, switching layouts, and what to set when more than one layer plays video.

## Changing the whole layout

Give `prepareNext` and `play` a list, one asset per layer, to change every layer in one cut:

```kotlin
val next = listOf(
    GaplessAsset.Video(id = "trailer", uri = trailerUri),                                 // full screen
    GaplessAsset.Web(id = "ticker", uri = tickerUrl, placement = strip, layer = 1),
)
controller.prepareNext(next)
// ...when it's time
controller.play(next)
```

`play(list)` describes the whole screen:

- Every new asset is loaded behind what is showing, and the layers cut together once all of them can be
  shown. After `readyTimeoutMs` they cut with what is ready, and a late one is reported with `PreloadMissed`.
- A layer with no asset in the list is cleared at the cut.
- An asset that is the same as the one on screen in its layer keeps playing (see
  [`GaplessAsset`](assets.md) for what counts as the same).
- An asset with anything changed, its `placement` included, is a new item: it is loaded at its new place
  and cut to, so a video starts from the beginning and a page is loaded again. To restart an asset that
  hasn't changed, a page to load afresh say, bump its `revision`.
- An asset that fails to load is reported with `PreloadError` and its layer is left empty.

`play(asset)` changes one layer and `play(list)` changes the layout; mix them freely.

## Sharing video decoders

Each layer that plays video uses up to two decoders: one for the clip on screen and one for the next clip,
which is what makes its cuts seamless. Two layers of video would use four, and most TV and signage chips
have fewer. Left alone, each layer finds that out by failing, and the clip playing in one layer can lose its
decoder to a clip another layer is staging.

`GaplessVideoConfig(maxVideoDecoders = 3)` gives the player a count to share between its layers:

- The clip on screen in each layer always gets a decoder. If the others are all in use, it takes one from
  a clip that is only staged, in whichever layer.
- A next clip gets a decoder only while one is spare. Otherwise its cut is a hard cut: the outgoing clip
  holds its last frame while the new clip's decoder opens. `prepareNext()` still opens that clip's file or
  stream ahead of time, so the decoder is all that is left to open. That is decided clip by clip, so a layer goes
  back to seamless cuts when a decoder is spare again, for example while the other layer shows an image or
  a web page.

With two layers of video, 2 means hard cuts in both whenever both show video, 3 lets one layer at a time cut
seamlessly, and 4 is the same as no limit. Pick what the device runs reliably at the resolution you play.
`MediaCodecInfo.CodecCapabilities.getMaxSupportedInstances()` is a starting point, though many devices
report more than they manage.

The limit counts decoders for next clips. It doesn't by itself stop more layers showing video than it
allows: with `maxVideoDecoders = 1` and two layers of video, both clips on screen get a decoder, one over
the limit, and the device decides what happens. Each clip that goes over is reported with
`GaplessEvent.DecoderLimitReached`.

`rejectOverDecoderLimit = true` makes the limit firm. A video that would need a decoder past it is not
played: the layer keeps showing what it had, and the clip gets `DecoderLimitReached` with `rejected` set,
followed by `PlaybackError`, so a schedule moves on as it does after any failed clip. The layer that
already has the decoder is unaffected and goes on cutting between its own clips. A clip that is only
staged still gives its decoder up to a layer's first clip, so nothing is refused while a decoder is merely
being held for a next clip. Use it when a device really can't run more decoders than the limit, where going
over means a failed or frozen video instead of a slow one.

The same limit helps a single layer on a device that opens two decoders but can't keep both running at the
size you play. A Fire TV Stick 4K reports five 4K decoders, yet with one 4K clip playing and the next 4K
clip staged, playback stalled for seconds at a time and the device ran short of memory. A 4K clip staged
behind a Full HD one, or the other way round, was fine. Two ways around it:

- `maxVideoDecoders = 1` makes every video cut a hard cut.
- Leave the limit alone and don't call `prepareNext()` for a 4K clip while another 4K clip plays. `play()`
  then loads it at the cut, and the other cuts in the playlist are unaffected.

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
full 30 frames a second. Each layer then has one `SurfaceView` that its two players take turns on: the
next clip is prepared with no surface and takes it over at the cut.

It is off by default because it trades some things away, and how much depends on the device:

- At a cut from one video to the next, the incoming decoder takes the surface, and some decoders have to
  start over after that. The test TV's does, and its cuts hold the outgoing clip's last frame about 0.25 s
  longer than with `TextureView`. The stick's doesn't, and its cuts take the same time in both modes.
- A layout change that gives the video a different size can show the new clip at the old size for about
  half a second, while the surface is resized.
- It applies only while `rotation` is `Deg0`; a rotated player keeps using `TextureView`.
- Video sits beneath everything else the player draws, so two layers of video must not overlap.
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
video cut. A decoder that gets the surface after it is created draws like any other layer, and the cuts are
clean. [docs/surfaceview-cuts.md](../surfaceview-cuts.md) has the measurements behind this and the ideas
not yet tried for making these cuts faster.

Turn it on for 4K video on a device that can't scale it through the GPU, or for a layer that plays only
videos next to a busy page, and when the device's cuts look right with it.

## Limiting what a layer plays

`layerKinds` on `GaplessPlayer` names the kinds of asset a layer accepts:

```kotlin
GaplessPlayer(
    controller = controller,
    layerKinds = mapOf(1 to setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web)),   // no video in the ticker
)
```

An asset of another kind is not loaded. It is reported as a `PreloadError` if it was given to `prepareNext`,
or a `PlaybackError` if it went to `play` or `start`, with a message such as "Video assets are not allowed in
this layer", so a schedule that skips failed items moves on by itself. A layer that doesn't allow video never
creates video players and never takes a decoder from the layers that do.
