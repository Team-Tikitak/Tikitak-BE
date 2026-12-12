# 실제 FCM 처리량은 `fcm-dryrun & !prod` 프로필의 측정 Runner가 `FirebaseMessaging.sendEach(…, true)`를 직접 불러 잰다

- **날짜**: 2026-12-09
- **관련 이슈**: #252 (상위 #235 ⑤, Epic #236)
- **상태**: 결정됨 (2026-12-09 사람 선택. 측정 위치·토큰·횟수·PR 구성)
- **계약**: [2026-12-09-fcm-dryrun-throughput](../contracts/2026-12-09-fcm-dryrun-throughput.md)

## 상황 (Context)
- 목표 (2) "100만 명에게 약 2~3분 안에 전달"은 가짜 발송기(0ms) 기준으로만 달성했다([2026-12-01-question-push-rate-retry-resume](2026-12-01-question-push-rate-retry-resume.md)). 실제 FCM 왕복 시간을 모른다.
- 지금 구조로는 실제 FCM에 dry run을 보낼 길이 없다.
  - `FcmPushSender`는 1인자 `sendEach(messages)`만 부른다. 이 메서드는 안에서 `sendEach(list, false)`를 부른다(javap `iconst_0`).
  - `loadtest` 프로필은 `@Primary` 가짜 발송기(`LoadTestPushSender`)를 넣는다. dev 서버에서 켜면 dev 알림 전체가 가짜로 간다.
- dev와 prod가 같은 Firebase 프로젝트다(2026-12-09 사람 답변). 측정 트래픽이 prod 한도를 함께 쓴다.

## 검토한 선택지 (Options considered)
**측정 위치·방식**
- a. (채택) 앱 안 `ApplicationRunner`를 새 프로필 `fcm-dryrun & !prod`로 켠다. 로컬에서 먼저 재고, 머지 뒤 같은 jar를 dev 서버에서 프로필을 켜서 잰다.
- b. (기각) `FcmPushSender`에 dryRun 플래그를 넣는다. 운영 발송 경로를 측정 때문에 바꾸게 되고, 설정 실수로 운영 발송이 dry run이 되거나 그 반대가 될 수 있다. `FcmPushSenderTest`·`ExternalCallConnectionTest`의 `sendEach(anyList())` stub도 바뀐다.
- c. (기각) 테스트 트리의 수동 실행 클래스. 운영 jar에 안 들어가는 장점은 있지만, dev 서버에서 돌릴 수 없고 앱의 `FirebaseConfig` 옵션(타임아웃)을 다시 만들어야 한다.
- d. (기각) `loadtest` 프로필 재사용. dev 서버에서 켜면 `@Primary` 가짜 발송기 때문에 dev 알림이 모두 가짜로 간다(`2026-11-24-push-sender-loadtest-selection.md`).

**토큰** (처음에는 a를 골랐다가 첫 측정 뒤 b로 바꿨다)
- a. (처음 채택 → 기각) 실제 FCM 토큰 모양의 무작위 가짜 토큰으로 반복 측정하고, 실제 토큰 1개를 500번 담은 묶음 1개로 비교한다. 기기 한도 영향이 없다는 장점이 있었다. 그러나 첫 회차(seq-1)에서 가짜 토큰은 모두 `UNREGISTERED`이고 묶음당 약 1.3~1.5초, 같은 JVM의 실제 토큰 묶음은 415ms(500건 모두 성공, 약 3.2~3.4배 차이)여서 가짜 토큰이 실제 경로를 대신하지 못했다.
- b. (채택, 2026-12-09 사람 지시 "진짜 토큰으로 측정" + seq-1 결과) 실제 토큰 1개를 묶음 크기만큼 반복해 measure·probe 단계를 보낸다. 기기당 한도에 잡힐 위험은 한도 브레이크(`QUOTA_EXCEEDED` 1건이면 이후 발송 중단)와 회차 간격(90초 이상)으로 줄인다. 가짜 토큰은 기기 영향 없이 병렬도별 상한만 볼 때 쓴다.

## 결정 (Decision)
- `global/config/FcmDryRunConfig`(`PROFILE = "fcm-dryrun & !prod"`) + `FcmDryRunProperties`(prefix `fcm-dryrun`)
  - `run-on-startup`(기본 false), `bundles`(20, 1~50), `bundle-size`(500, 1~500), `concurrency`(1, 1~4), `probe-count`(0, 0~20), `real-token`(없으면 compare 단계 생략).
  - 범위 밖 값은 기동 실패. `toString`은 실제 토큰을 가린다.
