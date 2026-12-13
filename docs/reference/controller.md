# `GaplessController`

Owns the playback state. Create it once; the host decides what plays next and when.

```kotlin
val manager = GaplessController(
    scope     = lifecycleScope, // cancelled automatically with the scope
    preloadMs = 3_000,          // how early to buffer the next asset
)
```

Call `start` with the first asset. On each `Started` event, call `prepareNext` to begin buffering the next asset and `play` when it is time to transition. The host controls all timing.

`Started` fires once the asset is really on screen, and for a video once its frames are moving, which with audio on can be a few hundred milliseconds after the cut. Its `timestamp` is when the clip's position was zero, so time each slot from `event.timestamp` rather than from when the event arrives. `Ended` for the previous asset fires just before it.

```kotlin
val durations = mapOf("promo-video" to 15_000L, "poster" to 8_000L)
manager.start(firstAsset)

lifecycleScope.launch {
    manager.events.collect { event ->
        if (event is GaplessEvent.Started) {
            val next = nextAsset()
            manager.prepareNext(next)
            val elapsed = System.currentTimeMillis() - event.timestamp
            launch {
                delay((durations[event.asset.id] ?: return@launch) - elapsed)
                manager.play(next)
            }
        }
    }
}
```

| Method / Property | Description |
| :---------------- | :---------- |
| `start(asset)` | Begin playback with the given asset. |
| `prepareNext(asset)` | Start buffering the next asset. Call this early — as soon as `Started` fires — so it is ready when `play` is called. |
| `play(asset)` | Transition to the asset. If already preloading, transitions immediately. If not, prepares it first and plays as soon as the renderer is ready. |
| `play(asset, startAtMs)` | Experimental. Like `play`, held until `startAtMs`, and keeps a video on a timeline while it plays; see [Synced playback](sync.md). |
| `stop()` | Halt playback in every layer: the player goes black and silent, and the current and staged assets are forgotten. `start` resumes. |
| `stop(layer)` | Halt playback in one layer and leave the others playing. |
| `close()` | Stop and shut the controller down for good. |
| `events: SharedFlow<GaplessEvent>` | Stream of playback events (collect in a coroutine). |
| `currentState: StateFlow<GaplessPlaybackState?>` | Currently-playing asset, playback ID, and start timestamp. |
| `currentState(layer)` | The same for one layer; `currentState` is layer 0. |
| `videoPosition(layer = 0)` | How far into the video on screen playback is, or null when no video plays there. Main thread. |
