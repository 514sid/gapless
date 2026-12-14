# Splitting the screen

Signage screens are often split up: a video with a ticker under it, a menu beside a promo, a clock in a
corner. Other players call the parts regions, zones or sections. In gapless each part is a player of its
own: a `GaplessController` and a `GaplessPlayer`, laid out with Compose like any other composable. This
guide shows how to build them, how to run a schedule in each, and how to change the whole layout at once.

## One player for each part

Give each part of the screen a controller, and lay the players out with `Row`, `Column`, `Box` and
modifiers:

```kotlin
val promo = GaplessController(scope = lifecycleScope)
val ticker = GaplessController(scope = lifecycleScope)

setContent {
    val decoders = remember { GaplessDecoders(maxVideoDecoders = 2) }
    Column(Modifier.fillMaxSize()) {
        GaplessPlayer(promo, Modifier.weight(4f).fillMaxWidth(), decoders = decoders)    // top four fifths
        GaplessPlayer(ticker, Modifier.weight(1f).fillMaxWidth(), decoders = decoders)   // bottom fifth
    }
}
```

The players are independent. A cut in one doesn't touch the other, a failure in one is reported by its own
controller, and each has its own `events`, `currentState` and `stop()`. They share one thing,
[`GaplessDecoders`](reference/players.md#sharing-video-decoders), because the device's decoders are shared
whatever the layout. Create one for the screen and give it to every player.

## Overlap and order

Players can be stacked in a `Box`, and then a later one is drawn over an earlier one. Inside a player, an
asset fills its `placement`: a rectangle in fractions of the player's width and height, `x` and `y` being its
top left corner. Nothing is drawn outside it, so a stacked player covers only its asset's placement:

```kotlin
Box(Modifier.fillMaxSize()) {
    GaplessPlayer(video, Modifier.fillMaxSize(), decoders = decoders)
    GaplessPlayer(corner, Modifier.fillMaxSize(), decoders = decoders)
}

corner.play(GaplessAsset.Web(id = "clock", uri = clockUrl, placement = GaplessPlacement(x = 0.7f, y = 0.7f, width = 0.3f, height = 0.3f)))
```

The default placement, `GaplessPlacement.Full`, is the whole player. The asset's `fit` and `backgroundColor`
apply inside the rectangle. A placement that is empty or reaches outside the player throws
`IllegalArgumentException`. An asset with a transparent `backgroundColor` lets what is beneath show where it
draws nothing, so a see-through page can lay a lower third over a full-screen video.

Placement also lets one player move its content between cuts: the next asset can sit somewhere else or fill
the player, and the cut to it is still a single frame. For parts that never move, sizing the players with
Compose is simpler, and each asset can keep the default placement.

The exception to the drawing order is video in SurfaceView mode, which is always beneath every view in the
window. See below.

## A schedule for each player

Each player runs the same loop as the quick start in the README: on `Started`, stage the next asset and set a
timer for the cut. With several players there is one loop per player, each on its own controller:

```kotlin
class Schedule(
    private val scope: CoroutineScope,
    private val controller: GaplessController,
    private val items: List<Pair<GaplessAsset, Long>>,   // asset and how long it shows, in milliseconds
) {
    private var index = 0
    private var timer: Job? = null

    fun start() {
        scope.launch { controller.events.collect(::onEvent) }
        controller.play(items[0].first)
    }

    private fun onEvent(event: GaplessEvent) {
        when (event) {
            is GaplessEvent.Started -> {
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
            // A failed asset never reports Started, so nothing else would move this schedule on.
            is GaplessEvent.PlaybackError -> skip()
            is GaplessEvent.PreloadError -> if (event.asset.id == items[index % items.size].first.id) skip()
            else -> Unit
        }
    }

    private fun skip() {
        timer?.cancel()
        timer = scope.launch {
            delay(1_000)   // so a schedule where everything fails doesn't spin
            index++
            controller.play(items[index % items.size].first)
        }
    }
}
```

```kotlin
val promos = listOf(
    GaplessAsset.Video(id = "promo-1", uri = promo1) to 15_000L,
    GaplessAsset.Image(id = "poster", uri = poster) to 8_000L,
)
val tickers = listOf(
    GaplessAsset.Web(id = "news", uri = newsUrl) to 60_000L,
    GaplessAsset.Web(id = "weather", uri = weatherUrl) to 30_000L,
)

Schedule(lifecycleScope, promo, promos).start()
Schedule(lifecycleScope, ticker, tickers).start()
```

## Changing the whole layout

To switch from one arrangement to another, change every player at the same time: stage what changes, wait
for its `Ready`, and cut each player with the same start time. The
[reference](reference/players.md#changing-the-whole-layout) has the steps. Stack as many players
as the busiest layout needs, and give each layout one asset per player, or nothing for a player that is
empty in it:

```kotlin
val leftHalf = GaplessPlacement(width = 0.5f)
val rightHalf = GaplessPlacement(x = 0.5f, width = 0.5f)

val sideBySide = listOf(
    beneath to GaplessAsset.Video(id = "menu-video", uri = menuVideo, placement = leftHalf),
    over to GaplessAsset.Image(id = "offers", uri = offers, placement = rightHalf),
)
val fullScreen = listOf(
    beneath to GaplessAsset.Video(id = "trailer", uri = trailerUri),
    over to null,   // cleared at the cut
)

// Due in 3 seconds: stage each changing asset, wait for Ready, then play it at cutAt.
val cutAt = System.currentTimeMillis() + 3_000
```

Skip the players whose asset doesn't change, and they keep playing, so a ticker runs on across layout
changes. A `play` of the asset a player already shows loads it again and cuts to it. Assets are compared by
value, except a `Content`'s composable. An asset with anything changed is a new item, and that includes its
`placement`: it is loaded at its new place and cut to, so a video starts from the beginning and a page loads
again. A playing video can't be moved or resized without restarting it, unless the player itself is resized
with Compose.

Schedules for single players and layout changes mix freely: run a schedule in each player inside a layout,
and switch layouts around them. When you switch, cancel the timers of the schedules the new layout replaces.

## Video in more than one player

Video is the expensive kind of asset, and a few settings matter once several players play it.

### Decoders

A player that plays video uses up to two hardware decoders, one for the clip on screen and one for the next
clip. Two players of video would use four, and most TV and signage chips have fewer. Set
`GaplessDecoders(maxVideoDecoders = ...)` to what the device runs reliably, and the players given it share
that count: the clip on screen in each player always gets a decoder, and a next clip gets one only while one
is spare. A cut without a spare decoder is a hard cut, where the outgoing clip holds its last frame while
the new decoder opens.

If more players want to show video than the limit allows, the extra player's video is not played: the
player keeps what it was showing and the clip gets `GaplessEvent.DecoderLimitReached` and then
`PlaybackError`. A player that only shows images, pages or app content opens no decoder at all.

A device's total decoding capacity is shared too. The TV these notes were tested on decodes two Full HD
streams at 30 frames a second and no more, so two players of Full HD video leave nothing for preloading.

### Video beside a busy page

By default video is drawn in the same window as everything else, and on TV-class chips a page that animates
every frame can make a video in another player stutter. `GaplessVideoConfig(surfaceView = true)` draws
video on a `SurfaceView`, which the system composites by itself. It has costs of its own, listed in the
reference under [Video beside a web page](reference/players.md#video-beside-a-web-page). Two of them concern
split screens:

- Video sits beneath every view in the window, whichever player it is in, so two players of video must not
  overlap, and a page or image can be laid over a video but not the other way round.
- A layout change that gives a video a different size can show the new clip at the old size for about half
  a second.

### Sound

Each video has its own `volume`, and the default is 0. If two players play video with sound, both
soundtracks play at once, so give a volume to the videos of one player only.

## Rotation

With a `rotation` on `GaplessPlayer`, placements turn with the content. Write them as the viewer sees the
screen: on a portrait screen, `GaplessPlacement(x = 0f, y = 0.8f, width = 1f, height = 0.2f)` is still the
strip along the bottom. Give every player on the screen the same rotation, and lay the players out as the
viewer sees the screen too.

## Trying it in the sample app

The sample app plays two players side by side, or a loop of layouts on two stacked players, from the command
line:

```bash
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --ei players 2 --es playlist codecs --es ids2 web_timer
```

```bash
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --ez layouts true
```

The first puts a video playlist in the left half and the clock page in the right. The second loops through
six layouts: two halves, a full-screen video with a page strip over its bottom, one clip alone, a wide area
beside a narrow one, a full-screen video with a see-through page over all of it, and a video beside a clock
drawn in Compose. `samples/README.md` lists the other options, including `--ei decoders` for the shared
decoder count.