- `service/notification/push/FcmDryRunMeasureRunner`
  - **dryRun은 상수 `true`로 고정한다.** 설정으로 바꿀 수 없다.
  - `FirebaseMessaging`을 직접 부른다. `FcmPushSender`·`NotificationService`를 거치지 않으므로 `UNREGISTERED` 결과로 DB 토큰이 지워지지 않는다.
  - `PushSender`를 구현하지 않는다. 발송 경로 선택에 끼어들지 않는다.
  - 측정은 별도 데몬 스레드에서 돈다. dev 서버 기동·헬스체크를 막지 않는다.
  - 단계: warmup 가짜 1묶음(첫 호출) → measure N묶음(`real-token-measure=true`면 실제 토큰, 아니면 가짜)(동시 C, 전용 고정 풀의 각 스레드가 `sendEach(500, true)`를 동기로 부름. 배치의 청크 병렬과 같은 모양) → compare(실제 토큰이 있을 때만) → probe(토큰 1개짜리 순차 호출).
  - 처리량 = 단계 메시지 수 ÷ 그 단계 첫 묶음 시작부터 마지막 묶음 끝까지의 벽시계 시간.
  - 로그에 실제 토큰은 앞 6자·뒤 4자만 남긴다. 묶음·단계 로그에 `token=fake|real`을 남긴다.
  - 어느 묶음이든 `QUOTA_EXCEEDED`가 오면 아직 시작하지 않은 묶음과 이후 단계를 보내지 않는다(`stopped` 로그). 동시 4에서 이미 시작한 묶음(최대 3개)은 끝까지 간다.
  - measure 단계에서 한 묶음의 `sendEach`가 예외를 던지면 풀을 닫고(`shutdownNow`) 이미 보내는 중인 묶음이 끝나기를 최대 30초 기다린 뒤 `failed` 로그를 남긴다. 30초 안에 안 끝나면 `send pool did not terminate` warn 한 줄을 남기고 원래 예외로 끝난다.
- 측정 스크립트 `loadtest/scripts/run-fcm-dryrun-measure.sh`(README 12번)
  - KST 09:55~10:12(운영 질문 도착 알림 10:03)와 매시 :00/:15/:30/:45 앞뒤 2분을 피해서만 시작한다.
  - 실제 토큰 회차 사이를 90초 이상 띄운다. `--real-token-measure`면 measure·probe도 실제 토큰이다.
- PR을 둘로 나눈다. dev 서버는 develop push로만 배포되기 때문이다(`.github/workflows/cd.yml`).
  - PR-A: 측정 실행기와 로컬 측정 결과.
  - PR-B: 머지 뒤 dev 서버 측정, 목표 (2) 판정 갱신, `closes #252`.

## 결과 (Consequences)
- 운영 발송 경로(`FcmPushSender`, 배치, 리스너)와 `loadtest` 프로필은 바뀌지 않는다.
- dev 서버에서 재려면 사람이 GitOps `apps/tikitak-be/dev/docker-compose.yaml`의 `SPRING_PROFILES_ACTIVE`에 `fcm-dryrun`을 더하고 `FCM_DRYRUN_RUN_ON_STARTUP: "true"`를 추가한 뒤, 측정이 끝나면 되돌린다. 되돌리지 않으면 재시작할 때마다 측정이 다시 돈다.
- 측정이 같은 JVM의 SDK 실행기(100 스레드)를 쓴다. dev 서버에서 리스너 알림과 겹치면 서로 영향을 준다(측정 시각을 짧게 잡는다).
- 측정 결과(로컬 PC): [loadtest/results/2026-12-09-fcm-dryrun-throughput.md](../../loadtest/results/2026-12-09-fcm-dryrun-throughput.md). 실제 토큰 1건 왕복 약 59ms, 초당 약 1,276(병렬도 1)·1,434(병렬도 4)로 병렬도를 올려도 상한이 거의 같다. 100만 토큰 약 12~14분, 목표 (2) 로컬 기준 미달(잠정). 실행기 크기 조정 후속 이슈 후보(→ #255).
- 측정 결과(dev 서버, #252 PR-B): [loadtest/results/2026-12-12-fcm-dryrun-throughput-dev.md](../../loadtest/results/2026-12-12-fcm-dryrun-throughput-dev.md). 실제 토큰 초당 약 1,064(병렬도 1)·1,193(병렬도 4), 처리량은 로컬보다 약 17% 낮고, 묶음 중앙값은 458.5ms(로컬 약 375ms)다. 100만 토큰 약 14.8~16.6분으로 **목표 (2) 미달**. 실제 토큰은 Komodo 스택 변수로 넣고 GitOps에는 `${FCM_DRYRUN_REAL_TOKEN}` 참조만 두었다.

## 남은 리스크 / 미확인
- dry run(`validate_only`) 요청이 프로젝트 분당 60만·기기당 분당 240 한도에 잡히는지 미확인.
- dry run 왕복 시간이 실제 발송과 같은지 미확인.
- 실제 토큰 측정은 같은 토큰 1개를 반복한 것이다. 서로 다른 실제 토큰 500개일 때와 같은지는 미확인이다(FCM이 같은 토큰 검증을 캐시할 수 있다, 가설).
- `!prod` 보호는 운영 `SPRING_PROFILES_ACTIVE`에 `prod`가 있다는 전제다(GitOps에서 확인하지 않음). 운영에서는 `fcm-dryrun`을 켜지 않는다. 실제 안전장치는 dryRun 고정과 `run-on-startup` 플래그다.
- 실제 FCM 호출이 실패할 때 SDK 예외 메시지에 토큰이 들어가는지는 미확인이다. 측정 스크립트가 끝난 뒤 로그에서 실제 토큰 전체 문자열을 찾아, 있으면 지우고 실패로 끝낸다.
