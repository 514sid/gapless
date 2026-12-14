# `GaplessController`

Owns the playback state. Create it once; the host decides what plays next and when.

```kotlin
val controller = GaplessController(
    scope          = lifecycleScope, // cancelled automatically with the scope
    readyTimeoutMs = 10_000,         // how long play() waits for an asset that wasn't staged
)
```

Call `play` with the first asset: it is loaded and cut to as soon as it can be shown. On each `Started` event, call `prepareNext` to begin buffering the next asset and `play` when it is time to transition. The host controls all timing.

`Started` fires once the asset is really on screen, and for a video once its frames are moving, which with audio on can be a few hundred milliseconds after the cut. Its `timestamp` is when the clip's position was zero, so time each slot from `event.timestamp` rather than from when the event arrives. `Ended` for the previous asset fires just before it.

```kotlin
val durations = mapOf("promo-video" to 15_000L, "poster" to 8_000L)
controller.play(firstAsset)

lifecycleScope.launch {
    controller.events.collect { event ->
        if (event is GaplessEvent.Started) {
            val next = nextAsset()
            controller.prepareNext(next)
            val elapsed = System.currentTimeMillis() - event.timestamp
            launch {
                delay((durations[event.asset.id] ?: return@launch) - elapsed)
                controller.play(next)
            }
        }
    }
}
```

| Method / Property | Description |
| :---------------- | :---------- |
| `prepareNext(asset)` | Start buffering the next asset. Call this early, as soon as `Started` fires, so it is ready when `play` is called. |
| `play(asset)` | Transition to the asset. If already preloading, transitions immediately. If not, prepares it first and plays as soon as the renderer is ready. |
| `play(asset, startAtMs)` | Experimental. Like `play`, held until `startAtMs`, and keeps a video on a timeline while it plays; see [Synced playback](sync.md). |
| `stop()` | Halt playback: the player shows nothing and goes silent, and the current and staged assets are forgotten. `play` resumes. |
| `close()` | Stop and shut the controller down for good. |
| `events: SharedFlow<GaplessEvent>` | Stream of playback events (collect in a coroutine). |
| `currentState: StateFlow<GaplessPlaybackState?>` | Currently-playing asset, playback ID, and start timestamp. |
| `videoPositionMs()` | How far into the video in `currentState` playback is, in milliseconds, or null when no video plays there. Main thread. |

A controller drives one `GaplessPlayer`, which shows one asset at a time. For several things on screen at
once, use a controller and a player for each; see [Several players](players.md).
