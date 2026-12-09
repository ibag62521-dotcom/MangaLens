#!/bin/bash
# 에뮬레이터에서 실제 만화 사이트를 열고, 앱으로 번역한 화면과 진단 로그를 모읍니다.
set -x
OUT=e2e-out
mkdir -p $OUT
PKG=com.example.mangalens
URL="$E2E_URL"
PAGES="${E2E_PAGES:-4}"
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
# 화면에 그 글자가 있으면 누릅니다 (Chrome 안내 창 닫기 등)
tap_text() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1 || return 1
  local b=$(grep -oE "text=\"$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" /tmp/ui.xml | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | head -1)
  [ -z "$b" ] && return 1
  local n=($(echo "$b" | grep -oE '[0-9]+'))
  adb shell input tap $(( (n[0]+n[2])/2 )) $(( (n[1]+n[3])/2 ))
  echo "tapped $1"
}
dismiss() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  for t in "Wait" "No thanks" "すべてのCookieを受け入れる" "同意する" "閉じる" "Got it"; do
    grep -q "text=\"$t\"" /tmp/ui.xml 2>/dev/null && tap_text "$t" && sleep 2
  done
}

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
adb shell 'echo "_ --disable-fre --no-default-browser-check --no-first-run --disable-features=Translate,TranslateUI" > /data/local/tmp/chrome-command-line'
adb shell am set-debug-app --persistent com.android.chrome
# Chrome이 알림 권한 안내 창을 띄우지 않도록 미리 허용합니다.
adb shell pm grant com.android.chrome android.permission.POST_NOTIFICATIONS
adb shell am start -a android.intent.action.VIEW -d "$URL" com.android.chrome
sleep 20
dismiss
sleep 10
dismiss
# 만화 뷰어를 전체 화면(拡大)으로 엽니다.
tap_text "拡大"
sleep 8
dismiss
shot 00-site
cp /tmp/ui.xml $OUT/ui-site.xml 2>/dev/null

adb logcat -c
adb shell am start -n $PKG/.MainActivity --ez autostart true
sleep 10
dismiss
shot 02-started
adb shell dumpsys activity services $PKG | head -20 > $OUT/service.txt
sleep 50
dismiss
shot 03-page1-translated
for i in $(seq 2 $PAGES); do
  # 일본 만화는 왼쪽을 누르면 다음 페이지입니다.
  adb shell input tap 60 1300
  sleep 6
  shot "p${i}-a-original"
  sleep 60
  dismiss
  shot "p${i}-b-translated"
done
adb logcat -d -v time -s MangaLens:I AndroidRuntime:E > $OUT/log.txt
adb logcat -d -v time | grep -v -E "chatty|Finsky|GoogleApi" | tail -3000 > $OUT/all.txt
adb logcat -d -v time *:E | tail -200 > $OUT/errors.txt
ls -la $OUT
