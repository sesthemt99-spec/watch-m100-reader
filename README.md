[![Build APK](https://github.com/sesthemt99-spec/watch-m100-reader/actions/workflows/build-apk.yml/badge.svg?branch=main)](https://github.com/sesthemt99-spec/watch-m100-reader/actions/workflows/build-apk.yml)
[![Latest Release](https://img.shields.io/github/v/release/sesthemt99-spec/watch-m100-reader?include_prereleases&sort=date&display_name=release&label=Latest%20Release)](https://github.com/sesthemt99-spec/watch-m100-reader/releases/tag/latest)

**📥 [최신 APK 다운로드 (Releases/latest)](https://github.com/sesthemt99-spec/watch-m100-reader/releases/tag/latest)**

# Watch M100 Reader

워치 M100 스마트워치용 개인 TXT 리더 앱입니다 (`minSdk 26`, Kotlin).

## 주요 기능

- 내부 저장소 TXT 파일 열기 및 인코딩 판별·청크 읽기
- 좌우 터치 및 물리 버튼/볼륨키 페이지 이동
- 90도 화면 회전, 회차·퍼센트 점프, 줄·문단 간격 조절
- 책갈피 및 독서 설정 자동 저장
- GitHub Releases(`latest`) 기반 앱 내 업데이트 확인, 다운로드 및 `FileProvider` 설치 (`REQUEST_INSTALL_PACKAGES`)

## 배포 및 CI/CD (GitHub Actions)

- 워크플로우: `.github/workflows/build-apk.yml`
- 고정 서명 키스토어(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`)로 릴리스 APK 빌드 및 서명 검증
- `main` 병합 시 `latest` 프리릴리스에 `versionCode`가 포함된 APK 업로드, `v*` 태그 푸시 시 버전 릴리스 생성

## 설치 및 업데이트 안내

1. **최초 설치**: `Releases`에서 서명된 APK를 내려받아 워치에 설치합니다 (기존 디버그 서명 앱이 있다면 먼저 삭제 후 설치).
2. **이후 업데이트**: 앱 내 **업데이트** 메뉴 또는 자동 확인(12시간 주기)으로 새 버전을 내려받아 설치합니다.
3. **최초 1회 권한**: 설치 화면이 열리지 않으면 설정에서 **출처를 알 수 없는 앱 허용**을 켜주세요.
