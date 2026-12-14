#!/usr/bin/env python3
"""Runs the playback scenarios on a device, reports what they measured, and compares the numbers
with the device's baseline.

  devicetest/run.py                      every scenario
  devicetest/run.py --quick              the quick set only
  devicetest/run.py --only same_texture,fast_surface
  devicetest/run.py --save-baseline      also save this run as the device's baseline
  devicetest/run.py --publish            also write the device's page in docs/devices/

The device is the one adb picks: set ANDROID_SERIAL when several are attached. Writes
devicetest-results/<device>-<time>/ with report.md and one JSON file per scenario.

Baselines are local to this computer (devicetest/baselines/, git-ignored), one per device model,
Android version and firmware build. A device with no baseline here is compared with its published
page in docs/devices/, if it has one, as a warning only. See docs/device-scenarios.md.
"""

import argparse
import datetime
import hashlib
import statistics
import io
import json
import os
import re
import subprocess
import sys
import tarfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PACKAGE = "io.screenly.labs.gapless.devicetest"
RUNNER = f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS = f"{PACKAGE}.Scenarios"
DEVICE_PAGES = os.path.join(ROOT, "docs/devices")
APK = os.path.join(ROOT, "devicetest/build/outputs/apk/debug/devicetest-debug.apk")
TEST_APK = os.path.join(ROOT, "devicetest/build/outputs/apk/androidTest/debug/devicetest-debug-androidTest.apk")

# The columns of the report, in order: summary key, heading, decimals.
COLUMNS = [
    ("cut_late_p50_ms", "late p50", 0),
    ("cut_late_p95_ms", "late p95", 0),
    ("cut_freeze_extra_p95_ms", "freeze p95", 0),
    ("cut_lost_frames_max", "lost max", 0),
    ("cut_skipped_frames_max", "skipped max", 0),
    ("stutters_per_min", "stutters/min", 1),
    ("not_shown_per_min", "unshown/min", 1),
    ("drop_run_max", "drop run max", 0),
    ("drop_bursts_per_min", "bursts/min", 1),
    ("shown_fps_shortfall_max", "fps shortfall", 2),
    ("decoder_dropped_per_min", "dropped/min", 1),
    ("cut_ui_stall_p95_ms", "UI stall p95", 0),
]

# How much worse than the baseline a number may get before it's called a regression: the larger
# of an absolute margin and a share of the baseline. Timings on a TV vary by a frame or so.
def margin(key, base):
    if key in ("errors", "cuts_hard", "preload_missed", "decoders_left_open", "display_mode_changes"):
        absolute = 0.5
    elif key.endswith("_ms"):
        absolute = 34.0 if ("p95" in key or "max" in key) else 17.0
    elif key.startswith("cut_lost_frames") or key.startswith("cut_skipped_frames"):
        absolute = 1.0
    elif key == "drop_run_max":
        absolute = 2.0
    elif key.endswith("_per_min"):
        absolute = 3.0
    elif key == "shown_fps_shortfall_max":
        absolute = 0.1
    elif key == "pss_growth_kb":
        absolute = 10_000.0
    else:
        absolute = 1.0
    return max(absolute, abs(base) * 0.25)

# Numbers that describe the run rather than how well it went.
NOT_COMPARED = {"cuts"}


def adb(*args, check=True, capture=True, binary=False):
    result = subprocess.run(["adb", *args], capture_output=capture, check=False)
    if check and result.returncode != 0:
        sys.exit(f"adb {' '.join(args)} failed: {result.stderr.decode(errors='replace').strip()}")
    return result.stdout if binary else result.stdout.decode(errors="replace")


def prop(name):
    return adb("shell", "getprop", name).strip()


def slug(text):
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")


def build():
    print("Building the scenario app")
    gradle = os.path.join(ROOT, "gradlew")
    result = subprocess.run([gradle, "-q", ":devicetest:assembleDebug", ":devicetest:assembleDebugAndroidTest"], cwd=ROOT)
    if result.returncode != 0:
        sys.exit("build failed")


def install():
    for apk in (APK, TEST_APK):
        out = adb("install", "-r", "-t", apk, check=False)
        if "Success" not in out:
            sys.exit(f"installing {os.path.basename(apk)} failed: {out.strip()}")


