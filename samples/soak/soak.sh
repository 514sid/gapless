#!/bin/bash
# Runs the sample app's soak playlist on a device for hours and records how it holds up.
#
#   samples/soak/soak.sh [hours] [interval-seconds]
#
# Defaults: 24 hours, a sample every 300 seconds. Set ANDROID_SERIAL to pick the device (an
# ip:port is reconnected if it drops), SOAK_PLAYLIST for another playlist than "soak", and
# SOAK_EXTRAS for the launch extras, which replace the default "--ef volume 0". They pick the mode
# under test, for example two players on SurfaceViews sharing two decoders:
#
#   SOAK_EXTRAS="--ef volume 0 --ez surface true --ei players 2 --ei decoders 2" samples/soak/soak.sh 8
#
# Writes into soak-<date>/ in the current directory, then runs report.py on it. Keep the computer
# awake and on the same network as the device.

set -u
HOURS=${1:-24}
INTERVAL=${2:-300}
SERIAL=${ANDROID_SERIAL:-$(adb devices | awk 'NR>1 && $2=="device"{print $1; exit}')}
EXTRAS=${SOAK_EXTRAS:-"--ef volume 0"}
PLAYLIST=${SOAK_PLAYLIST:-soak}
PKG=io.screenly.labs.gapless.sample
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${SOAK_OUT:-soak-$(date +%Y%m%d-%H%M)}

[ -n "$SERIAL" ] || { echo "no device"; exit 1; }
mkdir -p "$OUT"
A="adb -s $SERIAL"
END=$(( $(date +%s) + $(awk "BEGIN{print int($HOURS * 3600)}") ))
log() { echo "$(date '+%F %T') $*" | tee -a "$OUT/events.txt"; }

reconnect() {
    case "$SERIAL" in *:*) adb connect "$SERIAL" >/dev/null 2>&1 ;; esac
}

launch() {
    local out
    # shellcheck disable=SC2086
    out=$($A shell am start -S -n $PKG/.MainActivity --es playlist "$PLAYLIST" $EXTRAS 2>&1 | tr -d '\r')
    # A launch the OS refuses (a kiosk lock, a missing app) would otherwise look like a player
    # that plays nothing.
    if echo "$out" | grep -qiE "error|exception|denied|not allowed|does not exist"; then
        log "launch failed: $(echo "$out" | grep -iE "error|exception|denied|not allowed|does not exist" | head -1)"
    fi
}

# Keep the computer awake for as long as this script runs (macOS).
command -v caffeinate >/dev/null && caffeinate -i -w $$ &

# Lets the sample app's watchdog reopen the player from the background after a kill.
$A shell appops set $PKG SYSTEM_ALERT_WINDOW allow
log "soak start: $HOURS h, sample every ${INTERVAL}s, device $SERIAL, playlist $PLAYLIST, extras: $EXTRAS"
# A small log buffer loses lines: Android prunes the chattiest apps first, and vendor codec and
# graphics services can push the player's own lines out. 16 MiB holds; devices that refuse keep theirs.
$A logcat -G 16M >/dev/null 2>&1 || log "could not raise the log buffer: $($A logcat -g | head -1)"
# The library logs Started and Ended at debug level, which most devices drop. The setting is
# lost on reboot, so it is set again each run.
for tag in GaplessPlayer GaplessVideo; do $A shell setprop log.tag.$tag VERBOSE; done
$A logcat -c
launch
# Give the player's process a moment to come up, so the first sample has one to measure.
for _ in 1 2 3 4 5 6 7 8 9 10; do
    [ -n "$($A shell pidof $PKG:player 2>/dev/null | tr -d '\r')" ] && break
    sleep 1
done

# The player's logs, restarted whenever adb drops.
(
    while [ "$(date +%s)" -lt "$END" ]; do
        # vsyncbridge is how MediaTek TVs log their hardware video plane opening and closing, which
        # shows as a blink at a cut. Other devices have no such tag and log nothing under it.
        $A logcat -v time GaplessPlayer:V GaplessVideo:V WebStateMachine:W AndroidRuntime:E ActivityManager:I \
            lowmemorykiller:V lmkd:V vsyncbridge:I '*:S' >> "$OUT/logcat.txt" 2>/dev/null
        echo "--- logcat ended $(date '+%F %T')" >> "$OUT/logcat.txt"
        sleep 10
        reconnect
    done
) &
LOGCAT_LOOP=$!
# The loop's adb child goes first: once the loop is dead the child has no parent to be found by,
# and would keep writing to this run's log.
trap 'pkill -P $LOGCAT_LOOP 2>/dev/null; kill $LOGCAT_LOOP 2>/dev/null; pkill -P $LOGCAT_LOOP 2>/dev/null' EXIT
trap 'exit 130' INT TERM

echo "time,uptime_s,player_pid,pss_kb,java_kb,native_kb,graphics_kb,threads,fds,cpu_jiffies,memavail_kb,swapfree_kb,load1,hal_rss_kb,swcodec_rss_kb,renderer_kb,on_screen,used_pss_kb,kernel_kb,zram_kb" \
    > "$OUT/samples.csv"
