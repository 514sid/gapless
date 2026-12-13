# `GaplessEvent`

Collect from `manager.events`:

```kotlin
lifecycleScope.launch {
    manager.events.collect { event ->
        when (event) {
            is GaplessEvent.Started       -> log("Playing: ${event.asset.id} [${event.playbackId}]")
            is GaplessEvent.Ended         -> log("Replaced: ${event.asset.id}")
            is GaplessEvent.Completed     -> log("Played to its end: ${event.asset.id}")
            is GaplessEvent.Preloading    -> log("Buffering next: ${event.asset.id}")
            is GaplessEvent.PlaybackError -> log("Error on ${event.asset.id}: ${event.message}")
            is GaplessEvent.PreloadError  -> log("Could not load ${event.asset.id}: ${event.message}")
            is GaplessEvent.PreloadMissed -> log("Preload not ready for ${event.asset.id}: took ${event.elapsedMs}ms")
            is GaplessEvent.DecoderLimitReached ->
                log("No decoder within the limit of ${event.maxVideoDecoders} for ${event.asset.id}")
            is GaplessEvent.Recovered     -> log("Retried ${event.asset.id} after ${event.cause}: ${event.message}")
            is GaplessEvent.Ready         -> log("Staged and ready: ${event.asset.id} after ${event.elapsedMs}ms")
        }
    }
}
```

`Started.cutLatencyMs` is how long the cut took to reach the screen, from when the library made it,
once the asset could be shown, to `timestamp`. It's null when the player never confirmed the start. An
app timing cuts on a clock can use it to ask for images and pages early; see
[Asking for an image or page early](sync.md#asking-for-an-image-or-page-early).

## Cut ids

`start`, `play(asset)` and `play(list)` return a cut id, a `UUID`. The events that cut causes carry it in
`cutId`: the `Started` of what it cut to, the `Ended` of what it replaced, and a `PreloadMissed`,
`PreloadError` or `PlaybackError` of the asset it was cutting to. Every layer cut by one `play(list)` has
the same id, so an app can tell one layout change from several layer changes, and match each event to the
call that caused it.

```kotlin
val cut = controller.play(listOf(video, ticker))
controller.events.filter { it is GaplessEvent.Started && it.cutId == cut }.take(2).collect { /* the new layout is up */ }
```

`cutId` is null for events no call of the app's caused, such as the player picking up where it was after
its activity was recreated, and on a `PreloadError` of an asset that was only staged.

## Deciding when to cut with `Ready`

An asset staged with `prepareNext` reports `Ready` once it can be shown, that is, once a `play` of it would
cut at once. With that, the app chooses what to do at a slot's end:

- Cut as soon as the next asset is ready, for content that should change as early as it can.
- Cut at the scheduled time whatever happens, and accept a hard cut or a late start.
- Cut at the scheduled time if the next asset is ready, otherwise wait for `Ready` up to a limit, then cut.

`Ready` comes once per staging, and not for an asset cut to or replaced before it was ready, or one that
fails to load (`PreloadError` instead). With `prepareNext(list)` each asset reports its own, and one already
on screen that the list's `play` keeps is ready at once. A TV input can't be staged, so it is ready at once
too. With hard cuts, a staged video is ready at once as well: its decoder opens only at the cut, so the cut
doesn't wait for it, but it still holds the last frame while that decoder opens.

Every `play(asset)` ends in `Started` for that asset, in `PreloadError` for it, or in `PlaybackError` if it
fails after the cut but before it shows, unless a later call supersedes it. A host whose schedule runs off `Started` must also move on after `PlaybackError` and after a
`PreloadError` for the asset it just asked to play, or the schedule stops there. The sample app's
`PlayerActivity` shows the pattern.

`Ended` means the asset was replaced on screen. `Completed` means a video played to its end, a clip
reaching its last frame or a stream that finished, while it is still on screen: its last frame
stays up until the next `play()`, so a host can cut to the next asset at once instead of waiting for
its own timer. That matters for streams of unknown length and clips shorter than their slot. A live
stream that simply stops arriving doesn't complete; it stalls, is retried and ends in
`PlaybackError`. Images and web pages have no end, so they never complete.

`DecoderLimitReached` means more layers want to show video than `maxVideoDecoders` allows. With `rejected`
false the clip was played anyway, one decoder over the limit. With `rejected` true, which needs
`rejectOverDecoderLimit`, it was not played and a `PlaybackError` for it follows. See
[Sharing video decoders](layers.md#sharing-video-decoders).

`Recovered` means a video hit a fault and the player retried it on its own: a stall, a decoder that
failed or was taken from it, a live stream that fell behind, or a network or server error. The clip
goes on, so nothing needs doing, and a `PlaybackError` follows only if the retries run out. `cause`
says which fault, `attempt` how many retries the clip has had, and `otherDecoderOpen` whether the layer
had a second decoder open for another clip at the time, usually the next one staged.

That last one is for devices that can't run two decoders at once. On some of them the staged clip's
decoder stalls the clip on screen, or takes its decoder, with no error. The library only switches to
hard cuts by itself when the second decoder won't open or draws nothing, since the next clip can't be
staged then; that comes as a `Recovered` with `attempt` 0 for the staged clip. It doesn't guess from
the other faults. If they keep coming on a device with `otherDecoderOpen` set, turn on `hardCuts` for it. It applies to the running player, and
the app can keep the choice for that device:

```kotlin
var faultsWithTwoDecoders = 0
manager.events.collect { event ->
    if (event is GaplessEvent.Recovered && event.otherDecoderOpen && ++faultsWithTwoDecoders >= 3) {
        videoConfig = videoConfig.copy(hardCuts = true)
        prefs.edit { putBoolean("hardCuts", true) }
    }
}
```

The same events show what goes wrong on screens in the field while everything still plays, so they
are worth sending to monitoring.