def run_scenarios(args):
    """Runs the instrumentation, printing each scenario's outcome, and returns {name: status}."""
    cmd = ["shell", "am", "instrument", "-w", "-r"]
    if args.only:
        # A name with no test method would be skipped by the runner without a word.
        tests_file = os.path.join(ROOT, "devicetest/src/androidTest/kotlin/io/screenly/labs/gapless/devicetest/Scenarios.kt")
        known = set(re.findall(r"@Test fun (\w+)\(", open(tests_file).read()))
        unknown = [n for n in args.only.split(",") if n not in known]
        if unknown:
            sys.exit(f"no scenario test named {', '.join(unknown)}: add it to Scenarios.kt")
        cmd += ["-e", "class", ",".join(f"{TEST_CLASS}#{n}" for n in args.only.split(","))]
    else:
        cmd += ["-e", "class", TEST_CLASS]
        if args.quick:
            cmd += ["-e", "annotation", f"{PACKAGE}.Quick"]
    if args.risky:
        cmd += ["-e", "risky", "true"]
    cmd.append(RUNNER)
    statuses = {}
    messages = {}
    test = None
    stack = []
    proc = subprocess.Popen(["adb", *cmd], stdout=subprocess.PIPE, text=True, errors="replace")
    for line in proc.stdout:
        line = line.rstrip("\n")
        if line.startswith("INSTRUMENTATION_STATUS: test="):
            test = line.split("=", 1)[1]
        elif line.startswith("INSTRUMENTATION_STATUS: stack="):
            stack = [line.split("=", 1)[1]]
        elif stack and not line.startswith("INSTRUMENTATION_"):
            stack.append(line)
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            code = int(line.split(":", 1)[1])
            if code == 1:
                print(f"  {test} ...", flush=True)
                stack = []
            else:
                status = {0: "passed", -2: "failed", -3: "skipped", -4: "skipped"}.get(code, "error")
                statuses[test] = status
                if stack:
                    messages[test] = stack[0]
                print(f"  {test}: {status}" + (f": {stack[0]}" if status == "failed" and stack else ""), flush=True)
                stack = []
        elif line.startswith("INSTRUMENTATION_RESULT: shortMsg=") or line.startswith("INSTRUMENTATION_FAILED"):
            print(f"  instrumentation: {line}", flush=True)
            # The test app died: the scenario it was in never reports a status of its own.
            if test and test not in statuses:
                statuses[test] = "error"
                messages[test] = line.split("=", 1)[-1]
                print(f"  {test}: error: {messages[test]}", flush=True)
    proc.wait()
    if args.only:
        for name in args.only.split(","):
            if name not in statuses:
                statuses[name] = "error"
                messages[name] = "never ran: the test app stopped before it"
    return statuses, messages


def pull_results(out_dir):
    data = adb("exec-out", f"run-as {PACKAGE} tar cf - -C files/results .", binary=True, check=False)
    results = {}
    try:
        with tarfile.open(fileobj=io.BytesIO(data)) as tar:
            for member in tar.getmembers():
                if not member.name.endswith(".json"):
                    continue
                raw = tar.extractfile(member).read()
                name = os.path.basename(member.name)
                with open(os.path.join(out_dir, name), "wb") as f:
                    f.write(raw)
                if name.endswith(".frames.json"):
                    continue
                result = json.loads(raw)
                results[result["scenario"]] = result
    except tarfile.TarError:
        print("No results came back from the device")
    return results


def fmt(value, decimals):
    if value is None:
        return "n/a"
    return f"{value:.{decimals}f}"


def compare(results, baseline):
    """
    Each number that got worse or better than the baseline, as (scenario, key, base, now, worse).
    A number moves only beyond its margin, or beyond three times how much it spread between the
    baseline's rounds, whichever is larger.
    """
    changes = []
    for name, result in sorted(results.items()):
        base = baseline.get("scenarios", {}).get(name)
        if not base:
            continue
        spread = baseline.get("spread", {}).get(name, {})
        for key, now in result["summary"].items():
            was = base.get(key)
            if key in NOT_COMPARED or now is None or was is None:
                continue
            m = max(margin(key, was), 3 * (spread.get(key) or 0))
            if now > was + m:
                changes.append((name, key, was, now, True))
            elif now < was - m:
                changes.append((name, key, was, now, False))
    return changes


