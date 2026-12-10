# 올뷰 (AllView)

대용량 문서를 빠르게 여는 안드로이드 문서 뷰어 · 에디터입니다.

| 형식 | 지원 |
|---|---|
| TXT / Markdown / HTML | 보기 · 편집 · 저장 (수백 MB 파일도 청크 단위로 처리) |
| PDF | 보기 (확대 시 고해상도 부분 렌더링, 야간 모드, 페이지 이동) |
| Word (DOCX · DOC) | 보기 |
| PowerPoint (PPTX · PPT) | 보기 |
| 한글 (HWPX · HWP) | 보기 |

## 주요 기능

- **대용량 텍스트**: 파일을 약 16KB 청크로 인덱싱하고 화면에 보이는 부분만 디코딩·측정해 80MB 텍스트도 수 초 안에 열림
- **인코딩 자동 감지**: UTF-8 / UTF-16 / EUC-KR(CP949), BOM·줄바꿈(CRLF) 보존, 수정하지 않은 부분은 원본 바이트 그대로 저장
- **편집**: 실행 취소/다시 실행, 찾기·바꾸기·모두 바꾸기, 줄 이동, 마크다운/HTML 미리보기
- **PDF**: 비트맵 풀·LRU 캐시, 단일 렌더 스레드, 플링·핀치/더블탭 확대, 스크롤바 드래그
- **오피스·한글**: 외부 라이브러리 없이 스트리밍 방식으로 HTML 변환 후 WebView로 표시 (JS 비활성, 외부 네트워크 차단), 변환 결과 캐시
- **암호 문서**: 비밀번호를 입력해 열기
  - PDF (AES·RC4) — Android 15 이상, 또는 Android 12~14 + 최신 Google Play 시스템 업데이트
  - Word·PowerPoint (DOCX·PPTX, Office 2007 Standard / 2010+ Agile 암호화)
  - 비밀번호는 저장하지 않으며, 복호화 결과는 캐시하지 않고 문서를 닫으면 삭제
- **책갈피 · 읽은 위치**: 문서를 닫을 때 읽던 위치(줄 / 페이지 / 비율)를 자동 저장하고 다시 열면 그 위치로 이동, 원하는 위치에 책갈피 추가·이동·삭제(길게 누르기), 최근 문서 목록에 읽은 위치 표시
- **자동 업데이트**: 앱 시작 시(12시간 간격) GitHub 릴리스를 확인해 새 버전이 있으면 안내 → 내려받기 → 패키지명·버전·서명 확인 후 설치 화면 표시. 메뉴에서 수동 확인 및 자동 확인 끄기 가능

## 빌드

요구 사항: JDK 17+, Android SDK (compileSdk 36), minSdk 26

```bash
./gradlew assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

> 릴리스 빌드는 현재 **디버그 키로 서명**됩니다. 스토어 배포 전 `app/build.gradle.kts`의 `signingConfig`를 본인 키로 바꾸세요.

## 알려진 제한

- DOC / PPT / HWP(바이너리)는 실제 파일로 충분히 검증되지 않아 복잡한 레이아웃은 다르게 보일 수 있음
- 오피스·한글 문서는 읽기 전용
- PDF 텍스트 검색 미지원
- 암호가 걸린 HWP·DOC·PPT(97-2003), 배포용 HWP, 엑셀 암호 문서는 미지원
- Android 11 이하에서는 암호 PDF를 열 수 없음
- 자동 업데이트는 같은 키로 서명된 APK끼리만 덮어쓰기 가능 (v1.0.0 사용자는 v1.1.0을 한 번 직접 설치해야 이후부터 자동 업데이트)
