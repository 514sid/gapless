# Choosing a configuration

Most players need only the defaults. This page is for when they aren't enough: a device that can't run two decoders, video beside busy pages, 4K, or several layers of video. The options themselves are described on the reference's [`GaplessPlayer`](../reference/player.md) page.

## TextureView or SurfaceView

Video draws on a `TextureView` by default, and `surfaceView = true` switches it to a `SurfaceView`.

On every device we've measured, TextureView cuts land closer to their time:

| Device | TextureView, late at a cut (median) | SurfaceView |
| --- | --- | --- |
| Fire TV Stick 4K | 11 ms | 78 ms |
| Xiaomi TV Stick 4K | 3 ms | 96 ms |
| TCL Android TV (MediaTek T56) | 6 ms | 97 ms |

Use TextureView unless one of these applies:

- **Video next to a busy page.** A TextureView frame redraws the whole window, pages included, so an animated page beside video makes the video stutter. A SurfaceView is composited by the system, often straight from the decoder, and isn't slowed down by the page.
- **4K on a weak GPU.** A TextureView frame is scaled by the GPU. On a Fire TV Stick 4K a 4K clip through a TextureView showed a quarter to two thirds of its frames, and all of them through a SurfaceView. That stick leaks memory on SurfaceView (see below), so encode for it at 1080p instead.
- **4K output.** On many boxes the app's window is 1080p even when the display is 4K, and TextureView video is drawn into that window. Only a SurfaceView puts 4K pixels on a 4K screen.

What SurfaceView costs:

- Cuts are later, by about a refresh or more.
- On some chips (Amlogic, MediaTek) it drops more frames with mixed codecs.
- Screenshots show it as black, since the video isn't in the app's window. This matters for proof-of-play.
- On MediaTek TVs closing the hardware video plane can blank the screen for a moment; see [SurfaceView cuts](../surfaceview-cuts.md).
- On a Fire TV Stick 4K it leaks video memory, 1 to 2 MB a clip, held until the device reboots ([androidx/media#3634](https://github.com/androidx/media/issues/3634)). Use TextureView there.

## Screens in step

For a video wall or screens side by side playing to one schedule (`play(asset, startAtMs)`), give every screen the same video path, and the same hardware if you can. Two TCL TVs on TextureView kept their video within 6 ms at the median and 29 ms at the 95th percentile at cuts, and within one frame through the clips. On SurfaceView they were looser with each other (101 ms at the 95th percentile). With one TV on each path, the SurfaceView one's timing ran 25 to 45 ms behind (#145).

Call `play` a few hundred milliseconds before each slot, with the slot's start time (`play(list, startAtMs)` for a change of layout), and stage the asset well before that: the library holds the cut until the start time, for images and pages as well as video. An image or page reaches the screen a little after its cut, so ask for it early by what `Started.cutLatencyMs` reports, as in [Asking for an image or page early](../reference/sync.md#asking-for-an-image-or-page-early). A call at the start time itself is already late by however long the call took to arrive.

For a clip that should always be at the same place for a given time of day, such as one looping on a wall, give the video its own `timeline` (`GaplessTimeline`) instead. It's kept to that timeline wherever it plays, layouts included, and a screen that restarts or joins late shows the clip where the others are rather than from its beginning. Give the clip's `durationMs` with `loop = true`. On two TCL TVs, a TV restarted mid-loop came up 30 to 350 ms behind the other and was within 10 ms of it about 7 seconds later.

## Two decoders or one

A seamless cut needs two decoders at once: the one playing, and the one with the next clip staged on its first frame. Most sticks and boxes manage it. Some low-end TVs don't, and some open a second decoder that then misbehaves.

| Setting | What happens at a video cut | For |
| --- | --- | --- |
| default | seamless, on a second decoder | most devices |
| `hardCuts = true` | the last frame holds 200 to 300 ms while the next clip's decoder opens | devices where two decoders fail or glitch |
| `reuseDecoder = true` | a clip encoded like the one on screen is queued on the same decoder; others as default | playlists encoded alike, on slow TVs |

Without being told, the library switches a layer to hard cuts when its second decoder won't open or draws nothing, and reports it with a `Recovered`. It doesn't switch for subtler faults, such as the clip on screen losing its decoder to the staged one. It reports those, and turning on `hardCuts` is the app's decision. See [events](events.md#a-device-that-keeps-recovering).

`reuseDecoder` pays off when every clip in a playlist has the same codec, profile, size, frame rate and audio format; see [encode every clip alike](content.md#encode-every-clip-alike). On a device that needs `hardCuts` it turns each quarter-second freeze into a clean cut, as long as the clips are encoded alike. For a screen where most cuts come from a trigger rather than the end of a clip, the default cuts sooner.

## Several layers of video

Each layer needs two decoders for seamless cuts. A device with two hardware decoders can run one layer seamlessly, or two layers with hard cuts.

- Set `maxVideoDecoders` to what the device has, so the layers share them instead of finding the limit by failing. On a TCL TV with two decoders and two layers of video, each layer found out on its first cut and fell back to hard cuts, about 310 ms late.
- `rejectOverDecoderLimit = true` refuses video past the limit, and the layer keeps what it had, instead of trying.
- `layerKinds` stops a layer meant for pages or images from being given a video at all.

## 4K and large video

`maxLargeVideoDecoders` (default 1) limits how many decoders above 1080p are open at once. With the default, cuts between two 4K clips are hard cuts, because two 4K decoders at once are more than most TV chips manage, and some fail in ways that last until a reboot. On a device you've tested with two 4K clips, `maxLargeVideoDecoders = 2` makes those cuts seamless.

`playBeyondDecoderCapabilities = true` tries a clip a decoder doesn't declare it can play. Leave it off unless you have tested that device with those files. On a Xiaomi stick an 8K clip opened a decoder, drew nothing, and left the next clip unable to start.

## A starting point per device

| Device | Start with |
| --- | --- |
| A stick or box with four or more decoders (Fire TV Stick 4K, Xiaomi TV Stick 4K) | defaults, two layers of video included |
| A TV with two decoders | defaults for one layer; `maxVideoDecoders = 2` with two layers of video |
| A device whose `Recovered` events show decoder faults | `hardCuts = true`, remembered for that device, and `reuseDecoder = true` with content encoded alike |
| Any device, with content you encode yourself | encode it alike and add `reuseDecoder = true` |
| Video beside animated pages | `surfaceView = true` |
| Unknown | defaults, run the [device scenarios](../device-scenarios.md), then adjust |

[Tested devices](../devices/README.md) has a section per device with what worked.