def report(device, results, statuses, messages, baseline, baseline_path, changes, published=False):
    failed = [n for n, s in statuses.items() if s in ("failed", "error")]
    regressions = [c for c in changes if c[4]]
    lines = []
    title = f"{device['manufacturer']} {device['model']}"
    lines.append(f"# Playback scenarios on {title}")
    lines.append("")
    if not statuses:
        verdict = "FAIL: no scenario ran"
    elif failed:
        verdict = f"FAIL: {len(failed)} of {len(statuses)} scenarios broke"
    elif regressions and not published:
        verdict = f"REGRESSED: {len(regressions)} numbers worse than the baseline"
    elif regressions:
        verdict = f"PASS, with {len(regressions)} numbers worse than the published run on this model"
    else:
        verdict = "PASS"
    lines.append(f"Verdict: {verdict}")
    lines.append("")
    lines.append(f"Android {device.get('release')} (API {device.get('sdk')}), {device.get('soc')}, "
                 f"{statuses and len(statuses)} scenarios, {datetime.datetime.now():%Y-%m-%d %H:%M}.")
    if baseline and published:
        lines.append(f"No baseline of this device on this computer, so compared with the run published for this model on {baseline.get('saved', '?')} at {baseline.get('commit', '?')} ({os.path.relpath(baseline_path, ROOT)}). Another unit, firmware or display can differ: read the differences as a guide.")
    elif baseline:
        lines.append(f"Compared with the baseline saved {baseline.get('saved', '?')} at {baseline.get('commit', '?')} ({os.path.relpath(baseline_path, ROOT)}).")
    else:
        lines.append("No baseline for this device yet: run with --save-baseline to keep this run as one.")
    lines.append("")
    lines.append("## Scenarios")
    lines.append("")
    lines.append("Times in ms, from the cut being due to the new clip's first frame on screen (late), and how long the last frame before a cut stayed up beyond its own duration (freeze). Lost is frames of the new clip never shown at its start. Lower is better everywhere.")
    lines.append("")
    head = ["scenario", "result", "cuts", "frames"] + [c[1] for c in COLUMNS]
    lines.append("| " + " | ".join(head) + " |")
    lines.append("|" + "---|" * len(head))
    for name in sorted(set(statuses) | set(results)):
        status = statuses.get(name, "?")
        r = results.get(name)
        if not r:
            lines.append(f"| {name} | {status} |" + " |" * (len(head) - 2))
            continue
        kinds = {}
        for c in r["cuts"]:
            kinds[c["kind"]] = kinds.get(c["kind"], 0) + 1
        kinds_text = ", ".join(f"{v} {k.lower()}" for k, v in sorted(kinds.items()))
        source = ", ".join(sorted(set(r["frame_source"].values())))
        if r.get("known_issue") and status == "passed":
            status = f"known bug #{r['known_issue']}"
        cells = [name, status, kinds_text, source] + [fmt(r["summary"].get(k), d) for k, _, d in COLUMNS]
        lines.append("| " + " | ".join(cells) + " |")
    lines.append("")
    if any(r.get("rounds", 1) > 1 for r in results.values()):
        lines.append(f"Each number is the median of {max(r.get('rounds', 1) for r in results.values())} rounds.")
        lines.append("")

    # A number a device can't measure is shown as a dash, never as a pass: name what's missing.
    unmeasured = []
    for name in sorted(results):
        r = results[name]
        blind = sorted(str(player) for player, source in r["frame_source"].items() if source == "none")
        if blind:
            unmeasured.append(f"- {name}: no frames reported on screen for player {', '.join(blind)}, so late, freeze, lost and stutter numbers are missing")
    if unmeasured:
        lines.append("## Not measured")
        lines.append("")
        lines.extend(unmeasured)
        lines.append("")

    notes = []
    for name in sorted(results):
        r = results[name]
        if r.get("display_mode_changes"):
            notes.append(f"- {name}: the display changed mode while playing, to {', '.join(r['display_mode_changes'])}. A blank screen then is the display's.")
        if r.get("known_issue") and r.get("failures"):
            notes.append(f"- {name}: fails as expected from bug #{r['known_issue']}.")
    if notes:
        lines.append("## Notes")
        lines.append("")
        lines.extend(notes)
        lines.append("")

    problem_lines = []
    for name in sorted(results):
        r = results[name]
        if r.get("known_issue") and statuses.get(name) == "passed":
            continue
        for f in r.get("failures", []):
            problem_lines.append(f"- {name}: {f}")
    for name in failed:
        if name not in results and name in messages:
            problem_lines.append(f"- {name}: {messages[name]}")
    if problem_lines:
        lines.append("## Failures")
        lines.append("")
        lines.extend(problem_lines)
        lines.append("")

    if baseline:
        lines.append("## Against the published run" if published else "## Against the baseline")
        lines.append("")
        if not changes:
            lines.append("Every number is within its margin of the baseline.")
        else:
            lines.append("| scenario | number | baseline | now | |")
            lines.append("|---|---|---|---|---|")
            for name, key, was, now, worse in changes:
                lines.append(f"| {name} | {key} | {was:.1f} | {now:.1f} | {'worse' if worse else 'better'} |")
        missing = sorted(set(baseline.get("scenarios", {})) - set(results))
        if missing:
            lines.append("")
            lines.append("In the baseline but not run: " + ", ".join(missing) + ".")
        lines.append("")

    lines.append("## Device")
    lines.append("")
    lines.append(f"Refresh rate {next(iter(results.values()))['refresh_hz']:.0f} Hz." if results else "")
    lines.append("Video decoders: " + ", ".join(device.get("video_decoders", [])) + ".")
    lines.append("")
    return "\n".join(lines), verdict


