# How it's built

All code is in `library/src/main/kotlin/io/screenly/labs/gapless`. The public API is the files at the top level, and everything under `internal/` can change freely.

## From a call to a picture

1. **`GaplessController`** takes the app's calls (`prepareNext`, `play`, `stop`) and turns them into `PlayerCommand`s on a channel, processed in order by one coroutine. One controller drives one player, which shows one asset at a time. Several things on screen at once are several controllers and players, which the app lays out and coordinates.
2. **`GaplessPlayer`** is the composable. It builds one `PlayerOrchestrator` that reads its controller's commands, and hands the orchestrator the `DecoderBudget` (`maxVideoDecoders`) and the `LargeVideoGuard` (`maxLargeVideoDecoders`) of its `GaplessDecoders`. Players given the same `GaplessDecoders` share those two, so the limits hold across the screen; a player given none makes its own.
3. **`PlayerOrchestrator`** routes each command to the engine for that asset's kind, and passes what the engines report back to the controller as events. The video engine is built with the orchestrator and lives as long as the player. A cut to an image or page clears its media so the decoders are released. Building it up front matters: an engine built when its first clip came put its views on screen in the same moment the clip was loaded, and on a TCL TV the decoder then had no surface and the clip played with no picture. That was the "second layer plays with no picture" bug when layers existed. `GaplessPlayer` also paints nothing of its own, so a player stacked over another hides only what it draws.
4. The engines play the asset. Each keeps two slots, A and B: one on screen, one staging the next asset.

## The video engine

`internal/video/DualVideoStateMachine.kt` owns the two slots: what's loaded in each, which one is playing, and how a clip goes from staged to on screen to gone. It's the largest class in the library and where most playback bugs are. Each job around the slots is a class of its own, and none of them changes a slot directly. They read through `VideoSlots` and ask the engine through callbacks.

| Class | Job |
| --- | --- |
| `ExoPlayers.kt` | builds each slot's ExoPlayer: buffers, request headers, renderers |
| `FrameTrackingCodec.kt` | wraps every video codec: reports frames reaching the screen for diagnostics, and reports a decoder released even when stopping it threw |
| `PlaybackThread.kt` | the thread each ExoPlayer does its playback work on; survives an exception Media3 throws past its own error handling |
| `VideoSurfaces.kt`, `DualVideoPlayer.kt` | where the slots draw: two TextureViews hidden with alpha, or one SurfaceView the two players take turns on |
| `StartWatch.kt` | decides when a clip started moving on screen, which is when `Started` is sent |
| `StallWatchdog.kt` | checks the playing clip once a second, and reports one that stopped advancing, or advances with no new frames |
| `RetrySchedule.kt`, `PlaybackErrors.kt` | which errors are retried, how often and after what delay; forgets retries once a clip plays on |
| `DecoderBudget.kt`, `DecoderLeases.kt` | decoders the players sharing a `GaplessDecoders` may hold between them, and which slot holds one |
| `LargeVideoGuard.kt`, `LargeSlots.kt` | decoders above 1080p those players may hold at once, and whether each slot's clip is that large |
| `DecoderReuse.kt` | whether the next clip can play on the same decoder (`reuseDecoder`) |
| `TimelineKeeper.kt`, `TimelineSync.kt` | keeping a synced clip on its timeline by speed changes and seeks |
| `MediaItems.kt` | building the Media3 `MediaItem`, routing streams by MIME type |
| `VideoProbe.kt`, `FrameCounts.kt` | reports the engine to the app's `GaplessDiagnostics`, including each clip's rendered, dropped and skipped frames |

A seamless cut: the next clip is prepared on the hidden slot and rendered to its first frame, paused. At the cut the engine flips the visible slot, starts the clip, and clears the old one. A hard cut: the next clip's source is opened with its video track off, so no decoder opens. At the cut the old clip holds its last frame, the new clip's track turns on, and the clip starts once its first frame is on screen.

## The image, web, input and content engines

- **Images** (`internal/image`) keep two Coil slots composed. The hidden one loads the next image. An image is preloaded at the player's size, and its slot's own request then hits the cache.
- **Pages** (`internal/web`) keep two WebViews, made on the first page so that a device without a usable WebView fails only its pages. `WebStateMachine` replaces a WebView whose renderer crashed, and on Android 10 and later kills one that hung.
- **App content** (`internal/content`) keeps two slots, as images do. The staged composable is composed at zero alpha in the slot not on screen, and counts as ready once it has been laid out. `Started` follows two frames after its cut, when it has been drawn.
- **Background audio** (`internal/audio`) isn't an engine of the orchestrator. `GaplessAudio` owns one ExoPlayer with no video renderer in use and no audio focus, and keeps its playlist to the track playing and the one staged after it. `AudioChannel` holds the logic (which play is current, which is next, the events) against an `AudioEngine` interface, so it is tested without a player.
- **TV inputs** (`internal/input`) have one TvView, composed only while an input is shown: a composed SurfaceView cuts its area out of whatever is drawn beneath it even when idle. Nothing is staged. The orchestrator keeps the outgoing asset up as a cover until `InputStateMachine` reports the picture, and the input is tuned in the view's factory, so playing the same input again keeps the TvView and its tuning.

## Threads

- The engines, the slots and the views are main-thread only.
- Each video ExoPlayer does its playback work on its own `PlaybackThread`, and its listener callbacks come back on the main thread. A few things run on the playback thread, such as the frame metadata listener; they're marked in the code.
- The controller processes commands on one coroutine in the app's scope.

## Where the reference fits

The API reference's [How it works](../reference/README.md#how-it-works) is the short version for app developers. This page is for changing the code.
