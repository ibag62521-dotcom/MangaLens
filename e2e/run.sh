#!/bin/bash
# 에뮬레이터에서 실제 만화 사이트를 열고, 앱으로 번역한 화면과 진단 로그를 모읍니다.
set +x # Do not print API keys, settings or raw page text.
if [ "${E2E_LIVE_REQUIRED:-0}" = 1 ] && [ -z "${GEMINI_KEY:-}" ]; then
  echo "Live translation requires a configured test secret; mock mode is forbidden." >&2
  exit 2
fi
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
    <string name="e2e_mock">$([ -n "$GEMINI_KEY" ] && echo 0 || echo "${E2E_MOCK:-1}")</string>
    <string name="key">$GEMINI_KEY</string>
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

started=0
start_app() {
  [ $started = 1 ] && return
  adb logcat -c
  adb shell am start -n $PKG/.MainActivity --ez autostart true
  sleep 10
  dismiss
  shot 02-started
  adb shell dumpsys activity services $PKG | head -20 > $OUT/service.txt
  started=1
}

# 1) 보내 주신 원본 스크린샷(번역 전)을 Chrome에 띄워 확인합니다.
if [ -d e2e-pages ]; then
  python3 -m http.server 8000 --directory e2e-pages >/dev/null 2>&1 &
  SRV=$!
  sleep 2
  adb reverse tcp:8000 tcp:8000
  for p in $(ls e2e-pages | grep -oE '^p[0-9]+' | sort -u); do
    adb shell am start -a android.intent.action.VIEW -d "http://localhost:8000/$p.html" com.android.chrome
    sleep 8
    dismiss
    shot "local-$p-a-original"
    start_app
    sleep 75
    dismiss
    shot "local-$p-b-translated"
  done
  adb logcat -d -v time -s MangaLens:I AndroidRuntime:E > "$OUT/local-log.txt"
fi

# 2) 실제 만화 사이트들에서 확인합니다.
n=0
printf 'site\turl\tmode\tocr_events\toverlay_adds\tstale_events\terrors\tassessment\tcoverage_checks\tunresolved_ocr_regions\tvision_tiles\treal_model_successes\n' > "$OUT/site-summary.tsv"
for URL in $URL; do
  [ "$URL" = none ] && continue
  n=$((n+1))
  adb shell am start -a android.intent.action.VIEW -d "$URL" com.android.chrome
  sleep 20
  dismiss
  sleep 8
  dismiss
  shot "site${n}-0-loaded"
  case "$URL" in
    *pocket.shonenmagazine*) tap_text "タテ読み" || adb shell input tap 830 1770; sleep 6 ;;
  esac
  start_app
  adb logcat -c
  sleep 60
  dismiss
  shot "site${n}-p1-translated"
  for i in $(seq 2 $PAGES); do
    case "$URL" in
      *pocket.shonenmagazine*) adb shell input swipe 540 1700 540 700 600 ;;
      *) if [ "$i" = 2 ]; then adb shell input tap 80 1300; else adb shell input swipe 540 1700 540 700 600; fi ;;
    esac
    sleep 8
    shot "site${n}-p${i}-a-original"
    sleep 55
    dismiss
    shot "site${n}-p${i}-b-translated"
  done
  adb logcat -d -v brief -s MangaLens:I AndroidRuntime:E > "$OUT/site${n}-log.txt"
  log="$OUT/site${n}-log.txt"
  ocr=$(grep -c "OCR(정밀)" "$log" || true)
  adds=$(grep -c "ADD " "$log" || true)
  stale=$(grep -c "STALE " "$log" || true)
  errors=$(grep -Ec "AndroidRuntime|내부 오류|번역 실패|글자 인식 실패|표시 오류" "$log" || true)
  mode=mock; [ -n "$GEMINI_KEY" ] && mode=live
  checks=$(grep -c 'COVERAGE total=' "$log" || true)
  unresolved=$(sed -n 's/.*COVERAGE total=[0-9]* unresolved=\([0-9]*\).*/\1/p' "$log" | awk '{s+=$1} END {print s+0}')
  vision=$(grep -c "VISION_TILE index=" "$log" || true)
  successes=$(grep -c "시도: .*✓" "$log" || true)
  assessment=needs_visual_review
  [ "$adds" -eq 0 ] && assessment=no_overlay_observed
  [ "$checks" -eq 0 ] && assessment=no_coverage_check
  [ "$unresolved" -gt 0 ] && assessment=unresolved_ocr_candidates
  if [ "$mode" = live ] && [ "$successes" -eq 0 ]; then assessment=no_real_model_success; fi
  printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n" "$n" "$URL" "$mode" "$ocr" "$adds" "$stale" "$errors" "$assessment" "$checks" "$unresolved" "$vision" "$successes" >> "$OUT/site-summary.tsv"
done

# 3) 버튼 메뉴와 다시 번역(같은 번역은 그대로 두기)을 눌러서 확인합니다.
if [ $started = 1 ]; then
  BX=105; BY=598
  adb shell input swipe $BX $BY $BX $BY 1000   # 길게 누르기: 강제 다시 번역
  sleep 45
  shot ui-1-after-retranslate
  adb shell input tap $BX $BY                  # 짧게 누르기: 메뉴 열기
  sleep 2
  shot ui-2-menu-open
  adb shell input tap 620 600                  # 메뉴의 '버튼 숨기기'
  sleep 3
  shot ui-3-button-hidden
  adb shell cmd statusbar expand-notifications
  sleep 3
  shot ui-4-notification
  adb shell dumpsys notification --noredact | grep -A3 -i "mangalens" | head -40 > $OUT/notification.txt
  cp /tmp/ui.xml $OUT/ui-notif.xml 2>/dev/null
  tap_text "일시정지" && sleep 3 && shot ui-4b-paused-from-notification
  tap_text "다시 시작" && sleep 3
  tap_text "누르면 버튼이 다시 나타나요 · 펼치면 일시정지·종료" || tap_text "버튼 보이기"
  sleep 3
  adb shell cmd statusbar collapse
  sleep 2
  shot ui-5-button-back
fi
[ -n "$SRV" ] && kill $SRV
adb logcat -d -v time -s MangaLens:I AndroidRuntime:E > $OUT/log.txt
adb logcat -d -v time | grep -v -E "chatty|Finsky|GoogleApi" | tail -3000 > $OUT/all.txt
ls -la $OUT
if [ "${E2E_LIVE_REQUIRED:-0}" = 1 ]; then
  # This is an operational gate, not a human-verified translation accuracy score.
  awk -F "\t" 'NR>1 {n++; if ($3!="live" || $5<1 || $7>0 || $9<2 || $10>0 || $12<1) bad++} END {if (!n || bad) exit 1}' "$OUT/site-summary.tsv" || exit 3
fi