def publish(device, results, statuses, model_slug):
    """Writes docs/devices/<model>.md, a readable page, and <model>.json, the numbers it shows."""
    passed = {n: r for n, r in sorted(results.items()) if statuses.get(n) == "passed"}
    os.makedirs(DEVICE_PAGES, exist_ok=True)
    info = {k: device.get(k) for k in ("manufacturer", "model", "soc", "release", "sdk")}
    refresh = sorted({round(r["refresh_hz"]) for r in passed.values()})
    numbers = {
        "device": info,
        "saved": f"{datetime.date.today()}",
        "commit": git_commit(),
        "scenarios": {n: r["summary"] for n, r in passed.items()},
    }
    with open(os.path.join(DEVICE_PAGES, f"{model_slug}.json"), "w") as f:
        json.dump(numbers, f, indent=2, sort_keys=True)

    title = f"{device['manufacturer']} {device['model']}"
    lines = [f"# {title}", ""]
    lines.append(f"Android {device.get('release')} (API {device.get('sdk')}), {device.get('soc')}. "
                 f"Measured on {datetime.date.today()} at commit {numbers['commit']} with `devicetest/run.py`, "
                 f"on a display refreshing at {', '.join(f'{x} Hz' for x in refresh)}.")
    lines.append("")
    skipped = sorted(n for n, s in statuses.items() if s == "skipped")
    failed = sorted(n for n, s in statuses.items() if s in ("failed", "error"))
    if skipped:
        lines.append(f"Skipped, since no decoder declares it can play their clips, or they run only with --risky: {', '.join(skipped)}.")
        lines.append("")
    if failed:
        lines.append(f"Failed: {', '.join(failed)}. See the run's report for why.")
        lines.append("")
    lines.append("## Cuts and smoothness")
    lines.append("")
    lines.append("Times in ms. Late is from a cut being due to the new clip's first frame on screen; freeze is how long the last frame before a cut stayed up beyond its own duration; lost is frames of the new clip never shown at its start. `docs/device-scenarios.md` defines each number.")
    lines.append("")
    head = ["scenario", "cuts", "frames"] + [c[1] for c in COLUMNS]
    lines.append("| " + " | ".join(head) + " |")
    lines.append("|" + "---|" * len(head))
    for name, r in passed.items():
        kinds = {}
        for c in r["cuts"]:
            kinds[c["kind"]] = kinds.get(c["kind"], 0) + 1
        cells = [name, ", ".join(f"{v} {k.lower()}" for k, v in sorted(kinds.items())),
                 ", ".join(sorted(set(r["frame_source"].values())))] + [fmt(r["summary"].get(k), d) for k, _, d in COLUMNS]
        lines.append("| " + " | ".join(cells) + " |")
    lines.append("")
    lines.append("## Video decoders")
    lines.append("")
    lines.append(", ".join(device.get("video_decoders", [])) + ".")
    lines.append("")
    path = os.path.join(DEVICE_PAGES, f"{model_slug}.md")
    with open(path, "w") as f:
        f.write("\n".join(lines))
    return path


