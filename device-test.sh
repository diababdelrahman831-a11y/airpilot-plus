#!/system/bin/sh
set -eu
case "$1" in Cycles|Open30|Lock30|Open10|Call|Bluetooth|Settings|BeforeBoot|AfterBoot) testname=$1;; *) exit 2;; esac
pkg=io.airpilot.android.plus
helper=local.skydive.routeplus
dir=/data/local/tmp/plus-$testname-$(date +%s)
mkdir -p "$dir"
echo "$dir"
cd "$dir"
log -t PlusTest "BEGIN-$testname"
uid=$(pm list packages -U $pkg | sed 's/.*uid://')
snapshot(){
 date > "$1-power.txt"
 cat /proc/uptime >> "$1-power.txt"
 dumpsys battery >> "$1-power.txt"
 dumpsys batterystats "$pkg" | grep -E 'Time on battery|measured charge|Not supported|io.airpilot.android.plus|CPU:' >> "$1-power.txt" || true
 dumpsys audio > "$1-audio.txt"
 dumpsys activity services "$pkg" > "$1-services.txt"
 dumpsys activity services "$helper" >> "$1-services.txt"
 dumpsys media.audio_policy | grep -E "uid $uid; State|Port ID: .*AUDIO_DEVICE_OUT_(SPEAKER|EARPIECE|BLUETOOTH|WIRED)" > "$1-policy.txt" || true
 dumpsys window policy | grep 'showing=' >> "$1-power.txt" || true
}
sample(){
 date +%s%3N
 cat /proc/uptime
 echo "helper=$(pidof $helper)"
 dumpsys activity services "$pkg" | grep 'ServiceRecord.*AgentForegroundService' || true
 dumpsys audio | grep -E "^    pid: .*device: AudioDeviceAttributes|Applied Preferred communication device|^  session:.*pack:io.airpilot.android.plus|AudioPlaybackConfiguration .*pid:$uid/|Actual mode" | cut -c1-270
 dumpsys window policy | grep 'showing=' || true
 dumpsys power | grep 'mWakefulness=' || true
 dumpsys battery | grep -E 'level:|Charge counter:|temperature:'
}
finish(){
 if [ -f original-stay ]; then settings put global stay_on_while_plugged_in "$(cat original-stay)"; fi
 snapshot after
 log -t PlusTest "END-$testname"
 logcat -b main -d -v epoch -s PlusRoute:I PlusSession:I PlusTest:I > timeline.txt
 date > finished.txt
}
trap finish EXIT
snapshot before
case "$testname" in
 Cycles)
  if grep -q 'AgentForegroundService' before-services.txt || grep -q 'showing=true' before-power.txt; then exit 3; fi
  input keyevent KEYCODE_HOME
  sleep 1
  for n in 1 2 3 4 5; do
   log -t PlusTest "open-$n"
   am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$pkg/io.airpilot.android.ui.MainActivity" >> launch.txt
   sleep 1
   snapshot open-$n
   echo "open-$n $(pidof $helper)" >> ids.txt
   log -t PlusTest "home-$n"
   input keyevent KEYCODE_HOME
   sleep 1
   snapshot home-$n
  done;;
 Open10|Open30|Lock30|Call|Bluetooth)
  agent=$(grep -m1 'ServiceRecord.*AgentForegroundService' before-services.txt)
  [ -n "$agent" ] || exit 4
  start=$(logcat -b main -d -v epoch -s PlusSession:I | awk '/start scheduled=/{t=$1} END{print t}' | tr -d .)
  [ -n "$start" ] || exit 5
  target=1800000
  case "$testname" in Open10) target=600000;;Call|Bluetooth) start=$(date +%s%3N);target=90000;; esac
  if [ "$testname" = Open10 ] || [ "$testname" = Open30 ]; then
   settings get global stay_on_while_plugged_in > original-stay
   settings put global stay_on_while_plugged_in $(($(cat original-stay) | 2))
  fi
  while true; do
   t=$(($(date +%s%3N)-start))
   if [ "$testname" = Lock30 ] && [ "$t" -ge 120000 ] && [ ! -f locked ]; then
    date +%s%3N > locked
    log -t PlusTest "lock elapsedMs=$t"
    input keyevent KEYCODE_SLEEP
   fi
   sample > current.txt
   cat current.txt >> samples.txt
   grep -Fq "$agent" current.txt || break
   [ "$t" -lt $((target+12000)) ] || break
   if [ "$t" -gt 110000 ] && [ "$t" -lt 122000 ] || [ "$t" -gt $((target-11000)) ] || [ "$target" -eq 90000 ]; then sleep 1; else sleep 8; fi
  done;;
 Settings) sleep 45;;
esac