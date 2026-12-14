#!/usr/bin/env python3
"""Summarizes a soak run written by soak.sh.

    python3 samples/soak/report.py soak-20261122-2110

Reads samples.csv, logcat.txt and events.txt from the run directory and the asset list from the
sample app's samples.json, and prints a Markdown summary: the mode the run was in, restarts and
reboots, playback events per asset, unexpected errors, what the video engine had to do (hard cuts,
decoders taken or refused, retries, stalls), the hold at each video cut, and how memory, threads
and open files moved over the run.

With two players the sample app names the player in front of each line ("[left] Started: ..."). The
counts add the players up, and the hold at a cut is worked out inside each player.
"""

import csv
import json
import os
import re
import statistics
import sys
from collections import Counter, defaultdict
from datetime import datetime

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
MANIFEST = os.path.join(ROOT, "app", "src", "main", "assets", "samples", "samples.json")
WARMUP_S = 600  # Memory trends skip the first ten minutes, while caches fill.

LINE = re.compile(r"^(\d\d-\d\d) (\d\d:\d\d:\d\d\.\d+) ([VDIWEF])/([^(]+)\(\s*(\d+)\): (.*)$")
LOG_SILENCE_S = 30  # at least twice the longest asset, so only a log with gaps has one
STARTED = re.compile(r"Started: (\S+) \[[^\]]+\], began (-?\d+)ms before this event")
NAMED_PLAYER = re.compile(r"^\[(\w+)\] (.*)$")  # "[left] Started: ..." with two players
SLOT_ERROR = re.compile(r"^Slot \d+ \(([^)]*)\): (ERROR_CODE_\w+)")
LIMIT = re.compile(r"^DecoderLimitReached: (\S+), limit (\d+), (not played|played over the limit)")
HARD_CUT = re.compile(r"^Slot \d+ \(([^)]*)\): hard cut: (.*)$")  # one line per hard cut, with its cause
OVER_LIMIT_ERROR = "No video decoder is free"  # the error that follows a clip refused by the limit
# Errors that mean the device has no decoder for the clip, which is the hardware's doing.
NO_DECODER = re.compile(r"No decoder on this device|FORMAT_UNSUPPORTED|EXCEEDS_CAPABILITIES|format_supported=NO")
# ActivityManager kills that the test asked for ("am start -S", force-stop) or that aren't about memory.
OWN_KILL = re.compile(r"\): (stop |force stop|remove task|crash|anr|bg anr|user request)", re.I)

# What the video engine logs when it has to do something about the device. (text in the line, label)
ENGINE_EVENTS = [
    ("trying hard cuts", "Second decoder failed to open; hard cuts on trial"),
    ("keeping hard cuts", "Confirmed the device can't run two decoders; hard cuts kept"),
    ("switching to hard cuts", "Playing clip lost its decoder twice in a row; hard cuts kept"),
    ("next cut is a hard cut", "Playing clip lost its decoder; one hard cut"),
    ("Back to seamless cuts", "Hard cuts dropped again"),
    ("decoder given to another player", "Staged clip's decoder taken by another player"),
    ("Playback stalled", "Stalls (clip stopped advancing)"),
    ("off its timeline; seeking", "Seeks to get back on a timeline"),
    ("no more speed-ups", "Clips that stalled when sped up"),
    ("Media3 threw on the playback thread", "Exceptions on a playback thread"),
]


def parse_time(day, clock, year):
    return datetime.strptime(f"{year}-{day} {clock}", "%Y-%m-%d %H:%M:%S.%f").timestamp()


def slope_per_hour(points):
    """Least-squares slope of (seconds, value) points, in value per hour."""
    if len(points) < 3:
        return None
    xs = [p[0] for p in points]
    ys = [p[1] for p in points]
    mx, my = statistics.fmean(xs), statistics.fmean(ys)
    den = sum((x - mx) ** 2 for x in xs)
    if den == 0:
        return None
    return sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / den * 3600


def run_length(run):
    """Seconds between the script's "soak start" and "soak end" lines, or None for a run cut short."""
    stamps = {}
    path = os.path.join(run, "events.txt")
    for l in open(path) if os.path.exists(path) else []:
        m = re.match(r"(\S+ \S+) soak (start|end)", l)
        if m:
            stamps[m.group(2)] = datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S").timestamp()
    return stamps["end"] - stamps["start"] if len(stamps) == 2 else None