def git_commit():
    try:
        return subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=ROOT, capture_output=True, text=True).stdout.strip()
    except OSError:
        return "?"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--quick", action="store_true", help="run the quick scenarios only")
    parser.add_argument("--only", help="comma-separated scenario names")
    parser.add_argument("--risky", action="store_true", help="also run the scenarios that can leave the decoders broken until a reboot; best with --only")
    parser.add_argument("--skip-build", action="store_true", help="install the APKs already built")
    parser.add_argument("--save-baseline", action="store_true", help="keep this run's passing scenarios as the device's baseline")
    parser.add_argument("--baselines", default=os.environ.get("GAPLESS_BASELINES", os.path.join(ROOT, "devicetest/baselines")),
                        help="the folder of baselines, local to this computer (default devicetest/baselines, or $GAPLESS_BASELINES)")
    parser.add_argument("--repeat", type=int, default=1, help="play every scenario this many times and compare the medians (default 1; 3 or more for a baseline)")
    parser.add_argument("--label", help="a name added to the baseline's, to keep two units of one model apart")
    parser.add_argument("--publish", action="store_true", help="write the device's page in docs/devices/ from this run")
    parser.add_argument("--out", help="the folder to write into")
    parser.add_argument("--report", metavar="FOLDER", help="rebuild the report, baseline or page from an earlier run's folder, with no device")
    args = parser.parse_args()

    if args.report:
        return from_folder(args)
    if adb("get-state", check=False).strip() != "device":
        sys.exit("No device: connect one, or set ANDROID_SERIAL when several are attached.")
    model = f"{prop('ro.product.manufacturer')} {prop('ro.product.model')}"
    model_slug = slug(model)
    device_slug = slug(f"{model} android{prop('ro.build.version.sdk')}")
    # A firmware update starts a new baseline: the numbers may move with it.
    firmware = hashlib.sha1(prop("ro.build.fingerprint").encode()).hexdigest()[:6]
    baseline_name = "-".join(p for p in (device_slug, firmware, slug(args.label or "")) if p)

    if not args.skip_build:
        build()
    install()
    adb("shell", "run-as", PACKAGE, "rm", "-rf", "files/results", check=False)
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP", check=False)

    print(f"Running on {model}; the screen plays each scenario in turn")
    out_dir = args.out or os.path.join(ROOT, "devicetest-results", f"{device_slug}-{datetime.datetime.now():%Y%m%d-%H%M}")
    os.makedirs(out_dir, exist_ok=True)
    rounds = []
    for i in range(args.repeat):
        if args.repeat > 1:
            print(f"Round {i + 1} of {args.repeat}")
        statuses, messages = run_scenarios(args)
        round_dir = os.path.join(out_dir, f"round-{i + 1}") if args.repeat > 1 else out_dir
        os.makedirs(round_dir, exist_ok=True)
        rounds.append((statuses, messages, pull_results(round_dir)))
        adb("shell", "run-as", PACKAGE, "rm", "-rf", "files/results", check=False)
    statuses, messages, results = merge_rounds(rounds)
    device = next(iter(results.values()))["device"] if results else {"manufacturer": prop("ro.product.manufacturer"), "model": prop("ro.product.model")}
    with open(os.path.join(out_dir, "run.json"), "w") as f:
        json.dump({"statuses": statuses, "messages": messages, "baseline_name": baseline_name, "model_slug": model_slug}, f, indent=2)
    finish(args, out_dir, device, results, statuses, messages, baseline_name, model_slug)


