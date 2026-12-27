set -u
P=com.dev.bitchord
adb install -g app/build/outputs/apk/dev/debug/*x86_64*.apk
adb shell monkey -p $P -c android.intent.category.LAUNCHER 1 >/dev/null
sleep 30
adb shell am crash $P
sleep 10
echo "=== REPORTS"
adb shell ls /sdcard/Download
adb shell 'head -12 /sdcard/Download/bitchord-crash-*'
