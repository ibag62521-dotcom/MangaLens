#!/usr/bin/env bash
set -euo pipefail
awk '/  adb shell input tap \$BX \$BY/ {print "fi"; exit} { print }' e2e/run.sh |
    sed -e 's/sleep 60/sleep 25/g' -e 's/sleep 55/sleep 22/g' -e 's/sleep 45/sleep 20/g' > /tmp/verify-mangalens.sh
bash /tmp/verify-mangalens.sh
adb logcat -d -v brief -s MangaLens:I AndroidRuntime:E > /tmp/manga-force.log
force_ocr=$(awk '/TOAST 이 장면을 강제로 번역해요/{forced=1} /OCR\(정밀\)/ && forced {n++} END{print n+0}' /tmp/manga-force.log)
adb shell am start -W -n com.example.mangalens/.MainActivity
sleep 3
adb shell dumpsys window windows > /tmp/manga-windows.txt
secure=$(awk '/Window #[0-9]+ Window\{/{settings=(/com.example.mangalens\/com.example.mangalens.MainActivity/)} settings && /SECURE/{found=1} END{print found+0}' /tmp/manga-windows.txt)
adb logcat -c
sleep 7
adb logcat -d -v brief -s MangaLens:I AndroidRuntime:E > /tmp/manga-settings.log
settings_ocr=$(grep -c 'OCR(빠른)' /tmp/manga-settings.log || true)
printf 'forced_ocr_runs=%s\nsettings_secure=%s\nsettings_ocr_runs=%s\n' "$force_ocr" "$secure" "$settings_ocr" | tee e2e-out/capture-checks.txt
awk -F '\t' 'NR == 2 && $4 > 0 && $5 > 0 && $7 == 0 { ok = 1 } END { exit !ok }' e2e-out/site-summary.tsv
test "$force_ocr" -gt 0
test "$secure" -eq 1
test "$settings_ocr" -eq 0
