# 작업 계약: 실제 FCM dry run으로 질문 도착 알림 발송 처리량 측정 (PR-A: 측정 실행기와 로컬 측정)

- **관련 이슈**: #252 (상위 #235 ⑤, Epic #236)
- **브랜치**: `Test/#252-fcm-dry-run-throughput` (origin/develop be8b962 기준. Orca 브랜치에서 이름 변경 완료)
- **상태**: PR-A 완료 (2026-12-09, PR #253). PR-B(dev 서버 측정, 목표 (2) 판정) 진행 중 (2026-12-12, 브랜치 `Test/#252-fcm-dryrun-dev-result`)

## 목표
실제 FCM에 `sendEach(messages, dryRun=true)`로 500개 묶음을 보내는 측정 실행기를 앱에 둡니다. 측정 대상은 묶음당 시간, 초당 처리량, 첫 호출과 이후 호출의 차이입니다.
이 PR(PR-A)은 로컬 PC에서 측정한 결과까지 담습니다. dev 서버 측정과 목표 (2) 판정 갱신은 머지 뒤 PR-B에서 합니다(`closes #252`는 PR-B).

## 결정 사항 (2026-12-09 사람 선택)
- **측정 위치**: 앱 안의 측정 Runner를 새 프로필로 켭니다. 로컬에서 먼저 재고, 머지 뒤 dev 서버에서도 잽니다.
  - dev 서버는 develop push로만 배포됩니다(`.github/workflows/cd.yml:3-8`, `:84-102`). 그래서 PR을 둘로 나눕니다.
  - dev에서 켜는 방법: GitOps `apps/tikitak-be/dev/docker-compose.yaml:6`의 `SPRING_PROFILES_ACTIVE: dev`에 `fcm-dryrun`을 더하고 실행 플래그 env를 추가합니다. 측정 뒤에는 되돌립니다. GitOps 수정은 사람이 합니다(`gh api`로 6행·44행 확인, 2026-12-09).
- **토큰**: (처음 결정) 가짜 토큰으로 반복 측정하고, 실제 토큰 1개를 500번 반복한 묶음 1개와 비교합니다. → 아래 "결정 변경"에서 실제 토큰 주 측정으로 바꿨습니다.
  - 실제 토큰은 dev DB에 남은 팀원 iOS 토큰입니다. 사람이 넣었습니다(`loadtest/.env`의 `FCM_DRYRUN_REAL_TOKEN`, 커밋 안 함). 로그에는 가려서 남기고, 결과 문서와 GitOps 저장소(평문)에는 넣지 않습니다. 이 PR의 실제 토큰 측정은 로컬에서만 합니다. dev 서버에서 실제 토큰을 쓸지(Komodo 변수 등 평문이 남지 않는 방법)는 PR-B에서 사람이 정합니다(결정 변경 뒤 추가).
- **횟수·병렬도**: 순차(동시 1)와 동시 4를 각 20묶음씩, 각 2회(앱 기동 2번) 잽니다.

### 결정 변경 (2026-12-09 03시, 측정 seq-1 뒤)
- **토큰: 실제 토큰을 주 측정으로 바꿉니다.** 이유 두 가지.
  - 사람 지시: "진짜 토큰으로 측정하라"(2026-12-09).
  - seq-1 실측: 가짜 토큰 묶음은 모두 `UNREGISTERED`이고 묶음당 약 1.3~1.5초, 실제 토큰 묶음(500/500 성공)은 415ms였습니다(`raw/20261209-024816-fcm-dryrun-seq-1-summary.txt`). 가짜 토큰은 실제 경로를 대신하지 못합니다.
- 추가 구현(커밋 1에 포함)
  - `fcm-dryrun.real-token-measure`(기본 false): true면 measure·probe 단계도 실제 토큰으로 보냅니다. `real-token`이 비어 있으면 기동 실패.
  - 묶음·단계 로그에 `token=fake|real` 칸을 둡니다.
  - **한도 브레이크**: 어느 묶음이든 `QUOTA_EXCEEDED`가 하나라도 오면 이후 발송을 모두 멈추고 `FCM dry run measurement stopped: QUOTA_EXCEEDED` 로그를 남깁니다(스크립트 `result=quota-stopped`). 팀원 기기 보호와 "dry run이 한도에 잡히는지" 확인을 겸합니다.
- 측정 계획(바꾼 뒤)
  - 실제 토큰 동시 1 × 20묶음 × 2회(probe 10, 실제 토큰)
  - 실제 토큰 동시 4 × 20묶음 × 2회
  - 가짜 토큰: 이미 잰 seq-1(동시 1)·c4-1(동시 4)을 "실행기 상한은 병렬도와 무관" 확인용으로 씁니다. 기기 영향이 없으므로 c4 1회를 더 잴 수 있습니다.
  - FCM까지의 네트워크 왕복을 `curl` 10회로 따로 잽니다(`raw/`).
- 중단한 회차: 결정을 바꾸려고 백그라운드 측정을 멈췄을 때 seq-2는 앱 기동(Flyway) 중이었고 발송 로그가 없었습니다. 그 로그는 지웠습니다.
- **Firebase 프로젝트**: dev와 prod가 같은 프로젝트입니다(사람 답변). 측정 트래픽이 prod 한도(프로젝트 분당 60만, 미확인: dryRun이 한도에 잡히는지)를 함께 씁니다.
  - 측정 시각은 KST 10:00~10:10과 매시 :00/:15/:30/:45 앞뒤 2분을 피합니다.

## 설계

### 1. 측정 실행기 (커밋 1)

**새 `global/config/FcmDryRunConfig`**
- `PROFILE = "fcm-dryrun & !prod"`. `@Profile(PROFILE)` + `@EnableConfigurationProperties(FcmDryRunProperties.class)`입니다. `LoadTestConfig`(`LoadTestConfig.java:13-18`)와 같은 패턴입니다.
- `loadtest` 프로필과 분리하는 이유: dev 서버에서 `loadtest`를 켜면 `@Primary` 가짜 발송기 때문에 dev 알림 전체가 가짜로 갑니다(`LoadTestPushSender.java:41-43`).

**새 `global/config/FcmDryRunProperties`** (record, prefix `fcm-dryrun`. 잘못된 값이면 compact constructor에서 IAE로 기동 실패)

| 이름 | 기본값 | 범위 |
|---|---|---|
| `run-on-startup` | false | |
| `bundles` | 20 | 1~50 |
| `bundle-size` | 500 | 1~500 |
| `concurrency` | 1 | 1~4 |
| `probe-count` | 0 | 0~20 |
| `real-token` | 없음 | 비어 있으면 실제 토큰 비교를 건너뜀 |

- 숫자는 빈 env 바인딩을 위해 `Integer`로 받고, null이면 기본값을 씁니다(`DailyQuestionOpenedNotificationProperties`와 같은 이유).

**새 `service/notification/push/FcmDryRunMeasureRunner`** (`ApplicationRunner`, `@Profile(FcmDryRunConfig.PROFILE)`)
- `PushSender`를 구현하지 않습니다(`LoadTestConfigTest.java:57`의 `hasSize(2)` 보호).
- `Optional<FirebaseMessaging>`을 받습니다. `run-on-startup=false`면 로그만 남기고 끝, 빈이 없으면 warn 로그 후 끝입니다. 예외를 던지지 않습니다(ArchUnit C9).
- 측정은 별도 스레드 하나에서 돌려 기동을 막지 않습니다(dev 헬스체크 보호).
- **dryRun은 코드에 `true`로 고정합니다.** 설정으로 바꿀 수 없습니다. `FcmPushSender`·`NotificationService`를 거치지 않습니다(`UNREGISTERED` 결과로 DB 토큰이 지워지는 경로 `NotificationService.java:322-340` 회피).
- 메시지 모양은 배치와 같게 합니다. notification title/body(`DailyQuestionOpenedNotificationBatchService.java:111-112`), data `type=DAILY_QUESTION_OPENED`.
- 가짜 토큰은 실제 FCM 토큰 모양(`<22자>:APA91b<134자>`, 영숫자·`-`·`_`)으로 실행마다 무작위로 만듭니다.
- 단계 (한 번 기동에 이 순서로 한 번)
  1. `warmup`: 가짜 1묶음, 동시 1. 첫 호출(인증 토큰 발급, 연결 수립) 비용을 따로 기록합니다.
  2. `measure`: 가짜 `bundles`묶음을 `concurrency`개 전용 고정 풀 스레드로 보냅니다. 각 스레드가 `sendEach(500, true)`를 동기로 부릅니다(배치의 청크 병렬과 같은 모양).
  3. `compare` (`real-token`이 있을 때만): 동시 1로 가짜 1 → 실제 1 → 가짜 1. 실제 묶음은 같은 토큰을 `bundle-size`번 담습니다.
  4. `probe` (`probe-count` > 0일 때만): 가짜 토큰 1개짜리 `sendEach`를 순차로 `probe-count`번 보냅니다. 요청 1건 왕복의 하한을 봅니다.
- 로그 (SLF4J, 측정 스크립트가 grep)
  - 묶음마다: `FCM dry run bundle phase=… token=fake|real index=… size=… concurrency=… offsetMs=… elapsedMs=… success=… failure=… errors={CODE=n,…}`
  - 단계마다: `FCM dry run phase summary phase=… token=fake|real|mixed bundles=… messages=… wallMs=… throughputPerSec=…`
  - 시작·끝: `FCM dry run measurement started …`(설정값, 실제 토큰은 앞 6자·뒤 4자만), `FCM dry run measurement finished.` 중간 예외는 `FCM dry run measurement failed` error 로그 후 끝. 한도 브레이크면 `FCM dry run measurement stopped: QUOTA_EXCEEDED phase=… index=…` warn 후 끝(finished 없음, 결정 변경 절).
- **처리량 정의**: 단계 메시지 수 ÷ 그 단계의 첫 묶음 시작부터 마지막 묶음 끝까지의 벽시계 시간. warmup은 measure에 넣지 않습니다. 메시지 1건 왕복은 "묶음 시간 ÷ (묶음 크기 ÷ 100)"로 **추정**만 합니다(SDK 실행기 100스레드, javap).
- 오류 코드 분포는 `MessagingErrorCode`별로 셉니다. 코드가 없는 예외는 `UNKNOWN`입니다.

### 2. 측정 스크립트·문서·로컬 측정 (커밋 2)
- 새 `loadtest/scripts/run-fcm-dryrun-measure.sh`
  - `measure-lock.sh` 안에서 실행합니다.
  - 이 폴더 compose postgres·redis가 떠 있는지 확인합니다(`working_dir` 라벨).
  - 시각 확인: KST 09:55~10:12면 10:13까지, :00/:15/:30/:45 앞뒤 2분이 걸리면 다음 :03/:18/:33/:48까지 기다립니다(구현하며 "중단" 대신 "대기"로 바꿈. 측정 1회가 수십 초~2분이라 분 % 15가 3~9일 때만 시작).
  - 앱을 `SPRING_PROFILES_ACTIVE=dev,fcm-dryrun`, `FCM_DRYRUN_RUN_ON_STARTUP=true`, `DAILY_QUESTION_OPENED_NOTIFICATION_CRON=-`로 기동합니다.
  - finished/failed 로그를 기다린 뒤 앱을 끄고, 로그를 `loadtest/results/raw/<RUN_ID>-fcm-dryrun-<label>-app.log`로 남깁니다. 로그 안 실제 토큰은 이미 가려져 있습니다.
  - 인자: `--bundles`, `--concurrency`, `--probe-count`, `--with-real-token`(없으면 `FCM_DRYRUN_REAL_TOKEN`을 비워서 넘김), `--label`.
- `loadtest/README.md`에 12절(FCM dry run 측정, 로컬·dev 절차)을 추가합니다.
- `loadtest/.env.example`: 3행 문구("Firebase를 호출하지 않는다")를 이 측정의 예외로 고치고, `FCM_DRYRUN_*` 줄(빈 값)과 주석을 추가합니다.
- 로컬 측정 4회: 순차 20묶음 ×2(실제 토큰 비교, probe 10 포함), 동시 4 20묶음 ×2. 실제 토큰 회차 사이는 1분 넘게 둡니다.
- 새 결과 문서 `loadtest/results/2026-12-09-fcm-dryrun-throughput.md`
  - 집계값마다 원시 파일·구간·표본 수를 적습니다. 계산/추정/가설/콘솔 확인 표기를 씁니다.
  - 로컬 PC(가정 회선)에서 잰 값이라 운영 서버 네트워크를 대표하지 않는다고 적습니다.
  - 목표 (2)는 "로컬 기준 잠정"으로만 적고, 판정은 dev 측정(PR-B)에서 합니다.
- 새 결정 기록 `docs/decisions/2026-12-09-fcm-dryrun-measure-runner.md`와 `docs/decisions/README.md` 색인 행
- 기존 문서 중 이번에 javap로 확인된 사실만 고칩니다. 처리량 판정 문구는 PR-B에서 고칩니다.
  - `docs/decisions/2026-11-30-push-bundle-send.md:46` "이번에 다시 보지 않았다" → javap 근거
  - `docs/decisions/2026-12-01-question-push-rate-retry-resume.md:67`, `:70` → javap로 확인된 부분과 로컬 결과 링크, "판정은 dev 측정 후"
  - `loadtest/results/2026-12-01-question-push-rate-retry.md:210`, `:222` → 같은 방식

## 의도된 동작 변경
- `fcm-dryrun` 프로필이 없으면 **없음**. 새 빈은 등록되지 않습니다.
- `fcm-dryrun`이 있고 `prod`가 없으면: `FcmDryRunProperties`·`FcmDryRunMeasureRunner` 빈이 생깁니다. `run-on-startup=true`일 때만 기동 직후 별도 스레드에서 FCM에 `validate_only` 요청을 보냅니다. 기존 발송 경로·배치·리스너는 그대로입니다.
- `fcm-dryrun,prod`면 등록되지 않습니다.

## 범위: 건드려도 되는 파일
- 새: `src/main/java/kusitms/spin/tikitak/global/config/FcmDryRunConfig.java`, `FcmDryRunProperties.java`
- 새: `src/main/java/kusitms/spin/tikitak/service/notification/push/FcmDryRunMeasureRunner.java`
- 새: `src/test/java/kusitms/spin/tikitak/global/config/FcmDryRunConfigTest.java`, `FcmDryRunPropertiesTest.java`
- 새: `src/test/java/kusitms/spin/tikitak/service/notification/push/FcmDryRunMeasureRunnerTest.java`
- 새: `loadtest/scripts/run-fcm-dryrun-measure.sh`, `loadtest/results/2026-12-09-fcm-dryrun-throughput.md`, `docs/decisions/2026-12-09-fcm-dryrun-measure-runner.md`
- 수정: `loadtest/README.md`, `loadtest/.env.example`, `docs/decisions/README.md`, `docs/decisions/2026-11-30-push-bundle-send.md`, `docs/decisions/2026-12-01-question-push-rate-retry-resume.md`, `loadtest/results/2026-12-01-question-push-rate-retry.md`, 이 계약

## 완료 조건
- [x] `./gradlew test` 통과, `./gradlew spotlessCheck` 통과
- [x] `FcmDryRunMeasureRunnerTest`: mock `FirebaseMessaging`으로
  - `sendEach(anyList(), eq(true))`만 불리고, `sendEach(anyList())`와 `sendEach(anyList(), eq(false))`는 `never()`
  - 한 호출의 메시지 수가 500 이하
  - `real-token`이 없으면 compare 단계 호출이 없고, 있으면 그 토큰만 담은 묶음이 정확히 1번
  - `run-on-startup=false`이거나 `FirebaseMessaging`이 없으면 `sendEach` 호출이 없음
  - 호출 수 = warmup 1 + `bundles` + (compare 3) + `probe-count`
- [x] `FcmDryRunConfigTest`(`ApplicationContextRunner`): 프로필 없음, `prod`, `fcm-dryrun,prod`에서 두 빈 0개, `fcm-dryrun`에서 각 1개. `loadtest` 프로필만으로는 0개
- [x] `FcmDryRunPropertiesTest`: 기본값과 범위 밖 값(0, 51, 501, 5, -1, 21) 거부
- [x] 기존 `LoadTestConfigTest` 그대로 통과(`PushSender` 빈 수 변화 없음)
- [x] `real-token-measure=true`면 measure·probe 묶음에 실제 토큰만 있고, `real-token`이 비어 있으면 기동 실패
- [x] `QUOTA_EXCEEDED`가 온 묶음 뒤로 새 `sendEach` 호출이 없고 stopped 로그가 남음(동시 4에서도 아직 시작하지 않은 묶음은 보내지 않음)
- [x] 묶음·단계 로그에 `token=fake|real`이 있음
- [x] 로컬 측정 4회의 원시 로그가 `loadtest/results/raw/`에 있고, 결과 문서의 집계값이 원시 로그로 다시 계산됨
- [x] 원시 로그와 커밋할 파일 어디에도 실제 토큰 전체 문자열과 Firebase 키가 없음(grep 확인)
- [x] 측정 묶음의 메시지 1건 왕복 추정이 12.5ms를 넘으면, SDK 실행기 크기 조정(`FirebaseOptions` `ThreadManager`) 후속 이슈를 여는 것을 PR-B 할 일로 결과 문서에 적음. 이슈 생성은 사람 승인 후

## 커밋 구성
1. `[Test] FCM dry run 측정 실행기 추가 (#252)`: 설계 1의 main·test 파일
2. `[Test] 로컬 FCM dry run 처리량 측정 결과 (#252)`: 설계 2의 스크립트·문서·결과

## 하지 말 것
- `dryRun=false` 호출, 운영(prod)에서 실행, `FcmPushSender`·`FirebaseConfig`·`LoadTestPushSender`·`LoadTestProperties`·배치·`SecurityConfig` 수정
- 실제 토큰·Firebase 키를 로그 원문, 커밋 파일, 결과 문서, 이슈·PR 본문에 쓰기
- 사람 승인 없이 커밋, push, PR, GitOps 수정, 이슈 생성
- 범위 밖 리팩터링

## 남은 리스크 / 미확인
- dryRun 요청이 프로젝트 분당 60만·기기당 분당 240 한도에 잡히는지 미확인. 결정 변경 뒤 실제 토큰 회차 하나는 같은 기기에 measure 20×500 + compare 500 + probe 10건을 보냄. 기기 한도에 잡힌다면 그 기기 푸시가 잠깐 제한될 수 있음(가설). 완화: `QUOTA_EXCEEDED` 브레이크, 실제 토큰 회차 사이 90초 이상(스크립트 `MIN_REAL_GAP`). 동시 4에서는 브레이크가 걸린 뒤에도 이미 시작한 묶음(최대 3개)은 끝까지 감(verifier 지적).
- dryRun 왕복 시간이 실제 발송과 같은지 미확인(이슈의 가정 그대로).
- `!prod` 보호는 운영 `SPRING_PROFILES_ACTIVE`에 `prod`가 있다는 전제(`2026-11-24-push-sender-loadtest-selection.md:56`, 미확인). 운영에서는 `fcm-dryrun`을 켜지 않고, dryRun 고정과 `run-on-startup` 플래그가 실제 안전장치.
- 로컬 PC 결과는 운영 서버 네트워크를 대표하지 않음. (PR-B) dev 서버도 운영 서버 네트워크를 대표하지 않음(미확인).

## PR-B 결과 (2026-12-12)
- dev 서버 3회(가짜 동시 1, 실제 동시 1, 실제 동시 4)를 쟀다. 사람이 GitOps(`89b45db`, `b16c553`, `a0e9d4b`)와 Komodo 스택 변수(실제 토큰)를 바꿔 재배포했고, 로그는 Komodo 화면에서 복사했다.
- 실제 토큰 초당 1,064.2(동시 1)·1,193.4(동시 4). 100만 토큰 994.2초·887.5초로 **목표 (2) 미달**. 결과: `loadtest/results/2026-12-12-fcm-dryrun-throughput-dev.md`.
- PR-B 범위: dev 결과 문서(새 파일), 로컬 결과 문서·결정 기록 3개와 색인(`docs/decisions/README.md`)·이전 결과 문서의 판정 문구, `loadtest/README.md` 12-3절, 이 계약. 코드 변경 없음.
- 실제 동시 1 회차는 measure·compare 전체가 :30 앞뒤 2분 회피 구간(15:28~15:32) 안이었다(dev Runner에는 시각 검사가 없음). 영향은 미확인.
- 후속 이슈 #255(SDK 실행기·연결 수 조정)를 만들었다. HTTP 연결 풀도 FCM 서버당 100이라 실행기와 함께 조정해야 할 수 있다(미확인).

## 참고
- 조사: javap(firebase-admin 9.4.3) `sendEach(List, boolean)`, 메시지마다 SDK 실행기 제출·동기 HTTP, `ThreadPoolExecutor(100,100,60s)` + `allowCoreThreadTimeOut(true)`, `ApacheHttp2Transport`(경로당 연결 100, 스트림 100), 503 재시도 최대 4회(`fromApp` 기본값 고정)
- `docs/decisions/2026-11-24-push-sender-loadtest-selection.md`, `docs/decisions/2026-11-24-push-sender-interface.md`
- lessons: `docs/lessons-log.md:48`(미확인 유지), `:55`(집계값 출처), `:60`(바뀐 결정 grep)
