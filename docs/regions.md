# Splitting the screen into layers

Signage screens are often split up: a video with a ticker under it, a menu beside a promo, a clock in a
corner. Other players call the parts regions, zones or sections. In gapless each part is a layer, and a
region or zone is a layer whose assets all sit in the same place. This guide shows how to build them, how to
run a schedule in each layer, and how to change the whole layout in one cut.

There is no layer object to create or configure. A layer is set by two properties on every asset:

- `placement` says where on the player the asset is drawn.
- `layer` says which of the things on screen it replaces.

One `GaplessPlayer` and one `GaplessController` cover the whole screen, however many layers it has.

## Placement and layer

A `GaplessPlacement` is a rectangle in fractions of the player's width and height. `x` and `y` are its top
left corner:

```kotlin
val main  = GaplessPlacement(x = 0f, y = 0f,   width = 1f, height = 0.8f)   // top four fifths
val strip = GaplessPlacement(x = 0f, y = 0.8f, width = 1f, height = 0.2f)   // bottom fifth
```

The default, `GaplessPlacement.Full`, is the whole player. The asset's `fit` and `backgroundColor` apply
inside the rectangle and nothing is drawn outside it. A placement that is empty or reaches outside the
player throws `IllegalArgumentException`.

A layer is a slot that shows one asset at a time. It has its own asset on screen and its own next asset, so
`prepareNext` and `play` act on the layer of the asset they are given and leave the other layers playing.
Layers are numbered from 0 and need no setup: using a number is what creates it.

Two assets that should be on screen together go in different layers. Two assets that take turns in the same
part of the screen go in the same layer. So a part of the screen with its own schedule is a layer, with
every asset in that schedule given the same placement:

```kotlin
controller.start(GaplessAsset.Video(id = "promo", uri = promoUri, placement = main))               // layer 0
controller.start(GaplessAsset.Web(id = "ticker", uri = tickerUrl, placement = strip, layer = 1))
```

Nothing ties a layer to one placement, though. The next asset in a layer can sit somewhere else or fill the
screen, and the cut to it is still a single frame.

## A schedule for each layer

Each layer runs the same loop as the Quick Start in the README: on `Started`, stage the next asset and set
a timer for the cut. With several layers there is one loop per layer, all reading the one `events` flow and
each ignoring the other layers' events. Every event carries its asset, and `event.asset.layer` says which
layer it belongs to.

```kotlin
class LayerSchedule(
    private val scope: CoroutineScope,
    private val controller: GaplessController,
    private val layer: Int,
    private val items: List<Pair<GaplessAsset, Long>>,   // asset and how long it shows, in milliseconds
) {
    private var index = 0
    private var timer: Job? = null

    fun start() {
        scope.launch { controller.events.collect(::onEvent) }
        controller.start(items[0].first)
    }

    private fun onEvent(event: GaplessEvent) {
        when (event) {
            is GaplessEvent.Started -> if (event.asset.layer == layer) {
                val shownFor = items[index % items.size].second
                val next = items[(index + 1) % items.size].first
                controller.prepareNext(next)
                timer?.cancel()
                timer = scope.launch {
                    delay(shownFor - (System.currentTimeMillis() - event.timestamp))
                    index++
                    controller.play(next)
                }
            }
            // A failed asset never reports Started, so nothing else would move this layer on.
            is GaplessEvent.PlaybackError -> if (event.asset.layer == layer) skip()
            is GaplessEvent.PreloadError ->
                if (event.asset.layer == layer && event.asset.id == items[index % items.size].first.id) skip()
            else -> Unit
        }
    }

    private fun skip() {
        timer?.cancel()
        timer = scope.launch {
            delay(1_000)   // so a layer where everything fails doesn't spin
            index++
            controller.play(items[index % items.size].first)
        }
    }
}
```

Every asset in a layer's list carries that `layer` and the same `placement`:

```kotlin
val promos = listOf(
    GaplessAsset.Video(id = "promo-1", uri = promo1, placement = main) to 15_000L,
    GaplessAsset.Image(id = "poster",  uri = poster, placement = main) to 8_000L,
)
val tickers = listOf(
    GaplessAsset.Web(id = "news",    uri = newsUrl,    placement = strip, layer = 1) to 60_000L,
    GaplessAsset.Web(id = "weather", uri = weatherUrl, placement = strip, layer = 1) to 30_000L,
)

LayerSchedule(lifecycleScope, controller, layer = 0, promos).start()
LayerSchedule(lifecycleScope, controller, layer = 1, tickers).start()
```

The layers are independent. A cut in one doesn't touch the other, a failure in one is reported for that
asset only, and each can be read or cleared by itself:

- `controller.currentState(layer)` is what a layer is playing.
- `controller.stop(layer)` clears one layer. `controller.stop()` clears them all.

## Changing the whole layout

