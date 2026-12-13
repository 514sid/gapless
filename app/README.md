# Sample app

The included sample demonstrates a production-style digital signage setup where **the player runs in a completely separate OS process** from the launcher activity.

```
app process                           :player process
+-----------------------------------------+    +------------------------------+
|  MainActivity (thin launcher)           |    |  PlayerActivity              |
|                                         |    |  GaplessPlayer composable    |
|  WatchdogService (foreground) --- bind -+----+  GaplessController           |
|  detects crash, restarts player         |    |                              |
+-----------------------------------------+    |  PlayerService               |
                                               |  (keepalive stub)            |
                                               +------------------------------+
```

## Why a separate process

- A crash in the player (ExoPlayer, WebView, Coil) cannot take down the watchdog.
- The watchdog (`WatchdogService`) is a foreground service in the main process. It holds a Binder to `PlayerService` in `:player`. When `:player` dies, `onServiceDisconnected` fires and the watchdog automatically restarts both the service and the activity.
- Android 10 and later block activity starts from the background, so the watchdog can only reopen the player if the app may draw over other apps: `adb shell appops set io.screenly.labs.gapless.sample SYSTEM_ALERT_WINDOW allow`. Without it, tapping the watchdog's notification brings the player back.
- When the system kills the main process for memory, it restarts the watchdog with its original launch extras, so the player comes back on the same playlist. Android delays that restart, by up to several minutes after repeated kills, and the main process ranks below the player when memory runs out. On a device that runs out of memory often, make the player the home app instead, which Android restarts at once.
- `PlayerActivity` uses `singleInstance` launch mode, so only one player instance ever exists.
- `MainActivity` immediately calls `finish()` after starting the watchdog. It has no logic of its own.

## Running the sample

The app plays generated test media from `app/src/main/assets/samples/`: clips with an on-screen timer, frame counter and first and last frame markers, still images, a web page, and deliberately broken files. Pick a playlist with a launch extra:

```sh
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --es playlist codecs
```

`samples/README.md` lists every asset and playlist, the other extras (volume, device clock overlay), and how to regenerate the media.

## Missing debug logs

Some locked-down devices (e.g. Fire TV) ship with
`persist.log.tag = I`, which raises the global logcat level to `INFO` and drops every `Log.d` call. Playback
still runs; the debug logs are just filtered. Whitelist the tag to see them:

```sh
adb shell setprop log.tag.GaplessPlayer VERBOSE   # app sample tag; lasts until reboot
```
