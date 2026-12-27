set -u
P=com.dev.bitchord
adb install -g app-src/app/build/outputs/apk/dev/debug/*x86_64*.apk
adb logcat -c
for n in 1 2 3; do
  echo "=== LAUNCH $n"
  adb shell monkey -p $P -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 30
  echo "pid: $(adb shell pidof $P)"
  adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
  adb shell cat /sdcard/u.xml | grep -oE 'text="[^"]+"' | head -25
  adb shell am force-stop $P
done
echo "=== CRASHES"
adb logcat -d -b crash | head -150
echo "=== RELATED"
adb logcat -d | grep -E "VerifyError|Verifier rejected|ANR in|older version|PageSize|16 ?KB" | head -30
