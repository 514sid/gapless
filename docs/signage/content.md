# Preparing content

Most playback problems in the field start with a file the device was never going to play well. A player that checks or transcodes content before it reaches a screen avoids them. This page is what to aim for, and what to check.

## Video

Aim for this, which every device we've tested plays seamlessly:

- H.264 High or HEVC Main, 1920x1080, 25, 30, 50 or 60 fps.
- AAC at 48 kHz for sound, or no audio track for silent content. A muted clip with an audio track still plays fine, since the library doesn't select its audio, but an unneeded track wastes bandwidth.
- A keyframe every one or two seconds. It keeps seeks cheap, and synced playback seeks to correct drift.
- MP4 for H.264 and HEVC, WebM for VP9.

What to watch for:

- **4K needs checking per device and per codec.** A decoder declares the sizes, frame rates, profiles and levels it takes, and the library refuses what it doesn't declare. A Xiaomi TV Stick 4K plays 4K HEVC but refuses 4K H.264, because its H.264 decoder declares 1080p. It also refuses cinema 4K (4096x2160) HEVC, because its HEVC decoder declares 3840 wide at most. HEVC is the safer codec for 4K.
- **AV1 isn't everywhere.** The Fire, Xiaomi and TCL devices decode it at 1080p; RK3528 and Allwinner H616 boxes don't.
- **Frame rates above the display's.** A 60 fps clip on a display mode at 30 Hz, or 120 fps on 60 Hz, shows only the frames the display has refreshes for. That isn't a fault, but it wastes decoding. Don't use 120 fps for signage.
- **Above 4K** plays only where the device declares it, and two decoders that size at once are beyond nearly all of them.
- **Sound-only files** (an MP3 given as a video) play over the asset's background colour. If that isn't what you meant, filter them out. Background music and announcements belong on a `GaplessAudio` channel instead, which plays them apart from the screen. See [Background audio](../reference/audio.md).

### Encode every clip alike

This is the best thing you can do for cut quality. Encode every video in a playlist with the same codec, profile, size and frame rate, and the same audio codec, sample rate and channels. Then turn on `reuseDecoder`.

With `reuseDecoder = true`, a clip encoded exactly like the one on screen is queued behind it on the same decoder. No second decoder starts, and the next clip follows the last frame of the one before with nothing in between. A clip encoded differently is staged on a second decoder as usual, so the setting is safe with a mixed playlist; it just doesn't help there.

How much it helps depends on the device:

- **A device that can run two decoders** cuts seamlessly between mixed formats anyway. Encoding alike still helps a little: the outgoing clip's last frame no longer holds past its time, and fewer of the new clip's first frames go missing.
- **A device that needs hard cuts** gains the most. Normally each cut holds the last frame for about a quarter of a second while the next decoder opens. With clips encoded alike and `reuseDecoder`, there is no new decoder to open, and the cut is as clean as on the best device.

Measured on TextureView, six cuts each, on 2026-12-12:

| Device | Mixed formats, two decoders | Alike, two decoders | Alike, `reuseDecoder` | Hard cuts | Hard cuts with `reuseDecoder`, alike |
| --- | --- | --- | --- | --- | --- |
| TCL Android TV (MediaTek T56) | 50 ms, 8 | 50 ms, 2 | 0 ms, 1 | 317 ms, 2 | 0 ms, 1 |
| Xiaomi TV Stick 4K | 50 ms, 5 | 33 ms, 1 | 0 ms, 0 | 284 ms, 1 | 0 ms, 0 |
| Fire TV Stick 4K | 50 ms, 7 | 50 ms, 1 | 0 ms, 2 | 317 ms, 2 | not measured |

The first number is how long the outgoing clip's last frame stayed up beyond its own duration (95th percentile); the second is the most frames of the new clip that never showed in its first half second, at any cut.

Streams (HLS, DASH, RTSP), clips with other request headers, a change between sound and muted, and clips played by a trigger long before the current one ends don't queue; see [Reusing one decoder](../reference/players.md#reusing-one-decoder).

One way to encode alike, with ffmpeg:

```bash
ffmpeg -i in.mov -c:v libx264 -profile:v high -pix_fmt yuv420p -vf scale=1920:1080 -r 30 -g 30 \
  -c:a aac -ar 48000 -ac 2 -movflags +faststart out.mp4
```

`-movflags +faststart` puts the index at the front, so a file played over HTTP can start before it has downloaded. `-g 30` puts a keyframe every second, which keeps seeks cheap.

Transcode at upload, in your content pipeline, rather than hoping users export alike: a player that receives a file it didn't make can't fix it.

## Images

- JPEG, PNG, WebP, GIF, animated WebP and SVG all play. Images are decoded at the player's size, so a large photo costs decode time but not memory, and an 8000x6000 JPEG plays.
- A GIF or animated WebP loops by its own count, or by the asset's `animationLoops`. `Completed` comes when it stops.
- EXIF rotation is applied.
- Very wide or tall images are scaled to at most 4096 pixels on their long side before display.

## Pages

- Give a page a fixed viewport (`viewportWidth`, `viewportHeight`) if it was designed for one screen size, so it lays out the same on every device. See [Laying a page out at its own size](../reference/web.md#laying-a-page-out-at-its-own-size).
- The page gets the WebView's own user agent, so some sites serve their mobile layout. Set `userAgent` if you need the desktop one.
- A page that loads data before it's presentable can say when it's ready; see [Showing a page only when it is ready](../reference/web.md#showing-a-page-only-when-it-is-ready).
- A page that plays its own video uses a decoder too, which counts against the device even though the library doesn't manage it.
- An overlay page (lower third, clock, ticker) sets no background on `html` and `body` and is played with a fully transparent `backgroundColor`, so whatever is beneath it shows through, such as another player under it in a `Box`. See `backgroundColor` under [`GaplessAsset`](../reference/assets.md).
- Video with transparency has to play inside such a page, as a WebM with VP9 alpha in a `<video>` tag. A video asset is always opaque, whatever it was encoded with.

## App content

- Text and data the app already has, such as a clock, a queue, prices or a menu, are cheaper as a `GaplessAsset.Content` composable than as a page: no WebView or page load, which matters most on sticks with 1 to 2 GB of memory.
- Use a page instead when the content comes from a CMS as HTML, or needs to change without an app update.
- A `Content` asset replayed in a layout with the same `id`, `revision`, placement and background stays on screen, even if its composable was built afresh. Bump `revision` to swap in a new composable. See [App content](../reference/assets.md#app-content).

## TV inputs

- An HDMI input shows as a `GaplessAsset.Input` on TVs whose maker provides a TV input service. Check `TvInputManager.getTvInputList` on the target model before planning a layout around one; sticks and boxes have none.
- It's drawn beneath everything else in the window, other players included, so put pages and images around it or over it, never under it.
- Turn HDMI-CEC off on the device feeding the input. Otherwise it can switch the TV to its own input app and push your app off the screen. See [TV inputs](../reference/assets.md#tv-inputs).

## Live streams

- HLS and DASH play as video assets. RTSP does too, over UDP by default, falling back to TCP after about eight seconds with no video. Set `rtspTransport` to TCP where UDP is known to be filtered or lossy, so the stream doesn't wait out the fallback.
- A camera that stops sending is reconnected, with a `Recovered` for each try, and reported with `PlaybackError` once retries run out.
- RTSP audio Media3 can't read, such as Opus from many cameras, is dropped and the video plays.
