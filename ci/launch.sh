set -u
P=com.dev.bitchord
adb install -g app-src/app/build/outputs/apk/dev/debug/*x86_64*.apk
# Hold the port the way another BitChord on the phone would.
adb shell 'nohup toybox nc -L -p 47231 cat >/dev/null 2>&1 &'
sleep 3
echo "=== PORT HELD: $(adb shell 'cat /proc/net/tcp /proc/net/tcp6' | grep -ci ':B87F 0')"
adb logcat -c
adb shell monkey -p $P -c android.intent.category.LAUNCHER 1 >/dev/null
sleep 40
echo "=== PID: $(adb shell pidof $P)"
adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
adb shell cat /sdcard/u.xml | grep -oE 'text="[^"]+"' | head -12
echo "=== CRASHES"
adb logcat -d -b crash | head -20
echo "=== CONNECT"
adb logcat -d -s BitChordConnect | head -12
