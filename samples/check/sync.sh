#!/bin/bash
# Plays one playlist in step on two devices and prints how far apart they were.
#
#   samples/check/sync.sh <leader serial> <follower serial> [seconds] [launch extras...]
#
# Defaults: 90 seconds of the mixed playlist, muted. The extras go to both devices, for example
# "--ez surface true" or "--ef volume 1". Both devices have to be on one network; the leader's
# address is taken from its serial if that is ip:port, from the device otherwise, or from
# SYNC_LEADER_IP. SYNC_FOLLOWER_EXTRAS go to the follower only, for example "--ez surface true" to
# compare two video paths. Writes the logs into sync-<date>/ and runs ../sync/compare.py on them.

set -u
[ $# -ge 2 ] || { sed -n '2,10p' "$0"; exit 2; }
LEADER=$1; FOLLOWER=$2; SECS=${3:-90}
shift 2; [ $# -gt 0 ] && shift
[ $# -gt 0 ] || set -- --es playlist mixed --ef volume 0
HERE=$(cd "$(dirname "$0")" && pwd)
PKG=io.screenly.labs.gapless.sample
OUT=${SYNC_OUT:-sync-$(date +%Y%m%d-%H%M)}
mkdir -p "$OUT"

IP=${SYNC_LEADER_IP:-}
[ -n "$IP" ] || case "$LEADER" in *:*) IP=${LEADER%%:*} ;; esac
[ -n "$IP" ] || IP=$(adb -s "$LEADER" shell ip route get 1.1.1.1 | tr -d '\r' | awk '{for (i = 1; i < NF; i++) if ($i == "src") print $(i + 1)}')
[ -n "$IP" ] || { echo "can't tell the leader's address; set SYNC_LEADER_IP"; exit 2; }

for d in "$LEADER" "$FOLLOWER"; do
    for tag in GaplessPlayer GaplessVideo GaplessSync; do adb -s "$d" shell setprop log.tag.$tag VERBOSE; done
    adb -s "$d" shell setprop log.tag.GaplessTimeline DEBUG
    # A small log buffer loses the player's lines to chattier services; 16 MiB holds.
    adb -s "$d" logcat -G 16M >/dev/null 2>&1
    adb -s "$d" logcat -c
done
echo "leader $LEADER ($IP), follower $FOLLOWER, $SECS s, extras: $*"
adb -s "$LEADER" shell am start -S -n $PKG/.MainActivity --es sync leader "$@" >/dev/null
sleep 3
# SYNC_FOLLOWER_EXTRAS go to the follower only, for comparing two video paths.
adb -s "$FOLLOWER" shell am start -S -n $PKG/.MainActivity --es sync "$IP" "$@" ${SYNC_FOLLOWER_EXTRAS:-} >/dev/null
sleep $((SECS + 12))

for n in leader follower; do
    [ $n = leader ] && d=$LEADER || d=$FOLLOWER
    adb -s "$d" logcat -d -v time > "$OUT/$n.raw"
    # The second player's slots carry "player=1"; compare.py wants one player per file.
    grep -v "player=1 slot" "$OUT/$n.raw" > "$OUT/$n.txt"
    grep "player=1 slot" "$OUT/$n.raw" > "$OUT/$n-player1.txt"
done
{
    python3 "$HERE/../sync/compare.py" "$OUT/leader.txt" "$OUT/follower.txt"
    if [ -s "$OUT/leader-player1.txt" ]; then
        echo "Second player:"
        python3 "$HERE/../sync/compare.py" "$OUT/leader-player1.txt" "$OUT/follower-player1.txt"
    fi
    for n in leader follower; do
        f="$OUT/$n.raw"
        echo "$n: errors $(grep -cE 'GaplessPlayer.*(Error on|PreloadError on)' "$f"), crashes $(grep -c 'FATAL EXCEPTION' "$f")," \
            "seeks back onto the timeline $(grep -c 'off its timeline; seeking' "$f")," \
            "switches to hard cuts $(grep -cE 'Second video decoder failed to open|staged decoder drew nothing' "$f")"
    done
} | tee "$OUT/report.txt"
