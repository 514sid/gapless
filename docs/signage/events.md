# Reacting to events

`GaplessController.events` is how the library tells the app what happened. A player that logs every event and acts on a few of them can learn a device's quirks in the field, and run through faults without anyone noticing. The full list is in the reference's [`GaplessEvent`](../reference/events.md) page.

## What each event means for a player

| Event | Means | A player usually |
| --- | --- | --- |
| `Ready` | an asset staged with `prepareNext` can be shown | cuts early, or stops waiting, if it decides cuts by readiness |
| `Started` | the asset is on screen, at `timestamp` | records proof of play, starts its own timer for images and pages |
| `Ended` | it left the screen | nothing |
| `Completed` | a clip reached its end, or an animation its last loop | plays the next asset, if it schedules by clip length |
| `PlaybackError` | the asset can't play, after any retries | skips it, and reports it if it keeps happening |
| `PreloadError` | a staged asset failed to load | stages something else, or plays it anyway to get the error at the cut |
| `PreloadMissed` | the asset wasn't ready at its cut, so it started late | stages earlier, or looks at the network |
| `DecoderLimitReached` | more video than `maxVideoDecoders` allows | checks the layout against the device |
| `Recovered` | the library worked around a fault on its own | counts them per device, and changes config when one keeps coming |

## A device that keeps recovering

`Recovered` has a `cause` (`Stall`, `Decoder`, `LiveRejoin` or `Error`), an `attempt` count, and `otherDecoderOpen`, which says whether the player had a second decoder open at the time, usually for the next clip staged behind it.

`Decoder` faults with `otherDecoderOpen` set, coming again and again, mean the device can't run two decoders together. The library gives one clip a hard cut when its second decoder won't open or draws nothing, and tries staging again for the next. Switching the device to hard cuts is the app's decision, and the app can remember it:

```kotlin
var decoderFaults = 0

controller.events.collect { event ->
    if (event is GaplessEvent.Recovered &&
        event.cause == GaplessEvent.Recovered.Cause.Decoder &&
        event.otherDecoderOpen
    ) {
        if (++decoderFaults >= 3 && decoders.maxVideoDecoders != videoPlayers) {
            // One decoder per player of video: no clip is staged on a second one.
            decoders.maxVideoDecoders = videoPlayers
            prefs.edit().putBoolean("hardCuts", true).apply()
        }
    }
}
```

`decoders` is the `GaplessDecoders` given to every `GaplessPlayer` on the screen, and `videoPlayers` the number of those that play video, 1 for a full-screen one. A new `maxVideoDecoders` applies from the next clip, so playback doesn't restart. Read the saved value when creating the `GaplessDecoders` on the next start. Store it per device model too, if you run a fleet, and new units of that model can start with it.

`attempt` 0 is a staged clip that got a hard cut because its second decoder failed, not a retry. Without an app reacting, a device that can't run two decoders pays a failed decoder and a late hard cut at every cut, so act on these.

## Errors that should stop retrying

A `PlaybackError` that comes on every loop for the same asset is the file or the device, not the network. Good players count errors per asset and drop the asset from the schedule after a few in a row, until its URL or file changes. The library retries the network faults already, so a retry in the app after `PlaybackError` only repeats what the library just did.

## Low memory

The library doesn't react to memory pressure. The cheapest things to give up are, in order:

1. Staging decoders: set `maxVideoDecoders` to the number of players that play video. The next clip is still opened and buffered, but its decoder opens at the cut.
2. Staging at all: stop calling `prepareNext()`. Each asset loads at its cut, and starts later.
3. A player: stop playing video or pages in it, or take it off the screen.

```kotlin
override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
        decoders.maxVideoDecoders = videoPlayers
    }
}
```

Judge "low" per device. A TV with about 1 GB of memory ran all the scenarios with a few hundred megabytes free.

## Proof of play

`Started` is sent when the first frame is on screen, not when the asset was asked for, and carries the playback id that the later events for the same play share. Record `Started` and the `Ended` with the same playback id, and you have when the asset was on screen. One caveat: if the player can't confirm the first frame within `readyTimeoutMs` of the cut, `Started` is sent anyway, so a `Started` followed closely by a `PlaybackError` for the same playback id may not have shown anything. Time slots from `Started.timestamp`, not from when you called `play()`, so a slow start doesn't cut the end off the clip. To tie a `Started` to the call that caused it, compare its `cutId` with what `play()` returned.
