set -u
P=com.dev.bitchord
adb install -g app/build/outputs/apk/dev/debug/*x86_64*.apk
for f in square tall; do
  adb push ci/$f.mp4 /data/local/tmp/$f.mp4 >/dev/null
  adb shell run-as $P mkdir -p files
  adb shell run-as $P cp /data/local/tmp/$f.mp4 files/$f.mp4
done
adb logcat -c
n=0
for spec in square:1.0 tall:1.7778; do
  adb shell am start -n $P/com.music.bitchord.ui.player.ReflectHarnessActivity --es file ${spec%:*}.mp4 --es ratio ${spec#*:} >/dev/null
  sleep 25
  for i in 1 2; do n=$((n+1)); adb exec-out screencap -p > shot$n.png; sleep 1.3; done
  adb shell am force-stop $P
done
adb logcat -d -b crash | head -30
convert shot1.png shot2.png shot3.png shot4.png +append -resize x800 -quality 70 all.jpg
echo "B64BEGIN"; base64 -w 200 all.jpg; echo "B64END"
