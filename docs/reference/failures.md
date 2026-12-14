# Failure handling

The library is built so that a bad asset or a flaky device costs one asset, not the app.

Video failures are retried inside the player before you hear about them:

- Network errors, HTTP timeouts, rate limits and 5xx responses, decoders that fail to open or are
  reclaimed, and audio output errors are retried up to three times with a growing delay. The last retry
  rebuilds that slot's ExoPlayer. Other HTTP errors, such as 404, are reported at once.
- A decoding error mid-stream, which usually means a damaged file, gets one retry on a new player before
  it is reported.
- A live stream that falls behind its window jumps back to the live edge.
- A clip that stops advancing for `stallTimeoutMs` (15 seconds by default) is restarted.
- Each video player buffers at most `targetBufferBytes` (32 MB by default), whatever the buffer durations
  allow. There are two players, so video buffers take at most about twice that.
- `enableDecoderFallback` is off by default, so a hardware decoder that won't open is not replaced by a
  software one. It usually won't open because the device's decoders are all in use, and decoding on the CPU
  instead stutters on TV-class hardware. A second decoder that won't open means hard cuts (below), and a clip
  that gets no decoder at all is retried and then reported. Turn it on to let a software decoder take over
  instead. Formats that only a software decoder supports play in software either way.
- Muted clips (`volume = 0`) don't select an audio track at all, so they need no audio decoder and an audio
  output failure can't stop them.
- Some devices can't run two hardware decoders at once, which seamless cuts need. When the second decoder fails to
  open or draws nothing, that clip gets a hard cut, and the player says so with a `Recovered`: the old clip
  holds its last frame while the new one starts, instead of failing. If the new clip's decoder still won't
  open once the old one is released, it is retried and then reported like any clip. The next clip is
  staged on a second decoder again. The clip on screen losing its decoder to the staged one is reported
  too. Whether that device should get hard cuts from then on is the app's call, through
  `GaplessDecoders.maxVideoDecoders`.
- A file with sound and no video track, such as an MP3 given as a video, plays over the asset's
  `backgroundColor`, holds no video decoder and is reported started once it plays. Whether to give the
  library such files is the app's choice.
- On some devices two decoders open but running them together goes wrong in other ways, such as glitches, a
  crashed media service or a hung decoder. For those, a `GaplessDecoders` whose `maxVideoDecoders` is the
  number of players that play video makes every video-to-video cut a hard cut from the start: while another clip plays, the next
  clip's file or stream is opened but its decoder is not, and the decoder opens at the cut.
- Each ExoPlayer does its playback work on a thread the library owns. If something inside Media3 throws
  there past the player's own error handling, which on ExoPlayer's own thread would end the process, the
  library catches it, replaces that player and reports the clip as failed. A stream from a misbehaving
  RTSP server is one way to get there.
- When several players play video, give them one `GaplessDecoders` with a `maxVideoDecoders`, so they don't
  take each other's decoders; see [Sharing video decoders](players.md#sharing-video-decoders).

What still reaches you:

- `PlaybackError` when retries run out or the video can't play on this device at all, including video in a
  format no decoder on the device handles (which ExoPlayer would otherwise play with no picture and no
  error), and when the clip on screen is the one whose player was replaced after an exception. A clip that
  plays to its end without a single frame reaching the screen also ends in `PlaybackError`, not
  `Completed`, since nothing was shown. A failed video stays frozen on its last frame. An image that decoded during preload but fails to
  decode on screen (out of memory, for example) also ends in `PlaybackError`, instead of a silent black screen.
- `PreloadError` for an asset that failed to load, including a staged clip whose player was replaced after
  an exception. For web assets this includes a device with no usable
  WebView, and a WebView whose renderer process crashed; the library replaces the crashed WebView instead
  of letting Android kill the app. A page that doesn't paint within 5 seconds gets a quick script check:
  if the renderer doesn't run it either, it has hung, so the library kills it, starts both web slots on a
  fresh one and reports `PlaybackError` for the page instead of showing it. A hung renderer otherwise
  stops painting every page while its memory keeps growing.

The library doesn't react to memory pressure itself: what to give up when memory runs low is the app's
call. A staged clip holds a second decoder, tens of megabytes and more for 4K, and a staged page holds a
renderer, so on a 1 to 2 GB box staging can be what gets the app killed. Two levers cost the least:
a `maxVideoDecoders` of one per player of video on the `GaplessDecoders`, which stages clips without their
decoders and applies to running players, and not calling
`prepareNext()`, which costs the next asset its quick start. For example, in the activity:

```kotlin
override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
        decoders.maxVideoDecoders = videoPlayers // the GaplessDecoders given to the players; main thread
    }
}
```

`ActivityManager.getMemoryInfo()` says how close the device is before Android starts killing apps. Judge
"close" per device: a 1 GB TV can run with a few hundred megabytes free and still play two decoders.

## Resuming a long clip after a restart

A clip that fails while the app runs is retried where it was, and a `GaplessPlayer` that is torn down
and built again carries on where its clip was. A process that dies, or a device that reboots, loses
that: the library keeps nothing on disk. To carry on mid-clip, save the position every few seconds and
start from it next time:

```kotlin
// While playing, on the main thread:
lifecycleScope.launch {
    while (true) {
        delay(2_000)
        val asset = controller.currentState.value?.asset ?: continue
        controller.videoPositionMs()?.let { prefs.save(asset.id, it) }
    }
}

// After the restart:
controller.play(clip.copy(startPositionMs = prefs.positionFor(clip.id)))
```

A clip that should instead be wherever the time of day puts it, skipping the time the screen was down,
needs no saving: give it a `timeline` (see [a video's own timeline](sync.md#a-videos-own-timeline)).
`startPositionMs` applies each time the clip is loaded, so a playlist that loops back to the clip
should play it without one. A clip with a start position is staged on its own decoder rather than
queued with `reuseDecoder`.

Native crashes inside a vendor codec, and ANRs, can't be caught in-process. Run the player in its own
process with a watchdog, as the sample app does, if that matters for your deployment.
