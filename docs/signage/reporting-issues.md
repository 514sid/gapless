# Reporting a problem

Most playback problems depend on the device: its decoders, its memory, its display, its WebView. A report that says which device and what the library logged can usually be looked into the same day. One without them usually starts with a week of questions.

## What to send

1. **The device report.** Run `samples/check/device-report.sh` (below) and attach the archive. It has the device's model, chip and Android version, its memory, display modes, video decoders and what each declares, the WebView version, your app's version and memory, and the logs.
2. **The library version** you build with, and whether the problem is new since an upgrade.
3. **What you saw.** Black screen, frozen picture, a stutter, a crash, the wrong asset, a late cut. Say when, to the minute if you can, so it can be found in the logs.
4. **The config.** Your `GaplessVideoConfig`, `GaplessWebConfig` and `GaplessDecoders` limits, and how many players play what.
5. **The assets.** The files or URLs that misbehaved, or a description: codec, size, frame rate, audio, container. A file that reproduces it is the most useful thing you can send. If you can't share it, `ffprobe -show_streams file` output is the next best.
6. **Your events.** The `GaplessEvent`s around the problem, with their timestamps. Log every event your controller sends; they say what the library saw. A `Recovered` or `PreloadMissed` before a problem is often the cause.
7. **Whether the sample app shows it.** If the sample app plays the same files the same way on the same device, the problem is in the library or the device. If it doesn't, compare what your app does differently. `samples/README.md` lists the sample's launch options.
8. **A screen recording**, for anything visual: a black or green frame, a stale picture, a wrong size. Logs can't see what's on screen. `samples/check/record.sh` records 30 seconds.

## The device report

```bash
samples/check/device-report.sh --verbose          # turns the library's debug logs on
# reproduce the problem
samples/check/device-report.sh com.example.player   # your app's package
```

With several devices connected, set `ANDROID_SERIAL` first. Many devices drop debug logs, so run it with `--verbose` before reproducing the problem. That setting lasts until the device reboots. Then run it again, with your app's package, soon after the problem: the device keeps only the last few minutes to hours of logs.

It writes `device-report-<model>-<date>.tar.gz`, containing:

| File | Holds |
| --- | --- |
| `device.txt` | maker, model, chip, Android version and build, uptime, CPU |
| `memory.txt` | total and free memory, swap, video memory pools where the kernel shows them, storage |
| `display.txt` | display modes, refresh rates, HDR, and the window size apps get |
| `decoders.txt` | every decoder, and the sizes, frame rates and profiles each declares |
| `media_codecs/` | the device's codec configuration files |
| `webview.txt` | the WebView package and version |
| `power.txt` | sleep and screensaver settings, what's on top, the device owner |
| `app.txt` | your app's version and the memory of each of its processes |
| `gapless.txt` | the library's log lines, to read first |
| `logcat.txt`, `crashes.txt` | the whole system log, and the crash log |

The script reads only what adb can read without root. It leaves out the serial number, network addresses and accounts. The system log can hold other apps' messages and the URLs your app played, so read `logcat.txt` before posting it publicly. If it has anything you can't share, pass `--no-logs` and send `gapless.txt` from a run without it, or the library's lines from your own logging.

## Without adb

On a device in the field, where adb isn't available, have your app collect the same things:

- `Build.MANUFACTURER`, `Build.MODEL`, `Build.SOC_MODEL` (Android 12 and later), `Build.VERSION.RELEASE`.
- `ActivityManager.getMemoryInfo()`: total, available, and the low-memory threshold.
- The display's modes from `DisplayManager`.
- The decoders from `MediaCodecList(MediaCodecList.ALL_CODECS)`, with `getCapabilitiesForType()` for each video type.
- `WebView.getCurrentWebViewPackage()`.
- Every `GaplessEvent`, with its timestamp, in a ring buffer you can upload.

`GaplessDiagnostics` (opt-in, `@OptIn(GaplessDiagnosticsApi::class)`) gives per-frame and per-cut detail if the events aren't enough. It's what the device scenarios measure with.

## Where

Open an issue at [github.com/Screenly-Labs/gapless/issues](https://github.com/Screenly-Labs/gapless/issues). The bug template asks for the above.
