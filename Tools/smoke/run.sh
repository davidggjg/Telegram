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
SLOW=${SLOW:-1} # multiplies every wait, for an emulator without hardware acceleration

pause() { sleep "$(python3 -I -c "print($1 * $SLOW)")"; }

note() { echo "$*" | tee -a "$OUT/result.txt"; }

# "System UI isn't responding" on a slow emulator covers the app; its second button is "Wait".
dismiss() {
  if adb shell dumpsys window | grep mCurrentFocus | grep -q "Not Responding: com.android"; then
    adb shell input tap $((W / 2)) $((H * 60 / 100)); pause 3
  fi
}

shot() {
  dismiss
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

launch() { adb shell am start -W -n $PKG/org.telegram.messenger.DefaultIcon > "$OUT/launch.txt" 2>&1; cat "$OUT/launch.txt"; }

adb root; pause 3; adb wait-for-device
adb logcat -G 16M; adb logcat -c
adb shell settings put global airplane_mode_on 1
adb shell am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true > /dev/null
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global hide_error_dialogs 1
adb shell svc power stayon true
adb shell input keyevent 82
adb shell getprop ro.product.cpu.abilist
read -r W H <<< "$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | tr x ' ')"
drag() { adb shell input swipe $((W / 2)) $((H * $1 / 100)) $((W / 2)) $((H * $2 / 100)) "$3"; }
[ -n "$SKIP_INSTALL" ] || adb install -r -g "$APK" || { note "INSTALL FAILED"; exit 1; }

for p in READ_CONTACTS WRITE_CONTACTS READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE READ_PHONE_STATE READ_CALL_LOG POST_NOTIFICATIONS; do
  adb shell pm grant $PKG android.permission.$p > /dev/null 2>&1
done
launch; pause 25; shot intro
adb shell am force-stop $PKG

python3 -I "$HERE/seed.py" prefs "$OUT/user.xml"
python3 -I "$HERE/seed.py" kept "$OUT/kept.xml"
python3 -I "$HERE/seed.py" network "$OUT/tgnet.dat"
adb shell rm -f $DATA/files/tgnet.dat.bak
push_owned "$OUT/tgnet.dat" $DATA/files/tgnet.dat
push_owned "$OUT/user.xml" $DATA/shared_prefs/userconfing.xml
push_owned "$OUT/kept.xml" $DATA/shared_prefs/vortex_left_chats.xml
launch; pause 25; shot empty-list
adb shell am force-stop $PKG; pause 2

pull_db() {
  rm -rf "$OUT/db"; mkdir -p "$OUT/db"
  for f in cache4.db cache4.db-wal cache4.db-shm; do adb pull $DATA/files/$f "$OUT/db/$f" > /dev/null 2>&1; done
}
push_db() {
  adb shell rm -f $DATA/files/cache4.db-wal $DATA/files/cache4.db-shm
  push_owned "$OUT/db/cache4.db" $DATA/files/cache4.db
}
pull_db
python3 -I "$HERE/seed.py" database "$OUT/db/cache4.db" | tee -a "$OUT/result.txt"
push_db
launch; pause 20; shot chat-list
adb shell input tap $((W * 75 / 100)) $((H * 23 / 100)); pause 3; shot left-tab
# The list draws its rows itself, so what it shows is checked by opening the second one.
adb shell input tap $((W / 2)) $((H * 43 / 100)); pause 8; shot chat
grep -q "Kicked group" "$OUT"/*-chat.xml && note "ok: kept chat opens from its folder" || { note "KEPT CHAT did not open"; FAILED=1; }
for i in 1 2 3 4 5 6 7 8; do drag 25 80 150; pause 0.6; done
pause 2; shot chat-top
grep -qE 'kept message [1-5][^0-9]' "$OUT"/*chat-top.xml && note "ok: history opens to its beginning" || note "CHECK: beginning of history not seen"

XY=$(python3 -I - "$(ls "$OUT"/*chat-top.xml)" <<'P'
import re, sys
s = open(sys.argv[1], encoding='utf-8').read()
m = re.search(r'content-desc="(?:More options|אפשרויות נוספות|עוד אפשרויות)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s)
print('%d %d' % ((int(m[1]) + int(m[3])) // 2, (int(m[2]) + int(m[4])) // 2) if m else '')
P
)
if [ -n "$XY" ]; then
  adb shell input tap $XY; pause 2; shot chat-menu
  grep -qE "Download all media|הורדת כל המדיה" "$OUT"/*chat-menu.xml && note "ok: download button is in the menu" || note "CHECK: download button not seen"
  adb shell input keyevent BACK
fi

for page in "" vortex general appearance chat experimental translator emoji spy ayumoments ghost about; do
  link "https://t.me/nasettings/$page"; pause 4; shot "settings-${page:-main}"
  drag 80 20 200; pause 1; drag 80 20 200; pause 1; shot "settings-${page:-main}-down"
  adb shell input keyevent BACK; pause 1
done

adb shell input keyevent HOME; pause 20
adb shell monkey -p $PKG --pct-syskeys 0 --pct-appswitch 0 --pct-majornav 0 -s 7 --throttle 120 400 > "$OUT/monkey.txt" 2>&1
pause 5; shot after-monkey

# Updating from VortexGram 13.1.1: chats and folders must survive.
adb shell am force-stop $PKG; pause 2
pull_db; python3 -I "$HERE/seed.py" downgrade "$OUT/db/cache4.db"; push_db
launch; pause 25; shot after-update
adb shell am force-stop $PKG; pause 2
pull_db; python3 -I "$HERE/seed.py" folders "$OUT/db/cache4.db" | tee -a "$OUT/result.txt"
grep -q "OldFolder" "$OUT/result.txt" || { note "FOLDERS LOST in the update"; FAILED=1; }

adb logcat -d > "$OUT/logcat.txt"
adb pull $DATA/files/crashlogs "$OUT/" > /dev/null 2>&1
PATTERN="Process: $PKG|>>> $PKG"
# Without acceleration everything is slow enough to be reported as not responding.
[ "$SLOW" = 1 ] && PATTERN="$PATTERN|ANR in $PKG"
if grep -nE "$PATTERN" "$OUT/logcat.txt" | tee -a "$OUT/result.txt" | grep -q .; then
  grep -nE -A25 "FATAL EXCEPTION" "$OUT/logcat.txt" | head -150
  FAILED=1
fi
note "result: $([ $FAILED = 0 ] && echo PASS || echo FAIL)"
exit $FAILED