def merge_rounds(rounds):
    """
    One result per scenario from several rounds of it: its numbers the median of the rounds', with
    how far they spread, and its status the worst any round had.
    """
    if len(rounds) == 1:
        return rounds[0]
    order = {"passed": 0, "skipped": 1, "failed": 2, "error": 3}
    statuses, messages, results = {}, {}, {}
    for st, msg, res in rounds:
        for name, status in st.items():
            if order.get(status, 3) >= order.get(statuses.get(name, "passed"), 0):
                statuses[name] = status
                if name in msg:
                    messages[name] = msg[name]
    names = {n for _, _, res in rounds for n in res}
    for name in names:
        runs = [res[name] for _, _, res in rounds if name in res]
        merged = dict(runs[0])
        summary, spread = {}, {}
        for key in runs[0]["summary"]:
            values = sorted(v for v in (r["summary"].get(key) for r in runs) if v is not None)
            if not values:
                summary[key] = None
                continue
            mid = statistics.median(values)
            summary[key] = mid
            spread[key] = statistics.median(abs(v - mid) for v in values)
        merged["summary"] = summary
        merged["spread"] = spread
        merged["rounds"] = len(runs)
        merged["failures"] = sorted({f for r in runs for f in r.get("failures", [])})
        merged["cuts"] = [c for r in runs for c in r["cuts"]]
        results[name] = merged
    return statuses, messages, results


def from_folder(args):
    out_dir = args.report
    with open(os.path.join(out_dir, "run.json")) as f:
        run = json.load(f)
    results = {}
    for name in os.listdir(out_dir):
        if name.endswith(".json") and not name.endswith(".frames.json") and name != "run.json":
            with open(os.path.join(out_dir, name)) as f:
                result = json.load(f)
            results[result["scenario"]] = result
    if not results:
        sys.exit(f"No scenario results in {out_dir}")
    device = next(iter(results.values()))["device"]
    baseline_name = run["baseline_name"]
    # The run's own label is already in its name.
    if args.label and not baseline_name.endswith(f"-{slug(args.label)}"):
        baseline_name += f"-{slug(args.label)}"
    finish(args, out_dir, device, results, run["statuses"], run["messages"], baseline_name, run["model_slug"])


def finish(args, out_dir, device, results, statuses, messages, baseline_name, model_slug):

    local_path = os.path.join(args.baselines, f"{baseline_name}.json")
    baseline_path = local_path
    baseline = None
    published = False
    if os.path.exists(baseline_path):
        with open(baseline_path) as f:
            baseline = json.load(f)
    elif os.path.exists(os.path.join(DEVICE_PAGES, f"{model_slug}.json")):
        # Someone else's run on this model: a guide, not a pass mark.
        baseline_path = os.path.join(DEVICE_PAGES, f"{model_slug}.json")
        with open(baseline_path) as f:
            baseline = json.load(f)
        published = True
    changes = compare(results, baseline) if baseline else []
    text, verdict = report(device, results, statuses, messages, baseline, baseline_path, changes, published)
    with open(os.path.join(out_dir, "report.md"), "w") as f:
        f.write(text)

    if args.save_baseline:
        passed = {n: r["summary"] for n, r in results.items() if statuses.get(n) == "passed"}
        # Only this computer's own baseline is added to; a published run is never copied in.
        saved = (baseline if baseline and not published else None) or {}
        saved.update({
            "device": {k: device.get(k) for k in ("manufacturer", "model", "soc", "release", "sdk")},
            "saved": f"{datetime.date.today()}",
            "commit": git_commit(),
        })
        saved.setdefault("scenarios", {}).update(passed)
        saved.setdefault("spread", {}).update({n: r.get("spread", {}) for n, r in results.items() if n in passed})
        saved.setdefault("rounds", {}).update({n: r.get("rounds", 1) for n, r in results.items() if n in passed})
        # Always this computer's file, even when the comparison was with a published page.
        os.makedirs(args.baselines, exist_ok=True)
        with open(local_path, "w") as f:
            json.dump(saved, f, indent=2, sort_keys=True)
        print(f"Saved {len(passed)} scenarios as the baseline in {os.path.relpath(local_path, ROOT)}")

    print(f"{verdict}. Report: {os.path.relpath(os.path.join(out_dir, 'report.md'), ROOT)}")
    if any(s in ("failed", "error") for s in statuses.values()) or not statuses:
        if args.publish:
            print("Not published: a device page is only written from a run where every scenario passed")
        sys.exit(1)
    if args.publish:
        page = publish(device, results, statuses, model_slug)
        print(f"Wrote {os.path.relpath(page, ROOT)}: add the device to docs/devices/README.md")
    if any(c[4] for c in changes) and not published:
        sys.exit(3)


if __name__ == "__main__":
    main()
