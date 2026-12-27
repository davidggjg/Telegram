#!/bin/bash
# Starts the real release APK on an emulator with an offline account, walks through the screens that are
# ours and fails on any crash. Screenshots and the log are left in $OUT.
# Usage: run.sh <apk>
APK=$1
PKG=com.vortexgram.messenger
OUT=${OUT:-smoke-out}
HERE=$(dirname "$0")
DATA=/data/data/$PKG
mkdir -p "$OUT"
FAILED=0
N=0

note() { echo "$*" | tee -a "$OUT/result.txt"; }

shot() {
  N=$((N + 1))
  local name; name=$(printf '%02d-%s' $N "$1")
  adb exec-out screencap -p > "$OUT/$name.png"
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb pull /sdcard/ui.xml "$OUT/$name.xml" > /dev/null 2>&1
  if ! adb shell pidof $PKG > /dev/null; then note "NOT RUNNING at $name"; FAILED=1; fi
}

push_owned() { # local, remote
  local owner; owner=$(adb shell stat -c %u $DATA | tr -d '\r')
  adb shell mkdir -p "$(dirname "$2")"
  adb push "$1" "$2" > /dev/null
  adb shell chown -R "$owner:$owner" "$(dirname "$2")"
  adb shell chmod 771 "$(dirname "$2")"
  adb shell chmod 660 "$2"
  adb shell restorecon -R "$(dirname "$2")"
}

link() { adb shell am start -a android.intent.action.VIEW -d "$1" -p $PKG > /dev/null 2>&1; }

launch() { adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $PKG > "$OUT/launch.txt" 2>&1; cat "$OUT/launch.txt"; }

adb root; sleep 3; adb wait-for-device
adb logcat -G 16M; adb logcat -c
adb shell cmd connectivity airplane-mode enable
adb shell settings put global window_animation_scale 0
adb shell getprop ro.product.cpu.abilist
adb install -r -g "$APK" || { note "INSTALL FAILED"; exit 1; }

launch; sleep 25; shot intro
adb shell am force-stop $PKG

python3 -I "$HERE/seed.py" prefs "$OUT/user.xml"
python3 -I "$HERE/seed.py" kept "$OUT/kept.xml"
push_owned "$OUT/user.xml" $DATA/shared_prefs/userconfing.xml
push_owned "$OUT/kept.xml" $DATA/shared_prefs/vortex_left_chats.xml
launch; sleep 25; shot empty-list
adb shell am force-stop $PKG; sleep 2

mkdir -p "$OUT/db"
for f in cache4.db cache4.db-wal cache4.db-shm; do adb pull $DATA/files/$f "$OUT/db/$f" > /dev/null 2>&1; done
python3 -I "$HERE/seed.py" database "$OUT/db/cache4.db" | tee -a "$OUT/result.txt"
adb shell rm -f $DATA/files/cache4.db-wal $DATA/files/cache4.db-shm
push_owned "$OUT/db/cache4.db" $DATA/files/cache4.db
launch; sleep 20; shot chat-list
grep -q "Kicked group" "$OUT"/*chat-list.xml && note "ok: kept chat is listed" || note "CHECK: kept chat not seen on the first tab"

adb shell am start -a com.tmessages.openchat1 --el chatId 1500000001 -p $PKG; sleep 8; shot chat
for i in 1 2 3 4 5 6 7 8; do adb shell input swipe 500 500 500 1700 150; sleep 0.6; done
sleep 2; shot chat-top
grep -qE 'kept message [1-5][^0-9]' "$OUT"/*chat-top.xml && note "ok: history opens to its beginning" || note "CHECK: beginning of history not seen"

XY=$(python3 -I - "$(ls "$OUT"/*chat-top.xml)" <<'P'
import re, sys
s = open(sys.argv[1], encoding='utf-8').read()
m = re.search(r'content-desc="More options"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s)
print('%d %d' % ((int(m[1]) + int(m[3])) // 2, (int(m[2]) + int(m[4])) // 2) if m else '')
P
)
if [ -n "$XY" ]; then
  adb shell input tap $XY; sleep 2; shot chat-menu
  grep -q "Download all media" "$OUT"/*chat-menu.xml && note "ok: download button is in the menu" || note "CHECK: download button not seen"
  adb shell input keyevent BACK
fi

for page in "" vortex general appearance chat experimental translator emoji spy ayumoments ghost about; do
  link "https://t.me/nasettings/$page"; sleep 4; shot "settings-${page:-main}"
  adb shell input swipe 500 1700 500 300 200; sleep 1; adb shell input swipe 500 1700 500 300 200; sleep 1; shot "settings-${page:-main}-down"
  adb shell input keyevent BACK; sleep 1
done

adb shell input keyevent HOME; sleep 20
adb shell monkey -p $PKG --pct-syskeys 0 --pct-appswitch 0 --pct-majornav 0 -s 7 --throttle 120 400 > "$OUT/monkey.txt" 2>&1
sleep 5; shot after-monkey

adb logcat -d > "$OUT/logcat.txt"
adb pull $DATA/files/crashlogs "$OUT/" > /dev/null 2>&1
if grep -nE "FATAL EXCEPTION|ANR in $PKG|Fatal signal|>>> $PKG" "$OUT/logcat.txt" | tee -a "$OUT/result.txt" | grep -q .; then
  grep -nE -A25 "FATAL EXCEPTION" "$OUT/logcat.txt" | head -150
  FAILED=1
fi
note "result: $([ $FAILED = 0 ] && echo PASS || echo FAIL)"
exit $FAILED