def summarize(run):
    """Returns the Markdown summary of a run and its figures as a dict, for samples/check."""
    manifest = json.load(open(MANIFEST))
    assets = {a["id"]: a for a in manifest["assets"]}
    broken = {a["id"] for a in manifest["assets"] if a.get("broken")}

    rows = list(csv.DictReader(open(os.path.join(run, "samples.csv"))))
    reachable = [r for r in rows if r["uptime_s"]]
    year = datetime.fromtimestamp(int(rows[0]["time"])).year if rows else datetime.now().year

    # Reboots: uptime going down. Player restarts: a new process id.
    reboots, restarts, last_up, last_pid = 0, 0, None, None
    for r in reachable:
        up = int(r["uptime_s"])
        if last_up is not None and up < last_up:
            reboots += 1
        last_up = up
        if r["player_pid"]:
            if last_pid and r["player_pid"] != last_pid:
                restarts += 1
            last_pid = r["player_pid"]
    unreachable = len(rows) - len(reachable)
    no_player = sum(1 for r in reachable if not r["player_pid"])
    off_screen = sum(1 for r in reachable if r.get("on_screen") == "0")

    started, errors, preload_errors, missed = Counter(), defaultdict(Counter), defaultdict(Counter), Counter()
    crashes, anrs, lmk_kills = [], 0, Counter()
    engine, retries, hard_cuts = Counter(), defaultdict(Counter), Counter()
    over_limit, refused, limit = Counter(), Counter(), None
    no_decoder = Counter()  # assets the device has no decoder for
    plane = Counter()
    fatal_at = None  # A FATAL EXCEPTION line waiting for the "Process:" line that names the app.
    starts = defaultdict(list)  # player -> (start time, asset id)
    failures = defaultdict(list)  # player -> times of errors, which hold the schedule up on purpose
    ended = 0  # Ended lines: a complete log never has more of them than Started lines
    player_lines = []  # times of the library's own lines, to find stretches the log lost
    log_path = os.path.join(run, "logcat.txt")
    # A log reader that outlives its run keeps appending whatever the device plays next. The run's
    # length is known from the script's own start and end lines, so the log is cut off there,
    # counted from the log's first line, since the device's clock needn't match the computer's.
    length, log_start = run_length(run), None
    for line in open(log_path, errors="replace") if os.path.exists(log_path) else []:
        m = LINE.match(line.rstrip("\n"))
        if not m:
            continue
        day, clock, level, tag, _, msg = m.groups()
        if length is not None:
            at = parse_time(day, clock, year)
            log_start = at if log_start is None else log_start
            if at > log_start + length + 5:
                break
        tag = tag.strip()
        if tag == "GaplessPlayer":
            player_lines.append(parse_time(day, clock, year))
            if "Ended: " in msg:
                ended += 1
            side = ""
            named = NAMED_PLAYER.match(msg)
            if named:
                side, msg = named.groups()
            s = STARTED.search(msg)
            lim = LIMIT.match(msg)
            if s:
                started[s.group(1)] += 1
                starts[side].append((parse_time(day, clock, year) - int(s.group(2)) / 1000, s.group(1)))
            elif lim:
                limit = int(lim.group(2))
                (refused if lim.group(3) == "not played" else over_limit)[lim.group(1)] += 1
            elif msg.startswith("Error on "):
                failures[side].append(parse_time(day, clock, year))
                aid, _, text = msg[len("Error on "):].partition(": ")
                # A clip the decoder limit refused is counted there, not as a playback error.
                if NO_DECODER.search(text):
                    no_decoder[aid] += 1
                elif not text.startswith(OVER_LIMIT_ERROR):
                    errors[aid][text[:80]] += 1
            elif msg.startswith("PreloadError on "):
                failures[side].append(parse_time(day, clock, year))
                aid, _, text = msg[len("PreloadError on "):].partition(": ")
                if NO_DECODER.search(text):
                    no_decoder[aid] += 1
                else:
                    preload_errors[aid][text[:80]] += 1
            elif msg.startswith("PreloadMissed: "):
                missed[msg.split()[1]] += 1
        elif tag == "GaplessVideo":
            hard_cut = HARD_CUT.match(msg)
            if hard_cut:
                hard_cuts[hard_cut.group(2)] += 1
            slot_error = SLOT_ERROR.match(msg)
            if slot_error:
                # Every error a player reported, most of which the engine retried without the host
                # hearing of it. The ones it gave up on are in the playback table as well.
                retries[slot_error.group(2).replace("ERROR_CODE_", "")][slot_error.group(1)] += 1
            for text, label in ENGINE_EVENTS:
                if text in msg:
                    engine[label] += 1
                    break
        elif tag == "vsyncbridge":
            if "MS_Video_Disp_Open" in msg:
                plane["opened"] += 1
            elif "MS_Video_Disp_Close" in msg:
                plane["closed"] += 1
        elif tag == "AndroidRuntime" and "FATAL EXCEPTION" in msg:
            fatal_at = f"{day} {clock}"
        elif tag == "AndroidRuntime" and fatal_at and msg.startswith("Process: "):
            if msg.startswith("Process: io.screenly.labs.gapless"):  # Other apps crash too.
                crashes.append(fatal_at)
            fatal_at = None
        elif tag == "ActivityManager" and "ANR in io.screenly.labs.gapless" in msg:
            anrs += 1
        elif ("lowmemorykiller" in tag or tag == "lmkd" or tag == "ActivityManager") \
                and "io.screenly.labs.gapless" in msg and ("Kill" in msg or "kill" in msg) \
                and not (tag == "ActivityManager" and OWN_KILL.search(msg)):
            lmk_kills["player" if ":player" in msg else "main"] += 1

    # The hold at a video cut: how long after a clip's scheduled end the next one began. Cuts with
    # a failure in between are left out: the schedule waits a second before skipping on purpose.
    # Each player runs its own schedule, so a clip is followed by the next start in its own player.
    # The player logs every few seconds while it plays. A silence much longer than any asset means
    # the device's log dropped lines (a small buffer, pruned in favour of chattier services), and a
    # cut across it would read as a long hold.
    longest = max((x.get("durationMs") or 0 for x in assets.values()), default=0) / 1000
    silence_s = max(LOG_SILENCE_S, 2 * longest)
    silences = [(a, b) for a, b in zip(player_lines, player_lines[1:]) if b - a > silence_s]
    holds = []
    for side, side_starts in starts.items():
        side_starts.sort()
        side_failures = sorted(failures[side])
        for (t0, a0), (t1, a1) in zip(side_starts, side_starts[1:]):
            asset = assets.get(a0)
            # A cut into a broken asset says nothing about cuts: a clip that fails as it starts is
            # retried first, which holds the cut up.
            if not asset or a0 in broken or a1 in broken or not asset["mimeType"].startswith("video/"):
                continue
            if any(t0 < f < t1 for f in side_failures):
                continue
            if any(a < t1 and b > t0 for a, b in silences):
                continue
            hold = (t1 - t0) * 1000 - asset["durationMs"]
            if -500 < hold < 60_000:  # Outside that, playback was interrupted, not cut.
                holds.append(hold)

    # How the app was launched, from the script's own first line.
    mode = None
    events = os.path.join(run, "events.txt")
    if os.path.exists(events):
        for l in open(events):
            m = re.search(r"soak start: .*?device (\S+), playlist (\S+), extras: (.*)$", l.strip())
            if m:
                mode = m.groups()
                break

    hours = (int(rows[-1]["time"]) - int(rows[0]["time"])) / 3600 if len(rows) > 1 else 0
    out = []
    p = out.append
    p(f"# Soak run {os.path.basename(run.rstrip('/'))}")
    p("")
    p(f"{hours:.1f} hours, {len(rows)} samples, {sum(started.values())} assets started.")
    p("")
    if mode:
        device, playlist, extras = mode
        sides = sorted(l for l in starts if l)
        p(f"Device `{device}`, playlist `{playlist}`, launched with `{extras or 'no extras'}`"
          + (f". Players: {', '.join(sides)}." if sides else "."))
        p("")
    p("## Stability")
    p("")
    p(f"- Device reboots: {reboots}")
    p(f"- Player process restarts: {restarts}")
    p(f"- Samples with the device unreachable: {unreachable}; with no player running: {no_player}"
      + (f"; with the player not on screen: {off_screen}" if "on_screen" in rows[0] else ""))
    p(f"- Crashes (FATAL EXCEPTION): {len(crashes)}" + (f", at {', '.join(crashes[:10])}" if crashes else ""))
    p(f"- ANRs: {anrs}; low-memory kills of the player process: {lmk_kills['player']}, "
      f"of the main process (launcher and watchdog): {lmk_kills['main']}")
    lost = sum(b - a for a, b in silences)
    if silences or ended > sum(started.values()):
        p(f"- The device's log lost lines: {len(silences)} silences of the player over {silence_s:.0f} s, "
          f"{lost / 60:.0f} minutes in all, and {ended} Ended lines against {sum(started.values())} Started. "
          "Counts below are low, and cuts across a silence are left out of the holds. Raise the buffer "
          "with `adb logcat -G 16M` (soak.sh does) and check `adb logcat -S` for pruning.")
    launch_failures = []
    if os.path.exists(events):
        launch_failures = [l.strip().split("launch failed: ", 1)[1] for l in open(events) if "launch failed: " in l]
        if launch_failures:
            p(f"- Launches the device refused: {len(launch_failures)}, first: {launch_failures[0]}")
        notable = [l.strip() for l in open(events) if "relaunch" in l or "unreachable" in l]
        if notable:
            p(f"- Script events: {len(notable)}, first: {notable[0]}")
    p("")

    p("## Playback")
    p("")
    p("| Asset | Started | Errors | Preload errors | Preload missed |")
    p("| --- | --- | --- | --- | --- |")
    for aid in sorted(set(started) | set(errors) | set(preload_errors) | set(missed)):
        mark = " (broken)" if aid in broken else ""
        p(f"| `{aid}`{mark} | {started[aid]} | {sum(errors[aid].values())} | "
          f"{sum(preload_errors[aid].values())} | {missed[aid]} |")
    p("")
    unexpected = {a: c for a, c in list(errors.items()) + list(preload_errors.items()) if a not in broken and c}
    if unexpected:
        p("Unexpected errors on working assets:")
        p("")
        for aid, msgs in unexpected.items():
            for text, n in msgs.most_common(3):
                p(f"- `{aid}` x{n}: {text}")
    else:
        p("No errors on working assets.")
    if no_decoder:
        p("")
        p("No decoder on this device for: " + ", ".join(f"`{a}` x{n}" for a, n in no_decoder.most_common()) + ".")
    p("")

    p("## Video engine")
    p("")
    if hard_cuts:
        causes = ", ".join(f"{cause} x{n}" for cause, n in hard_cuts.most_common())
        p(f"- Hard cuts: {sum(hard_cuts.values())} ({causes})")
    if engine:
        for _, label in ENGINE_EVENTS:
            if engine[label]:
                p(f"- {label}: {engine[label]}")
    elif not hard_cuts:
        p("- No hard cuts, lost decoders, stalls or timeline seeks.")
    if retries:
        p("- Errors a player reported, most of them retried without the host hearing of it:")
        for code, by_asset in sorted(retries.items(), key=lambda kv: -sum(kv[1].values())):
            top = ", ".join(f"`{a}` x{n}" for a, n in by_asset.most_common(3))
            p(f"  - {code}: {sum(by_asset.values())} ({top})")
    if over_limit or refused:
        p(f"- Decoder limit of {limit}: {sum(over_limit.values())} clips played over it, "
          f"{sum(refused.values())} refused"
          + (f" ({', '.join(f'`{a}` x{n}' for a, n in refused.most_common(3))})" if refused else ""))
    if plane:
        p(f"- Hardware video plane (MediaTek TVs): opened {plane['opened']}, closed {plane['closed']}. "
          "A close at a cut shows as a black blink; see docs/surfaceview-cuts.md.")
    p("")

    holds.sort()
    q = lambda f: holds[min(len(holds) - 1, int(f * len(holds)))]
    if holds:
        p("## Hold at video cuts")
        p("")
        p(f"{len(holds)} cuts: median {q(0.5):.0f} ms, 95th percentile {q(0.95):.0f} ms, "
          f"99th {q(0.99):.0f} ms, worst {holds[-1]:.0f} ms. "
          f"Over 1 second: {sum(1 for h in holds if h > 1000)}.")
        p("")

    p("## Resources")
    p("")
    p("Trends skip the first 10 minutes and are least-squares slopes over the rest.")
    p("")
    p("| Measure | First | Last | Max | Trend per hour |")
    p("| --- | --- | --- | --- | --- |")
    t0 = int(rows[0]["time"]) if rows else 0
    for col, label, unit in [
        ("pss_kb", "Player memory (PSS)", "MB"), ("java_kb", "Java heap", "MB"),
        ("native_kb", "Native heap", "MB"), ("graphics_kb", "Graphics", "MB"),
        ("threads", "Threads", ""), ("fds", "Open files", ""),
        ("memavail_kb", "System free memory", "MB"), ("swapfree_kb", "Free swap", "MB"),
        ("used_pss_kb", "Memory used by all processes", "MB"), ("kernel_kb", "Memory used by the kernel", "MB"),
        ("zram_kb", "Compressed swap in RAM", "MB"),
        ("hal_rss_kb", "Hardware codec process", "MB"), ("swcodec_rss_kb", "Software codec process", "MB"),
        ("renderer_kb", "WebView renderer (RAM + swap)", "MB"),
        ("load1", "Load average", ""),
    ]:
        pts = [(int(r["time"]) - t0, float(r[col])) for r in rows if r.get(col)]
        if not pts:
            continue
        div = 1024 if unit == "MB" else 1
        fmt = (lambda v: f"{v / div:.1f} {unit}".strip()) if unit else (lambda v: f"{v:g}")
        trend = slope_per_hour([pt for pt in pts if pt[0] >= WARMUP_S])
        trend_s = "n/a" if trend is None else (f"{trend / div:+.2f} {unit}".strip() if unit else f"{trend:+.2f}")
        p(f"| {label} | {fmt(pts[0][1])} | {fmt(pts[-1][1])} | {fmt(max(v for _, v in pts))} | {trend_s} |")
    # Which processes grew: each one's memory at its first and last sample among the biggest, after
    # the warm-up. A process that left the list or died isn't counted.
    procs_path = os.path.join(run, "processes.csv")
    if os.path.exists(procs_path):
        seen = defaultdict(list)
        for r in csv.DictReader(open(procs_path)):
            if int(r["time"]) - t0 >= WARMUP_S:
                seen[r["process"]].append(int(r["pss_kb"]))
        grew = sorted(((v[-1] - v[0], name, v[0], v[-1]) for name, v in seen.items() if len(v) > 1), reverse=True)
        if grew:
            p("")
            p("Biggest processes, change after the first 10 minutes:")
            p("")
            p("| Process | First | Last | Change |")
            p("| --- | --- | --- | --- |")
            for change, name, first, last in grew[:5] + [g for g in grew[-2:] if g[0] < 0 and g not in grew[:5]]:
                p(f"| `{name}` | {first / 1024:.0f} MB | {last / 1024:.0f} MB | {change / 1024:+.0f} MB |")
    cpu = [(int(r["time"]), int(r["cpu_jiffies"]), r["player_pid"]) for r in rows if r.get("cpu_jiffies")]
    usage = [(c1 - c0) / (t1 - t0_) for (t0_, c0, p0), (t1, c1, p1) in zip(cpu, cpu[1:]) if p0 == p1 and t1 > t0_]
    if usage:
        p("")
        p(f"Player CPU: average {statistics.fmean(usage):.0f}% of one core, highest interval {max(usage):.0f}%.")
    mb = lambda col, pick: (pick(float(r[col]) for r in rows if r.get(col)) / 1024
                            if any(r.get(col) for r in rows) else None)
    facts = dict(
        hours=hours, started=sum(started.values()), reboots=reboots, restarts=restarts,
        unreachable=unreachable, no_player=no_player, off_screen=off_screen,
        crashes=len(crashes), anrs=anrs, kills=sum(lmk_kills.values()),
        unexpected=sum(sum(c.values()) for c in unexpected.values()),
        missed=sum(missed.values()), engine=dict(engine), hard_cuts=dict(hard_cuts), no_decoder=sorted(no_decoder),
        launch_failures=launch_failures,
        retried=sum(sum(c.values()) for c in retries.values()),
        over_limit=sum(over_limit.values()), refused=sum(refused.values()),
        plane_closed=plane["closed"],
        cuts=len(holds), hold_median=q(0.5) if holds else None, hold_p95=q(0.95) if holds else None,
        hold_worst=holds[-1] if holds else None,
        peak_memory_mb=mb("pss_kb", max), least_free_memory_mb=mb("memavail_kb", min),
    )
    return "\n".join(out), facts


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    print(summarize(sys.argv[1])[0])


if __name__ == "__main__":
    main()
