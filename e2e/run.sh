#!/bin/bash
# 에뮬레이터에서 실제 만화 사이트를 열고, 앱으로 번역한 화면과 진단 로그를 모읍니다.
set -x
OUT=e2e-out
mkdir -p $OUT
PKG=com.example.mangalens
URL="$E2E_URL"
PAGES="${E2E_PAGES:-4}"
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }

adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done'
adb shell wm size
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
adb shell appops set $PKG PROJECT_MEDIA allow

cat > /tmp/settings.xml <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="lang">ja</string>
    <string name="mode">${E2E_MODE:-auto}</string>
    <string name="key_github">$GH_MODELS_TOKEN</string>
</map>
XML
adb push /tmp/settings.xml /data/local/tmp/settings.xml
rm /tmp/settings.xml
adb shell chmod 644 /data/local/tmp/settings.xml
adb shell run-as $PKG mkdir -p shared_prefs
adb shell run-as $PKG cp /data/local/tmp/settings.xml shared_prefs/settings.xml
adb shell rm /data/local/tmp/settings.xml

adb shell pm list packages > $OUT/packages.txt
adb shell 'echo "_ --disable-fre --no-default-browser-check --no-first-run" > /data/local/tmp/chrome-command-line'
adb shell am set-debug-app --persistent com.android.chrome
adb shell am start -a android.intent.action.VIEW -d "$URL" com.android.chrome
sleep 30
shot 00-site
# 사이트의 안내 창이 있으면 닫기 위해 화면 가운데를 한 번 누릅니다.
adb shell input tap 540 1200
sleep 4
shot 01-site-tap

adb logcat -c
adb shell am start -n $PKG/.MainActivity --ez autostart true
sleep 10
shot 02-started
adb shell dumpsys activity services $PKG | head -20 > $OUT/service.txt
sleep 50
shot 03-page1-translated
for i in $(seq 2 $PAGES); do
  # 일본 만화는 왼쪽을 누르면 다음 페이지입니다.
  adb shell input tap 60 1300
  sleep 3
  shot "p${i}-a-original"
  sleep 55
  shot "p${i}-b-translated"
done
adb logcat -d -v time -s MangaLens:I AndroidRuntime:E > $OUT/log.txt
adb logcat -d -v time *:E | tail -200 > $OUT/errors.txt
ls -la $OUT
