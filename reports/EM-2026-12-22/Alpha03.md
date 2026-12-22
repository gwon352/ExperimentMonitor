# EM 버전 3알파03 변경 내역과 시험 결과

2026-12-22 · `3.1.0-alpha02`에서 `3.1.0-alpha03`으로 변경 · 버전 코드 `30103`

**직접 설치용 파일은 바탕화면의 `em_v3.apk`입니다.** 설치 후 앱 목록에서 **EM 3.1 Test**를 여세요. 메인 화면과 새로 저장되는 최근 LED 촬영 기록에 **버전 3알파03**이 표시됩니다. 기존에 저장된 기록은 바꾸지 않았습니다.

[Alpha 02 대비 코드 변경 전체](Alpha03.patch) · [시험 코드, 재검사 스크립트, JUnit 결과, 화면 캡처와 APK 검증 기록](Alpha03-QA.zip)

## 바뀐 동작

| 상황 | Alpha 02 | Alpha 03 |
|---|---|---|
| 저장된 봇 토큰이 비었거나 읽을 수 없음 | 카메라 화면을 열 때 예외가 발생할 수 있었음 | 원격 수신을 멈추고 토큰 재설정을 안내함. 촬영 화면은 계속 사용할 수 있음 |
| 수신한 명령 번호를 저장하지 못함 | 저장 실패 예외가 수신기 밖으로 전파됨 | 그 명령을 실행하지 않고 수신을 중단함. 저장 공간 확인 안내를 표시함 |
| 설정 변경 뒤 빠르게 메인 화면으로 복귀 | 이전 수신 상태가 유지될 수 있었음 | 화면이 다시 활성화될 때마다 저장된 토큰과 수신 상태를 확인함 |
| ISO와 노출 시간의 허용 오차 끝값 | 일부 정상 기록을 불일치로 처리함 | ISO ±15%, 노출 시간 ±12%의 양쪽 끝값 모두 허용함 |

**운용 주의**　원격 수신이 중단된 동안에는 `/live`와 `/stop` 모두 작동하지 않습니다. 명령 저장 실패 자체로 정기 촬영이 중지되지는 않습니다. 필요하면 휴대폰에서 **자동 중지**를 누르세요. 메인 화면을 벗어나면 기존 동작대로 자동 촬영이 중지되므로 돌아온 뒤에는 **자동 시작**을 다시 눌러야 합니다.

## 코드별 변경

- [TelegramSettingsActivity.kt](../../app/src/main/java/com/example/experimentmonitor/TelegramSettingsActivity.kt)에서 저장값을 디코딩한 배열이 비어 있는지 먼저 검사합니다.
- [TelegramCommandReceiver.kt](../../app/src/main/java/com/example/experimentmonitor/TelegramCommandReceiver.kt)에서 토큰 읽기 실패와 명령 번호 저장 실패를 구분해 `onUnavailable`로 알립니다. 저장은 `Dispatchers.IO`에서 처리하며 성공한 뒤에만 명령을 실행합니다. 코루틴 취소는 그대로 전달합니다.
- [MainActivity.kt](../../app/src/main/java/com/example/experimentmonitor/MainActivity.kt)에서 노란색 수신 경고를 촬영 상태와 분리했습니다. 추가 시험에서 빠르게 복귀한 경우 경고가 남는 현상을 발견해 `repeatOnLifecycle(RESUMED)`로 수신을 다시 시작하도록 보완했습니다.
- [ExposurePlan.kt](../../app/src/main/java/com/example/experimentmonitor/ExposurePlan.kt)에서 오차를 `abs(측정값 - 요청값) / 요청값`으로 계산합니다. 0 이하 값은 제외합니다. [SensorPlanTest.kt](../../app/src/test/java/com/example/experimentmonitor/SensorPlanTest.kt)에 경계 안팎과 비정상 값을 검증하는 시험 3개를 추가했습니다.
- [strings.xml](../../app/src/main/res/values/strings.xml)의 버전 문구를 메인 화면과 [LedCamera.kt](../../app/src/main/java/com/example/experimentmonitor/LedCamera.kt)의 새 촬영 기록에 함께 사용합니다. [빌드 설정](../../app/build.gradle.kts)에 내부 버전과 배포용 서명을 지정했습니다.

셔터 속도 후보, LED 품질 점수, 최대 비교 장수, 전송 재시도 간격은 유지했습니다.

## 자체 시험

| 시험 | 통과 | 확인 내용 |
|---|---:|---|
| 기본 단위 시험 | 54/54 | 예약, 촬영 취소, 노출 복원, 센서 값, 후보 사진 선택 |
| 추가 반복 시험 | 5/5 | 예약 600조합, 노출 복원 2,000회, 센서 10,000조합, 픽셀 배열 1,200개, 허용 오차 경계 |
| Android 화면 시험 | 16/16 | API 26 및 35에서 권한, 설정, 토큰 손상, 경고 해제·재표시와 버전 표시 |
| 화면 렌더링 | 1/1 | API 35에서 화면을 열고 버전 표시 확인 후 캡처 |
| Telegram 모의 통신 | 12/12 | 명령 중복, 저장 실패 시 두 명령 차단, 재시도, 지연 알림, 토큰 미설정 |
| **서로 다른 시험의 합계** | **88/88** | **실패·오류·건너뜀 0건** |

처음 네 항목 76개는 디버그와 배포용 변형에서 각각 실행했습니다. 같은 시험은 합계에 한 번만 포함했습니다. 통신 시험 12개는 별도 JVM에서 모의 저장소와 HTTP 응답을 사용했습니다. 두 변형에서 Android Lint는 각각 오류 0건, 경고 38건이었습니다. 경고는 KTX 사용 권고 16건, 의존성·빌드 도구 업데이트 10건, 미사용 리소스 8건, 저장 방식 2건, 중복 선언과 리소스 폴더 관련 2건입니다.

실기기가 연결되지 않아 후면 카메라 촬영, 실제 장비 표시창의 판독 품질, Telegram 실전송 및 장시간 연속 운용은 확인하지 못했습니다.

## 설치와 서명

- 앱 ID는 `com.example.experimentmonitor.v31field`입니다. V2와 Android Studio 디버그 앱은 별도로 유지됩니다. 각 앱의 설정과 사진은 공유되지 않습니다.
- 새 전용 서명 키를 사용했습니다. 같은 앱 ID의 이전 시험판이 다른 키로 서명돼 있다면 덮어쓰기가 불가능할 수 있습니다. 기존 사진과 설정을 확인하기 전에는 이전 앱을 삭제하지 마세요.
- 배포할 때는 APK만 전달하세요. 이후 업데이트용 키와 암호는 이 PC의 사용자 전용 폴더 `~/.android/experimentmonitor-field/`에 보관했습니다. 폴더를 비공개로 백업해 두세요.
- Android 8.0 이상, 최소 SDK 26, 대상 SDK 37입니다. 디버깅과 테스트 전용 플래그가 꺼져 있음을 확인했고 APK 서명, 압축 파일 무결성, 16KB 정렬 검사를 통과했습니다.
- 파일 크기는 11,606,544바이트입니다. 바탕화면 복사본을 빌드 원본과 바이트 단위로 대조했습니다.

**APK SHA-256**

```text
40b4d5a7a0b6df551653c878a8efcdb937388a8de30f4fbbff7bec09cf990dfb
```