To switch from one arrangement of layers to another, give `prepareNext` and `play` a list with one asset
per layer:

```kotlin
val sideBySide = listOf(
    GaplessAsset.Video(id = "menu-video", uri = menuVideo, placement = leftHalf),
    GaplessAsset.Image(id = "offers",     uri = offers,    placement = rightHalf, layer = 1),
)
controller.prepareNext(sideBySide)
// ...when it's time
controller.play(sideBySide)
```

`play(list)` describes the whole screen, and the layers change together:

- Every new asset loads behind what is showing, and the layers cut in the same frame once all of them can
  be shown. After `readyTimeoutMs` they cut with what is ready, and a late one is reported with
  `PreloadMissed`.
- A layer with no asset in the list is cleared at the cut.
- An asset that is the same as the one on screen in its layer keeps playing. Assets are compared by value,
  `revision` included, except a `Content`'s composable, so keep a ticker running across layout changes by
  passing an equal asset each time, and bump `revision` to restart one that hasn't changed.
- An asset with anything changed is a new item, and that includes its `placement`. It is loaded at its new
  place and cut to, so a video starts from the beginning and a page loads again. A playing video can't be
  moved or resized without restarting it.
- An asset that fails to load is reported with `PreloadError` and its layer is left empty.

`play(asset)` changes one layer and `play(list)` changes the layout, and the two mix freely: run per-layer
schedules inside a layout and switch layouts around them. When you switch, cancel the timers of the layers
the new layout replaces.

## Overlap and order

Higher layers are drawn over lower ones, and an asset paints only its own placement. So:

- Layers that sit side by side can use any numbers.
- A layer that overlaps another needs the higher number: a clock in a corner of a full-screen video is
  layer 1 over layer 0.
- Where no layer draws, the player's black background shows.

The exception is video in SurfaceView mode, which is always beneath everything else the player draws. See
below.

## Video in more than one layer

Video is the expensive kind of asset, and a few settings matter once several layers play it.

### Decoders

A layer that plays video uses up to two hardware decoders, one for the clip on screen and one for the next
clip. Two layers of video would use four, and most TV and signage chips have fewer. Set
`GaplessVideoConfig(maxVideoDecoders = ...)` to what the device runs reliably, and the layers share that
count: the clip on screen in each layer always gets a decoder, and a next clip gets one only while one is
spare. A cut without a spare decoder is a hard cut, where the outgoing clip holds its last frame while the
new decoder opens.

If more layers show video than the limit, each clip on screen still gets a decoder, over the limit, and a
`GaplessEvent.DecoderLimitReached` says so. With `rejectOverDecoderLimit = true` the extra layer's video
is not played instead: the layer keeps what it was showing and the clip gets `DecoderLimitReached` and
then `PlaybackError`.

A device's total decoding capacity is shared too. The TV these notes were tested on decodes two Full HD
streams at 30 frames a second and no more, so two layers of Full HD video leave nothing for preloading.

### Layers that never play video

If a layer only ever shows images or pages, say so:

```kotlin
GaplessPlayer(
    controller = controller,
    layerKinds = mapOf(1 to setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web)),
)
```

That layer then never creates video players and never takes a decoder from the layers that do. A video
given to it is reported as an error and not loaded.

### Video beside a busy page

By default video is drawn in the same window as everything else, and on TV-class chips a page that animates
every frame can make a video in another layer stutter. `GaplessVideoConfig(surfaceView = true)` draws
video on a `SurfaceView`, which the system composites by itself. It has costs of its own, which the README
lists under "Video beside a web page". Two of them concern layers:

- Video sits beneath every other layer, whatever its layer number, so two layers of video must not overlap,
  and a page or image can be laid over a video but not the other way round.
- A layout change that gives a video a different size can show the new clip at the old size for
  about half a second.

### Sound

Each video has its own `volume`, and the default is 0. If two layers play video with sound, both
soundtracks play at once, so give a volume to the videos of one layer only.

## Rotation

With a `rotation` on `GaplessPlayer`, placements turn with the content. Write them as the viewer sees the
screen: on a portrait screen, `GaplessPlacement(x = 0f, y = 0.8f, width = 1f, height = 0.2f)` is still the
strip along the bottom.

## Trying it in the sample app

The sample app plays two layers or a loop of layouts from the command line:

```bash
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --ei layers 2 --es playlist codecs --es ids2 web_timer
```

```bash
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --ez layouts true
```

The first puts a video playlist in the left half and the clock page in the right. The second loops through
six layouts: two halves, a full-screen video with a page strip over its bottom, one clip alone, a wide
area beside a narrow one, a full-screen video with a see-through page over all of it, and a video beside a
clock drawn in Compose. `samples/README.md` lists the other options, including `--ei decoders` for the
shared decoder count and `--es kinds2` to limit what the second layer plays.
