# 망가렌즈 (안드로이드 11 이상)

## APK 만들기
방법 A (PC): Android Studio에서 이 폴더 열기 → 휴대폰 USB 디버깅 켜고 연결 → Run.
Gradle 버전을 물으면 8.7, JDK는 17을 선택하세요.

방법 B (설치 없이): GitHub 저장소에 이 폴더 내용을 올리기(.github 폴더 포함)
→ Actions 탭 → Build APK 완료 후 MangaLens-apk 내려받아 설치.

## 사용
- 앱에 Gemini API 키를 입력 (코드에는 키를 넣지 않음)
- 모델: gemini-3.5-flash-lite, 화면이 멈추면 자동 번역
- 공유 중인 화면 이미지가 Google로 전송됨