echo "time,process,pss_kb" > "$OUT/processes.csv"

missing=0
while [ "$(date +%s)" -lt "$END" ]; do
    if ! $A shell true >/dev/null 2>&1; then
        reconnect
        echo "$(date +%s),,,,,,,,,,,,,,,,,,," >> "$OUT/samples.csv"
        log "device unreachable"
        sleep "$INTERVAL"
        continue
    fi
    pid=$($A shell pidof $PKG:player 2>/dev/null | tr -d '\r')
    uptime=$($A shell cut -d. -f1 /proc/uptime | tr -d '\r')
    mem=$($A shell cat /proc/meminfo | tr -d '\r')
    memavail=$(echo "$mem" | awk '/MemAvailable/{print $2}')
    swapfree=$(echo "$mem" | awk '/SwapFree/{print $2}')
    load=$($A shell cat /proc/loadavg | awk '{print $1}')
    # Memory outside the player: what every process uses, what the kernel uses (video and
    # graphics buffers among it), and the compressed swap. The biggest processes go to
    # processes.csv, to show which grew when free memory falls.
    now=$(date +%s)
    sysmi=$($A shell dumpsys meminfo 2>/dev/null | tr -d '\r')
    used_pss=$(echo "$sysmi" | awk '/Used RAM:/{gsub(/[,K(]/, ""); for (i = 1; i <= NF; i++) if ($(i + 1) == "used") {print $i; exit}}')
    kernel=$(echo "$sysmi" | awk '/Used RAM:/{gsub(/[,K()]/, ""); for (i = 1; i <= NF; i++) if ($(i + 1) == "kernel") {print $i; exit}}')
    zram=$(echo "$sysmi" | awk '/ZRAM:/{gsub(/[,K]/, ""); print $2; exit}')
    echo "$sysmi" | awk -v t="$now" '/Total PSS by process:/{on = 1; next} on && /^ *$/{exit}
        on && n < 10 {gsub(/[,K:]/, "", $1); print t "," $2 "," $1; n++}' >> "$OUT/processes.csv"
    # The hardware codec service: Codec2 on newer devices, OMX on older ones, named per vendor.
    hal=$($A shell 'for p in $(pgrep -f "android.hardware.media.(c2|omx)"); do grep VmRSS /proc/$p/status; done' \
        2>/dev/null | awk '{s+=$2} END{if (NR) print s}')
    sw=$($A shell 'grep VmRSS /proc/$(pidof media.swcodec)/status' 2>/dev/null | awk '{print $2}')
    # The WebView renderer runs in its own process. RAM plus swap, since a hung one swaps out.
    renderer=$($A shell 'for p in $(pgrep -f webview:sandboxed_process); do grep -hE "VmRSS|VmSwap" /proc/$p/status; done' \
        2>/dev/null | awk '{s+=$2} END{if (NR) print s}')
    # The process alone isn't enough: Android restarts :player for its service without the activity.
    # Android 11 and later name it topResumedActivity; Android 10 and earlier, mResumedActivity.
    if $A shell dumpsys activity activities 2>/dev/null |
        grep -qE "(topResumedActivity=|mResumedActivity:).*$PKG/.PlayerActivity"; then
        shown=1
    else
        shown=0
    fi
    if [ "$shown" = 1 ]; then
        missing=0
    else
        missing=$((missing + 1))
        if [ "$missing" -ge 2 ]; then
            log "player not on screen for two samples; relaunching"
            launch
            missing=0
        fi
    fi
    if [ -n "$pid" ]; then
        mi=$($A shell dumpsys meminfo "$pid" | tr -d '\r')
        # "TOTAL PSS: n" on Android 11 and later, "TOTAL: n" in the same summary before that.
        pss=$(echo "$mi" | awk '/TOTAL PSS:/{print $3; exit} /^ *TOTAL:/{print $2; exit}')
        java=$(echo "$mi" | awk '/Java Heap:/{print $3; exit}')
        native=$(echo "$mi" | awk '/Native Heap:/{print $3; exit}')
        gfx=$(echo "$mi" | awk '/Graphics:/{print $2; exit}')
        threads=$($A shell "grep Threads /proc/$pid/status" | awk '{print $2}')
        fds=$($A shell "run-as $PKG ls /proc/$pid/fd" 2>/dev/null | wc -l | tr -d ' ')
        cpu=$($A shell "cat /proc/$pid/stat" | awk '{print $14+$15}')
    else
        pss= java= native= gfx= threads= fds= cpu=
    fi
    echo "$(date +%s),$uptime,$pid,$pss,$java,$native,$gfx,$threads,$fds,$cpu,$memavail,$swapfree,$load,$hal,$sw,$renderer,$shown,$used_pss,$kernel,$zram" \
        >> "$OUT/samples.csv"
    sleep "$INTERVAL"
done

log "soak end"
python3 "$HERE/report.py" "$OUT" | tee "$OUT/summary.md"
