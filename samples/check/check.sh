#!/bin/bash
# Checks the library on a device: plays the sample app in a fixed set of modes and prints a
# pass or fail report.
#
#   samples/check/check.sh quick     # about 6 minutes: does it play, on textures and on surfaces
#   samples/check/check.sh normal    # about 30 minutes: adds sound, a cut a second, two players, layouts
#
# Builds and installs the sample app first (CHECK_SKIP_INSTALL=1 to use what's installed). Set
# ANDROID_SERIAL to pick the device. Writes into check-<tier>-<date>/ in the current directory:
# report.md, and one folder per scenario with its log and its own summary.md. Exits with 1 if a
# scenario failed.
#
# Each scenario is a short run of ../soak/soak.sh, so anything found here can be run for longer
# with the same playlist and extras. For hours of playback use soak.sh itself, and for two devices
# playing in step use sync.sh.

set -u
TIER=${1:-quick}
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
PKG=io.screenly.labs.gapless.sample
SERIAL=${ANDROID_SERIAL:-$(adb devices | awk 'NR>1 && $2=="device"{print $1; exit}')}
[ -n "$SERIAL" ] || { echo "no device: connect one, or set ANDROID_SERIAL"; exit 2; }
A="adb -s $SERIAL"

# name | minutes | playlist | launch extras | flags
# The soak playlist is a two-minute loop of every codec, frame rate and image type, a web page,
# one-second clips back to back and three broken assets.
case "$TIER" in
quick) SCENARIOS='
texture|2.5|soak|--ef volume 0|
surface|2.5|soak|--ef volume 0 --ez surface true|
' ;;
normal) SCENARIOS='
texture|5|soak|--ef volume 0|
surface|5|soak|--ef volume 0 --ez surface true|
sound|2|audio|--ef volume 1|
fast-cuts|2|fast|--ef volume 0|
fast-cuts-surface|2|fast|--ef volume 0 --ez surface true|
players|3|split_720p|--ef volume 0 --ei players 2|
players-surface|4|mixed|--ef volume 0 --ez surface true --ei players 2 --ei decoders 2|
layouts|2|split_720p|--ef volume 0 --ez layouts true|no-starts
' ;;
*) echo "usage: $0 quick|normal"; exit 2 ;;
esac

OUT=${CHECK_OUT:-check-$TIER-$(date +%Y%m%d-%H%M)}
mkdir -p "$OUT"

if [ "${CHECK_SKIP_INSTALL:-}" != 1 ]; then
    echo "building and installing the sample app"
    (cd "$ROOT" && ./gradlew :app:assembleDebug -q) || { echo "build failed"; exit 2; }
    $A install -r "$ROOT/app/build/outputs/apk/debug/app-debug.apk" >/dev/null || { echo "install failed"; exit 2; }
fi

prop() { $A shell getprop "$1" | tr -d '\r'; }
{
    echo "tier=$TIER"
    echo "date=$(date '+%F %T')"
    echo "commit=$(cd "$ROOT" && git rev-parse --short HEAD 2>/dev/null)$(cd "$ROOT" && git diff --quiet 2>/dev/null || echo ' (with local changes)')"
    echo "model=$(prop ro.product.manufacturer) $(prop ro.product.model)"
    echo "android=$(prop ro.build.version.release) (API $(prop ro.build.version.sdk))"
    echo "chipset=$(prop ro.board.platform) $(prop ro.hardware)"
    echo "memory_mb=$($A shell cat /proc/meminfo | awk '/MemTotal/{print int($2/1024)}')"
    echo "display=$($A shell wm size | tr -d '\r' | awk -F': ' 'END{print $2}')"
} > "$OUT/device.txt"

# Some devices drop debug logs for a tag unless told otherwise; the report is built from them.
for tag in GaplessPlayer GaplessVideo; do $A shell setprop log.tag.$tag VERBOSE; done

echo "$SCENARIOS" | grep '|' > "$OUT/scenarios.txt"
total=$(awk -F'|' '{s+=$2} END{print s}' "$OUT/scenarios.txt")
echo "$TIER check on $SERIAL: $(wc -l < "$OUT/scenarios.txt" | tr -d ' ') scenarios, about $total minutes of playback"
while IFS='|' read -r name minutes playlist extras flags <&3; do
    echo "$(date '+%T') $name: $minutes min of $playlist, $extras"
    ANDROID_SERIAL=$SERIAL SOAK_OUT="$OUT/$name" SOAK_PLAYLIST=$playlist SOAK_EXTRAS=$extras \
        "$HERE/../soak/soak.sh" "$(awk "BEGIN{print $minutes / 60}")" 15 > "$OUT/$name.out" 2>&1
done 3< "$OUT/scenarios.txt"
$A shell am force-stop $PKG

python3 "$HERE/check.py" "$OUT" | tee "$OUT/report.md"
exit "${PIPESTATUS[0]}"
