#!/usr/bin/env python3
"""Turns a folder written by check.sh into a pass or fail report.

    python3 samples/check/check.py check-quick-20261210-1700

Each scenario folder is a short soak run, read with ../soak/report.py. A scenario fails on
anything that means the library didn't play what it was given: a crash, an ANR, the app killed or
restarted, an error on a working asset, a stalled clip. It gets a warning for what a device may
simply not manage: hard cuts, late cuts, clips over the decoder limit.
"""

import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "soak"))
from report import ENGINE_EVENTS, summarize  # noqa: E402

LABEL = {text: label for text, label in ENGINE_EVENTS}
LATE_CUT_MS = 500  # A cut whose 95th percentile hold is over this is visibly late.


def judge(f, flags):
    """Returns (failures, warnings) for one scenario's figures."""
    fail, warn = [], []
    engine = lambda text: f["engine"].get(LABEL[text], 0)
    if f["launch_failures"]:
        fail.append(f"the device refused to launch the app: {f['launch_failures'][0]}")
    elif f["started"] == 0 and "no-starts" not in flags:
        fail.append("nothing started playing")
    if f["crashes"]:
        fail.append(f"{f['crashes']} crashes")
    if f["anrs"]:
        fail.append(f"{f['anrs']} ANRs")
    if f["kills"]:
        fail.append(f"killed for low memory {f['kills']} times")
    if f["restarts"] or f["reboots"]:
        fail.append(f"{f['restarts']} player restarts, {f['reboots']} reboots")
    if f["unexpected"]:
        fail.append(f"{f['unexpected']} errors on working assets")
    if engine("Playback stalled"):
        fail.append(f"{engine('Playback stalled')} stalled clips")
    if engine("Media3 threw on the playback thread"):
        fail.append("exceptions on a playback thread")
    if f["refused"]:
        fail.append(f"{f['refused']} clips refused by the decoder limit")

    if f["no_decoder"]:
        warn.append(f"the device has no decoder for: {', '.join(f['no_decoder'])}")
    if f["no_player"] or f["off_screen"] or f["unreachable"]:
        warn.append(f"samples without the player: {f['no_player']} not running, "
                    f"{f['off_screen']} off screen, {f['unreachable']} device unreachable")
    if engine("Second video decoder failed to open") or engine("staged decoder drew nothing"):
        warn.append("a second video decoder failed beside a playing one; if it keeps happening, the app should lower maxVideoDecoders")
    elif engine("next cut is a hard cut"):
        warn.append("some cuts were hard cuts")
    elif f.get("hard_cuts"):
        causes = ", ".join(f"{cause} x{n}" for cause, n in sorted(f["hard_cuts"].items(), key=lambda kv: -kv[1]))
        warn.append(f"{sum(f['hard_cuts'].values())} hard cuts ({causes})")
    if engine("decoder given to another player"):
        warn.append(f"{engine('decoder given to another player')} staged clips lost their decoder to another player")
    if f["over_limit"]:
        warn.append(f"{f['over_limit']} clips played over the decoder limit")
    if f["hold_p95"] is not None and f["hold_p95"] > LATE_CUT_MS:
        warn.append(f"late cuts: 95th percentile {f['hold_p95']:.0f} ms, worst {f['hold_worst']:.0f} ms")
    if f["missed"]:
        warn.append(f"{f['missed']} assets weren't ready at their turn")
    if f["plane_closed"]:
        warn.append(f"the hardware video plane closed {f['plane_closed']} times; watch the cuts for a black blink")
    return fail, warn


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    out = sys.argv[1]
    device = dict(l.rstrip("\n").split("=", 1) for l in open(os.path.join(out, "device.txt")) if "=" in l)
    rows, details, failed, warned = [], [], 0, 0
    for line in open(os.path.join(out, "scenarios.txt")):
        name, minutes, playlist, extras, flags = line.rstrip("\n").split("|")
        run = os.path.join(out, name)
        if not os.path.exists(os.path.join(run, "samples.csv")):
            rows.append(f"| {name} | FAIL | | | | |")
            details.append(f"- {name}: didn't run; see `{name}.out`")
            failed += 1
            continue
        text, f = summarize(run)
        if not os.path.exists(os.path.join(run, "summary.md")):
            open(os.path.join(run, "summary.md"), "w").write(text + "\n")
        fail, warn = judge(f, flags.split(","))
        failed += bool(fail)
        warned += bool(warn) and not fail
        hold = "n/a" if f["hold_median"] is None else f"{f['hold_median']:.0f} / {f['hold_p95']:.0f} ms"
        memory = "n/a" if f["peak_memory_mb"] is None else f"{f['peak_memory_mb']:.0f} MB"
        rows.append(f"| {name} | {'FAIL' if fail else 'warn' if warn else 'pass'} | {f['started']} | "
                    f"{f['cuts']} | {hold} | {memory} |")
        details.append(f"- {name}: `--es playlist {playlist} {extras}`, {minutes} min")
        details += [f"  - FAIL: {x}" for x in fail] + [f"  - warning: {x}" for x in warn]

    verdict = "FAIL" if failed else "PASS with warnings" if warned else "PASS"
    print(f"# Device check ({device.get('tier', '?')}): {verdict}")
    print()
    print(f"{device.get('model', '?')}, Android {device.get('android', '?')}, chipset "
          f"{device.get('chipset', '?')}, {device.get('memory_mb', '?')} MB of memory, display "
          f"{device.get('display', '?')}. Library at {device.get('commit', '?')}, {device.get('date', '?')}.")
    print()
    print("| Scenario | Result | Assets started | Video cuts | Hold at cuts (median / 95th) | Peak player memory |")
    print("| --- | --- | --- | --- | --- | --- |")
    print("\n".join(rows))
    print()
    print("\n".join(details))
    print()
    print("The hold at a cut is how long after a clip's scheduled end the next asset began. "
          "Each scenario's folder has its full `summary.md` and `logcat.txt`.")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
