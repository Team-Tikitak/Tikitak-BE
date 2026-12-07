# 작업 계약: 질문 도착 알림 속도 조절·재시도·재개·중복 방지

- **관련 이슈**: #241 (상위 #235 ④, Epic #236 ⑤)
- **브랜치**: `Refactor/#241-question-push-rate-retry-resume` (origin/develop 86a8ffb 기준. Orca 브랜치에서 이름 변경 완료)
- **상태**: 완료 (2026-12-01, PR #246)

## 목표
오늘의 질문 도착 알림 배치에 다음을 넣습니다.
- 인스턴스 내부 토큰 버킷: FCM 한도의 80%인 초당 8,000건, 60초 선형 램프업
- 429·5xx 실패 토큰 백오프 재시도
- DB 진행 기록: 같은 날 중복 발송을 막고, 중단된 실행을 이어서 보냄

목표 (2) "약 2~3분 안에 전달"은 계산과 가짜 발송기 실측으로 판정합니다.

## 결정 사항 (2026-12-01 사람 선택)
- **진행 기록은 DB 새 테이블(V27)에 둡니다.**
  - `(type, run_date)`를 유니크로 둔 행 하나가 같은 날 중복 방지, 인스턴스 간 실행 선점, 재개 커서를 함께 맡습니다.
  - Redis는 기각했습니다. 운영 Redis가 재배포 때 다시 만들어진 기록이 있고(메모리 2026-11-05), 영속성 설정을 확인하지 못했습니다(GitOps 저장소, 미확인).
- **토큰 버킷은 배치 전용으로 직접 구현합니다.** 의존성은 추가하지 않습니다.
  - 리스너 5곳(`NotificationEventListener`)의 개별 알림에는 적용하지 않습니다.
  - 시계와 sleep을 주입할 수 있게 만듭니다.
- **재시도는 실패 토큰만 다시 보냅니다. 429가 오면 버킷 전체를 멈춥니다.**
  - 대상: `QUOTA_EXCEEDED`·`UNAVAILABLE`·`INTERNAL`, 호출 전체 예외 중 `RESOURCE_EXHAUSTED`·`UNAVAILABLE`·`INTERNAL`
  - 최대 3회 재시도합니다.
  - 429: 버킷을 Retry-After만큼 멈춥니다. 헤더가 없거나 정수 초가 아니면 60초입니다(FCM 권고, 베이스라인 `:220-232`).
  - 5xx: 1→2→4초 지수 백오프입니다.
  - 재시도를 다 써도 실패하면 토큰 수를 세고 로그만 남깁니다. 푸시 전용이라 다음 날 재처리는 하지 않습니다.
- **목표 (2) 판정**: 계산과 가짜 발송기 실측으로 합니다. SDK 실행기(100 스레드) 상한은 리스크로 적고, 실행기 크기는 바꾸지 않습니다.

## 설계 (오케스트레이터 제안, 승인 대상)

### 1. 재시도할 수 있는 결과 구분 (커밋 1)

**`PushStatus`, `PushResult`**
- `PushStatus`에 `RETRYABLE`을 추가합니다.
- `PushResult`에 `Duration retryAfter`(nullable) 필드를 더하고, 팩토리 `retryable(errorCode, errorMessage, retryAfter)`를 추가합니다.
  - 운영 코드에서 `new PushResult`는 `PushResult.java` 안의 팩토리에서만 씁니다(grep 2026-12-01). 테스트(`FcmPushSenderTest`)에는 직접 생성이 있습니다.

**`FcmPushSender`**
- 토큰별 결과
  - `QUOTA_EXCEEDED`·`UNAVAILABLE`·`INTERNAL`은 `RETRYABLE`로 돌려줍니다.
  - Retry-After는 `exception.getHttpResponse().getHeaders()`의 `retry-after`에서 정수 초만 읽습니다.
  - 나머지는 지금과 같습니다(`UNREGISTERED`는 `INVALID_TOKEN`, 그 외는 `FAILED`).
- 호출 전체 `FirebaseMessagingException`
  - `getErrorCode()`가 `RESOURCE_EXHAUSTED`·`UNAVAILABLE`·`INTERNAL`이면 전 토큰을 `RETRYABLE`로, 그 외는 지금처럼 `FAILED`로 돌려줍니다.

**`NotificationService`**
- `handleResults`는 `RETRYABLE`을 `FAILED`와 같은 warn 로그로 처리합니다. 리스너 경로의 동작은 그대로입니다.
- `sendPushOnly`는 `void` 대신 `PushOnlyResult(List<PushTarget> retryTargets, boolean quotaExceeded, Duration retryAfter)`를 돌려줍니다.
  - `retryAfter`는 묶음 안 **429 결과**의 Retry-After 중 가장 긴 값입니다. 5xx 결과에 붙은 Retry-After는 넣지 않습니다(2026-12-01 사람 결정, verifier 지적. 5xx는 백오프만 씀).
  - 결과 길이가 어긋나면 지금처럼 처리하지 않고, 빈 결과를 돌려줍니다.

**`LoadTestPushSender`, `LoadTestProperties.Push`**
- 설정 `quota-exceeded-rate`, `unavailable-rate`, `retry-after-seconds`를 추가합니다.
- 토큰별 해시로 `RETRYABLE`을 만들고, 비율 합은 1 이하로 검증합니다.
- 결과는 시도마다 바뀌어야 하므로 해시에 호출 순번을 섞습니다. 그래야 재시도가 성공할 수 있습니다.

### 2. 토큰 버킷과 재시도 (커밋 2)

**새 `service/notification/push/PushRateLimiter`** (배치 실행마다 새로 만듦)
- `acquire(int tokens)`는 필요한 만큼 블로킹합니다.
- 속도는 시작부터 램프업 시간 동안 `rate × max(1, 경과초)/rampUpSeconds`로 선형 증가하고, 그 뒤로는 `rate`입니다.
- `pauseFor(Duration)`은 모든 `acquire`를 그 시각까지 멈춥니다. 늦은 쪽이 이깁니다.
- `Clock`과 sleeper를 주입받고, 스레드 안전(`synchronized`)합니다.

**배치(`sendBundle` 주변)**
- 묶음을 보내기 전에 `acquire(토큰 수)`를 부릅니다.
- `retryTargets`가 비어 있지 않으면 최대 3회까지 다음을 반복합니다.
  1. 429였으면 `pauseFor(retryAfter ?: 60초)`, 아니면 그 작업 스레드에서 백오프 sleep을 합니다.
  2. `acquire(재시도 토큰 수)`를 부릅니다.
  3. `sendPushOnly(재시도 대상)`을 부릅니다.
- 재시도 중에도 세마포어는 쥐고 있습니다(병렬도 기본 1).

**회원 success/failure**
- 지금처럼 "묶음 호출이 예외 없이 끝났는가"로 셉니다. 지금도 `FAILED` 토큰 회원은 success로 셉니다.
- 재시도 소진은 새 지표로 따로 셉니다.

**새 지표**
- `notification.batch.push.retry{type,reason=quota|server}`: 재시도한 토큰 수
- `notification.batch.push.retry.exhausted{type}`: 소진 토큰 수
- `notification.batch.rate.wait.duration{type}`: `acquire` 대기 시간

**Properties: `DailyQuestionOpenedNotificationProperties`에 `Integer`로 추가하고, null이나 1 미만이면 기본값을 씁니다.**

| 이름 | 기본값 |
|---|---|
| `rate-per-second` | 8000 |
| `ramp-up-seconds` | 60 |
| `max-retries` | 3 |
| `retry-initial-backoff-ms` | 1000 |
| `quota-default-wait-seconds` | 60 |

`application.yaml`에는 env 줄을 둡니다. 측정에서 바꿔야 하는 `rate-per-second`·`ramp-up-seconds`만 둡니다.

### 3. 진행 기록·중복 방지·재개 (커밋 3)

**V27 `notification_batch_run`**

| 컬럼 | 비고 |
|---|---|
| `id` | |
| `type` varchar | |
| `run_date` date | |
| `status` | `RUNNING`/`COMPLETED`/`FAILED` |
| `last_completed_member_id` bigint | 기본 0 |
| `resume_count` int | 기본 0 |
| `started_at` | |
| `heartbeat_at` | |
| `completed_at` | null 허용 |

- `UNIQUE(type, run_date)`를 둡니다.
- 엔티티는 `domain/notification/entity/NotificationBatchRun`, 리포지토리는 `repository/notification/NotificationBatchRunRepository`입니다.
- 상태 변경은 새 `service/notification/NotificationBatchRunService`가 `@Transactional`로 합니다(ArchUnit C2).

**선점** (배치 시작, `run_date` = `KstDateProvider.today()`)
- `INSERT ... ON CONFLICT (type, run_date) DO NOTHING`을 실행합니다. 넣었으면 커서 0부터 시작합니다.
- 충돌하면 기존 행을 봅니다.
  - `COMPLETED`: 건너뛰고 info 로그를 남깁니다(같은 날 중복 방지).
  - `RUNNING`이고 `heartbeat_at`이 30분 이내: 건너뜁니다(다른 인스턴스가 실행 중). (승인 때는 10분. PR 리뷰 반영 때 30분으로 바꿈, 아래 "PR 리뷰 반영")
  - `RUNNING`이고 30분 넘게 멈춤, 또는 `FAILED`이고 `resume_count` < 3: 조건부 UPDATE로 선점합니다.
    - 조건: `WHERE id=? AND status=? AND heartbeat_at=?`
    - 선점하면 `resume_count + 1`, `RUNNING`으로 바꾸고 `last_completed_member_id`부터 재개합니다.
    - 영향 행이 0이면 건너뜁니다(다른 인스턴스가 먼저 선점).
  - 그 밖(`FAILED`이고 3회 소진): 건너뛰고 warn 로그를 남깁니다.

**커서 전진**
- 제출 순서대로 청크 목록을 둡니다.
- 청크가 끝나면, 앞에서부터 연속으로 끝난 청크의 마지막 회원 id까지 `last_completed_member_id`와 `heartbeat_at`을 UPDATE합니다(동기화).
- 병렬도 N이면 재개할 때 최대 N개 청크(N×1,000명)가 다시 발송될 수 있습니다.

**종료 처리**
- 정상 종료: `COMPLETED`, `completed_at`
- 페이지 조회 실패나 작업 `Error`: `FAILED`로 바꾼 뒤 원래 예외를 전파합니다.
  - `FAILED`로 바꾸는 것 자체가 실패하면 로그만 남기고 원래 예외를 전파합니다.
- 앱 종료·크래시로 `RUNNING`이 남은 경우: 30분 뒤 재개 대상이 됩니다.

**재개 트리거**
- 새 `@Scheduled(initialDelay = 5분, fixedDelay = 5분)` 메서드가 위 선점 규칙으로 오늘 행만 재개합니다(`initialDelay`는 커밋 3에서 더함. 기동 직후 DB를 읽지 않음).
- 오늘 행이 없으면 아무것도 하지 않습니다. 자정 cron을 놓친 날을 새로 시작하지는 않습니다.
- 스케줄러 풀이 1이라 같은 인스턴스에서 배치와 동시에 돌지 않습니다.

**재개 시 로그·지표**
- started 로그에 `resumedFromMemberId`, `resumeCount`를 추가합니다.
- `recipientCount`는 지금처럼 전체 수입니다.

**loadtest**
- 같은 날 반복 측정이 막히므로, `run-batch-measure.sh`가 실행 전에 `notification_batch_run`의 해당 type 행을 지웁니다.
- `working_dir` 확인(lessons `:62`) 뒤에 실행합니다.

### 4. 측정과 판정 (커밋 4)

**측정 회차** (100만 시드 재사용, 없으면 재시드)
- (a) 100만, 0ms, 버킷 8,000/s, 램프업 60초, ~~병렬도 2~~ → **병렬도 4** (승인 때는 병렬도 2(2026-12-01 사람 결정). 측정 뒤 2026-12-01 사람 결정으로 4로 바꿈. 이유: 병렬도 2는 버킷 빈 구간 손실 약 15초로 180초를 근소하게 넘음(180.6·182.4초). 아래 "운영 병렬도", "측정 결과" 참고)
- (a') 참고 1회: 같은 조건에 병렬도 1(운영 기본값). 예상 약 189초(계산)를 실측으로 확인 → 실측 222,440ms("측정 결과")
- (b) 10만, 0ms, `unavailable-rate` 0.01, `quota-exceeded-rate` 0.001, `retry-after-seconds` 5 → 100만 시드에서 비율을 낮춰 잼("구현 중 결정")

**계산**
- `T = N/R + ramp/2`. N = 토큰 1,053,803개, R = 8,000이면 161.7초입니다.
- 정의상 실제 측정값 (a)가 이 값보다 짧을 수 없습니다(버킷 하한).

**판정**
- (a) 병렬도 4 `elapsedMs` ≤ 180,000이면 "가짜 발송기 기준 달성"입니다(2026-12-01 기준 병렬도를 2에서 4로 바꿈).
- 실제 FCM에서의 상한(SDK 실행기 100 ÷ 왕복 시간)은 미확인 리스크로 적습니다.
- (b)는 재시도·소진 지표를 기록합니다.

**운영 병렬도**
- 기본 1을 유지합니다.
- 근거: #240 실측에서 100만 0ms 병렬도 1이 약 38,400건/초(1,053,803 ÷ 27.434초, 계산)로 8,000/s보다 빨랐습니다. 실제 상한은 SDK 실행기입니다.
- **병렬도 1의 한계 (2026-12-01 커밋 2 verifier 지적)**: 버킷은 쉬는 동안 허용량을 쌓지 않으므로, 병렬도 1이면 작업 스레드의 토큰 조회·발송 시간이 버킷 시간에 그대로 더해집니다. 100만 기준 count 4.3초 + 버킷 161.7초 + 조회·발송 22.9초 ≈ 189초(#240 결과 `:247`, `:257` 값으로 계산)로 180초를 넘습니다. 병렬도 2 이상이면 다른 작업이 이어서 예약해 겹칩니다.
- **사람 결정 (2026-12-01)**: 지금 실제 사용자는 100만에 크게 못 미치므로, 버킷에 허용량 누적(burst)을 넣지 않고 운영 기본 병렬도 1을 유지합니다. 목표 (2)는 병렬도 2에서 측정해 판정하고, 실제 사용자가 그 규모에 가까워지면 env(`DAILY_QUESTION_OPENED_NOTIFICATION_PARALLELISM`)로 병렬도를 올립니다. 기각한 것: 버킷에 500토큰 누적 허용(지금 규모에서 얻는 것이 없음), 운영 기본 병렬도 2(DB 커넥션 1개 추가 사용).
- **사람 결정 (2026-12-01, 측정 뒤)**: 목표 (2) 판정 병렬도를 2에서 **4**로 바꿉니다. 병렬도 2 두 회차가 180,591·182,411ms로 180초를 근소하게 넘었고, 원인이 병렬도 2의 버킷 빈 구간 손실(약 15초)이기 때문입니다. 운영 기본 1은 유지하고, 사용자가 100만 규모에 가까워지면 env로 **4**로 올립니다(위 "병렬도 2에서 측정해 판정", "병렬도를 올립니다"는 이 결정으로 대체).

## 의도된 동작 변경
| 경우 | 이전 | 이후 |
|---|---|---|
| 정상 실행(오늘 첫 실행) | 바로 최대 속도로 발송 | 행 INSERT 뒤 버킷 속도(60초 램프업, 8,000/s)로 발송, 끝에 `COMPLETED` |
| 같은 날 두 번째 실행(두 인스턴스 동시 또는 재시작 후 cron) | 다시 전원 발송 | `COMPLETED`이거나 30분 이내 `RUNNING`이면 건너뜀 |
| 실행 중 앱 종료·크래시 | 남은 회원은 발송 안 됨 | 30분 뒤 재개 스케줄러(5분 주기, 다른 인스턴스 포함)가 마지막 연속 완료 커서부터 이어 보냄. 진행 중이던 청크는 다시 갈 수 있음 |
| 키셋 페이지 조회 실패 | 넘긴 청크 대기 후 예외 전파 | 같음 + 행 `FAILED`. 재개 스케줄러가 최대 3회 이어 보냄 |
| 작업 `Error`·빠져나온 `RuntimeException` | 모든 작업 대기 후 같은 예외 전파 | 같음 + 행 `FAILED` |
| 진행 기록 DB 쓰기 실패(선점 INSERT·SELECT) | 해당 없음 | 예외 전파, 발송 안 함(스케줄러 로그). INSERT가 실패했다면 오늘 행이 없어 재개 스케줄러도 다시 시작하지 않음(설계상 의도). INSERT가 성공하고 바로 뒤 SELECT가 실패해도 같은 트랜잭션(`NotificationBatchRunService.claimOrStart`)이라 INSERT가 롤백되어 결과가 같음(2026-12-01 critic 지적, 코드 확인) |
| 진행 기록 DB 쓰기 실패(커서 UPDATE) | 해당 없음 | 작업 안에서 잡아 error 로그, 발송은 계속. 커서가 덜 전진해 재개 시 더 많이 중복될 수 있음 |
| 진행 기록 DB 쓰기 실패(`COMPLETED`·`FAILED` UPDATE) | 해당 없음 | error 로그만, 원래 흐름(정상 반환 또는 원래 예외 전파) 유지. `RUNNING`이 남아 30분 뒤 재개되면 커서 이후만 다시 감 |
| FCM 토큰별 `QUOTA_EXCEEDED`(429) | `FAILED` warn 로그, 끝 | (배치) 버킷 전체를 Retry-After(없으면 60초) 멈춘 뒤 그 토큰만 재시도, 최대 3회. (리스너) `RETRYABLE` 같은 warn 로그, 재시도 없음 |
| FCM 토큰별 `UNAVAILABLE`·`INTERNAL` | `FAILED` warn 로그 | (배치) 1→2→4초 백오프 재시도. (리스너) 같은 warn 로그 |
| 호출 전체 예외 `RESOURCE_EXHAUSTED`·`UNAVAILABLE`·`INTERNAL` | 전 토큰 `FAILED` | 전 토큰 `RETRYABLE` → 배치는 위와 같이 재시도, 리스너는 같은 warn 로그 |
| 재시도 소진 | 해당 없음 | `retry.exhausted` 증가, warn 로그. 회원 success/failure 집계는 바뀌지 않음 |
| 재시도 중 `sendPushOnly` 예외(토큰 삭제 DB 오류 등) | 해당 없음 | 그 묶음 회원 failure(첫 시도의 예외와 같은 처리), 재시도 중단 |
| 리스너 경로 `send` | — | 로그 문구·레벨 같음. `LoadTestPushSender` 지표에 `RETRYABLE` 태그 추가 |
| (커밋 3 추가) 대상 수 count 쿼리 실패 | 예외 전파 | 선점을 count보다 먼저 하므로 행 `FAILED` 후 같은 예외 전파(재개 대상) |
| (커밋 3 추가, 사람 결정) 버킷·재시도 대기 중 인터럽트 | 해당 없음 | 그 청크는 완료로 치지 않아 커서가 넘지 않음, 배치 끝에 `COMPLETED` 대신 `FAILED`(재개 대상). 회원 집계는 커밋 2대로(첫 대기 → failure, 재시도 대기 → 소진) |
| (커밋 3 추가, 사람 결정) 선점당한 이전 실행의 커서·상태 UPDATE | 해당 없음 | `resume_count`가 선점 때 값과 다르면 0행 → warn 로그, 그 실행은 더 이상 기록을 쓰지 않음 |
| (PR 리뷰 ①) 청크 작업에서 빠져나온 예외·limiter 대기 인터럽트가 생긴 뒤 | 남은 페이지를 계속 읽고 청크를 계속 제출 | 배치 스레드가 다음 페이지 조회 전과 세마포어 획득 뒤에 확인해 새 청크 제출을 멈춤(획득했으면 반납), warn 로그. 넘긴 청크만 기다리고 끝 처리(예외 전파·`FAILED`)는 같음. 제출하지 않은 회원은 집계에 들어가지 않고 재개 때 보냄 |
| (PR 리뷰 ②) 재시도 소진 시 마지막 결과가 429 | 소진 지표·warn 로그만 | 같음 + 다시 보내지 않고 limiter `pauseFor`(④ 상한 적용). 마지막 결과가 5xx면 걸지 않음 |
| (PR 리뷰 ③) 토큰별 오류에 `MessagingErrorCode`가 없음 | `FAILED`(오류 코드 null) | 플랫폼 `ErrorCode`가 `RESOURCE_EXHAUSTED`·`UNAVAILABLE`·`INTERNAL`이면 `RETRYABLE`(오류 코드 이름은 플랫폼 코드, Retry-After 같은 방식). `RESOURCE_EXHAUSTED`는 429로 봄. 그 밖은 지금처럼 `FAILED`(오류 코드 null) |
| (PR 리뷰 ④) 429 정지 시간이 상한보다 김 | Retry-After(또는 기본 대기) 그대로 정지 | `quota-max-wait-seconds`(기본 120초, null·1 미만이면 기본값)로 자르고 warn 로그 1줄 |

트랜잭션: 발송은 지금처럼 `NOT_SUPPORTED`이고 토큰 삭제는 `deleteDeviceTokens` 트랜잭션입니다. 진행 기록 쓰기는 각각 짧은 별도 트랜잭션(`NotificationBatchRunService`)이며, 발송 호출을 감싸지 않습니다(결정 기록 `2026-11-05-external-call-outside-transaction.md`). 커서 UPDATE는 작업 스레드에서 실행되므로 커넥션은 동시에 최대 `parallelism`+1개 그대로입니다(키셋 1 + 작업 N, 커서 UPDATE는 작업 안에서 발송 뒤 순차).

## 범위: 건드려도 되는 파일
- `src/main/java/kusitms/spin/tikitak/service/notification/push/{PushStatus,PushResult,FcmPushSender,LoadTestPushSender}.java`, 새 `PushRateLimiter.java`
- `src/main/java/kusitms/spin/tikitak/service/notification/{NotificationService,DailyQuestionOpenedNotificationBatchService}.java`, 새 `NotificationBatchRunService.java`
- 새 `domain/notification/entity/NotificationBatchRun.java`(+ 필요하면 `domain/notification/enums/NotificationBatchRunStatus.java`), 새 `repository/notification/NotificationBatchRunRepository.java`
- `src/main/resources/db/migration/V27__create_notification_batch_run.sql`
- `global/config/{DailyQuestionOpenedNotificationProperties,LoadTestProperties}.java`, `src/main/resources/application.yaml`(위 env 줄)
- 테스트: `FcmPushSenderTest`, `NotificationServiceTest`, `LoadTestPushSenderTest`, `DailyQuestionOpenedNotificationBatchServiceTest`, `DailyQuestionOpenedNotificationPropertiesTest`, `LoadTestConfigTest`, 새 `PushRateLimiterTest`, 새 `NotificationBatchRunServiceTest`, 새 `NotificationBatchRunRepositoryIntegrationTest`(`IntegrationTest`), 필요하면 `support/fake`에 fake 리포지토리
- 측정·문서: `loadtest/scripts/run-batch-measure.sh`, `loadtest/.env.example`, `loadtest/README.md` 11절, 새 결과 `loadtest/results/2026-12-0X-question-push-rate-retry.md` + `raw/`, 새 결정 기록 `docs/decisions/2026-12-0X-question-push-rate-retry-resume.md` + `docs/decisions/README.md` 한 줄, 이 계약

## 완료 조건
- [x] `./gradlew test`, `./gradlew spotlessCheck`, `./gradlew integrationTest` 통과 — 2026-12-01 15:30~15:36 verifier 실행
- [x] 커밋 1 테스트
  - `FcmPushSender`: 토큰별 `QUOTA_EXCEEDED`(Retry-After 있음/없음/정수 아님), `UNAVAILABLE`, `INTERNAL` → `RETRYABLE`. `INVALID_ARGUMENT` → `FAILED`. 호출 전체 `RESOURCE_EXHAUSTED` → 전 토큰 `RETRYABLE`, `PERMISSION_DENIED` → `FAILED`
  - `NotificationService.sendPushOnly`: `retryTargets`가 `RETRYABLE` 토큰과 `eq`로 일치(lessons `:53`), `quotaExceeded`와 최대 `retryAfter`. `send`(리스너)는 `RETRYABLE`에 warn 로그만 남기고 토큰을 지우지 않음
  - `LoadTestProperties` 비율 합 검증, `LoadTestPushSender`가 설정 비율대로 `RETRYABLE`을 냄
- [x] 커밋 2 테스트
  - `PushRateLimiter`(가짜 시계): 램프업 중과 뒤의 누적 허용량이 식과 맞음, `pauseFor` 동안 `acquire`가 기다림, 늦은 pause가 이김
  - 배치
    - 429 → `pauseFor(Retry-After)` 후 그 토큰만 재전송
    - 5xx → 백오프 1→2→4초 sleep, 최대 3회 후 소진 지표
    - 재시도에서 성공하면 더 보내지 않음(`times` 고정)
    - 비재시도 `FAILED`는 재전송하지 않음(`never()`, lessons `:33`)
  - Properties: 5개 값의 미설정·0·음수 → 기본값, 설정값 바인딩(`propertiesRunner`, lessons `:34`). main `application.yaml` env 없이 바인딩
- [x] 커밋 3 테스트
  - 단위: 선점 분기 6개(새로 넣음, `COMPLETED`, 최근 `RUNNING`, 오래된 `RUNNING`, `FAILED`이고 `resume_count` < 3, `FAILED` 소진)마다 발송 여부와 시작 커서를 고정. 건너뛰는 분기는 `sendPushOnly`를 `never()`로 고정
  - 병렬도 2 이상에서 청크가 순서 없이 끝나도 커서가 연속 완료 구간의 끝까지만 감
  - 페이지 조회 실패 → `FAILED`로 바꾼 뒤 같은 예외 객체 전파
  - `COMPLETED` UPDATE 실패 시 정상 반환
  - 통합(Testcontainers Postgres): V27 적용, `ON CONFLICT DO NOTHING` 두 번째 INSERT가 0행, 조건부 UPDATE가 `heartbeat_at` 불일치 시 0행
- [x] 측정: (a)·(b) 회차 결과 문서. 집계값마다 원시 파일·구간·표본 수(lessons `:55`) — `loadtest/results/2026-12-01-question-push-rate-retry.md`
- [x] 목표 (2) 판정: (a) `elapsedMs`와 계산값 161.7초를 비교해 적고, (a') 병렬도 1 값과 "사용자가 늘면 병렬도를 올린다"는 조건을 함께 적음. SDK 실행기 상한 리스크를 계산과 함께 적음 — 판정은 **병렬도 4 달성 / 병렬도 2 182.4초 근소 미달 / 병렬도 1 222.4초**(아래 "측정 결과")
- [x] 커밋 2 verifier 지적 문서화: `send.duration`에 버킷·재시도 대기가 들어감(이전 측정과 비교 불가), 인터럽트 처리(첫 대기 → 묶음 failure, 재시도 대기 → 소진), 429·5xx 섞인 회차는 quota로 처리(5xx 토큰도 `reason=quota`, 다음 백오프가 2·4초부터), pause 해제 시 병렬도 N이면 최대 (N−1)×500토큰 순간 초과 — 결정 기록 "트레이드오프", 결과 문서 8절, README 11-4
- [x] 커밋 3 verifier 지적 문서화: 컨테이너 TZ가 다르면 정체 판정이 틀림(진행 기록 시계 `systemDefaultZone`, 운영 TZ 미확인), cron `-`여도 재개 스케줄러 동작, 측정 러너는 스케줄러 밖 스레드라 같은 JVM 재개 스케줄러가 정체 판정(당시 10분, PR 리뷰 뒤 30분) 시 측정 실행을 선점할 수 있음, 재개 스케줄러 `initialDelay` 5분·정체 판정/5분/3회 상수 — 결정 기록 "트레이드오프", README 11-1
- [x] 결정 기록과 색인 한 줄. 이 계약의 상태와 미확인 항목 갱신 — 상태 줄은 PR 뒤 갱신

## 커밋 구성
1. 재시도할 수 있는 결과 구분: `PushStatus`·`PushResult`·`FcmPushSender`·`NotificationService.sendPushOnly` 반환값·`LoadTestPushSender`/Properties + 테스트
2. 토큰 버킷과 배치 재시도: `PushRateLimiter`, 배치 연결, Properties 5개, yaml, 지표 + 테스트
3. 진행 기록: V27, 엔티티·리포지토리·`NotificationBatchRunService`, 배치 선점·커서·종료 처리, 재개 스케줄러 + 단위·통합 테스트
4. 측정과 문서: 스크립트(행 삭제), `.env.example`, README, 결과 문서, 결정 기록, 계약 갱신

## 하지 말 것
- 리스너 경로(`NotificationEventListener`, `NotificationService.send`)에 버킷이나 재시도 넣기
- SDK 실행기(`FirebaseConfig` `setThreadManager`) 변경, 운영 기본 병렬도 변경
- 새 의존성 추가(bucket4j, resilience4j, spring-retry, ShedLock)
- 발송 시각 변경(#242), 키셋·토큰 조회 쿼리·묶음 규칙 변경
- 재시도 소진 토큰을 저장해 다음 실행에서 다시 보내기(아웃박스)
- 회원 success/failure 집계 의미 변경
- 사람 승인 없이 커밋·푸시

## 구현 중 결정 (커밋 4)
- **(b) 재시도 회차는 100만 시드에서, 비율을 낮춰 쟀습니다.** 시드가 100만뿐이고(2026-12-01 사람 결정: `refactor-2`의 100만 스택 넘겨받기), 계약 비율 그대로면 100만에서 너무 길어집니다(계산, 묶음 구성은 청크당 500 + 500 + 약 50토큰으로 추정).
  - 429 0.001: 429가 섞인 묶음 약 838개 × 5초 전역 정지 ≈ 약 70분
  - 5xx 0.01: 5xx가 섞인 묶음 약 2,389개(79.4%)가 작업 스레드에서 1초씩 쉼 → 병렬도 2로 백오프만 약 20분 이상
  - 채택: `unavailable-rate` 0.0001(5xx 묶음 약 103개), `quota-exceeded-rate` 0.00001(429 묶음 약 10.5개), `retry-after-seconds` 5, 병렬도 2. 예상 4~5분. 측정 중 PC 여유 메모리가 약 1.1~2.2GB라 긴 회차를 피했습니다.
  - 그래서 소진 경로(`retry.exhausted` > 0)와 429·5xx가 섞인 결과는 실측하지 못했습니다("남은 리스크" 참고).
- **병렬도 2 0ms를 두 번 쟀습니다.** 첫 회차가 외부 부하 보정 뒤에도 `CONTAMINATION: POSSIBLE`(Chrome)이라 README 10-5대로 같은 조건을 다시 쟀습니다.
- **병렬도 4 0ms를 두 번 쟀습니다.** 1회차는 처음에 계약 밖 참고로 쟀고(병렬도 2가 180초를 조금 넘어 필요한 병렬도를 보려고), 판정 기준을 병렬도 4로 바꾼 사람 결정 뒤 같은 조건으로 2회차를 쟀습니다.
- **측정 스크립트**: `notification_batch_run` 행 삭제는 `working_dir` 확인 뒤, 40번 SQL 앞에서 합니다. 테이블이 없으면(V27 전) 건너뜁니다. Runner 종료 로그가 나와도 배치 completed 로그가 없으면(건너뜀, 인터럽트 `FAILED`) `batch-not-completed`로 실패합니다. 측정 뒤 행을 `-batch-run.txt`에 남기고, 선점 경합 로그 줄 수를 요약에 넣었습니다.

## 측정 결과 (2026-12-01, 가짜 발송기 0ms, 100만 시드, 버킷 8,000/s·램프업 60초)
자세한 값·원시 파일·구간·표본 수는 `loadtest/results/2026-12-01-question-push-rate-retry.md`에 있습니다.

| 회차 | `elapsedMs` | 180,000 대비 |
|---|---|---|
| **(a) 병렬도 4, 1회차** | **170,345** | **안** |
| **(a) 병렬도 4, 2회차** | **172,699** | **안** |
| 병렬도 2, 1회차 (외부 부하 POSSIBLE) | 180,591 | 넘음 |
| 병렬도 2, 2회차 | 182,411 | 넘음 |
| (a') 병렬도 1 | 222,440 (계산 189초보다 33.4초 김) | 넘음 |
| (b) 재시도 병렬도 2 | 252,578. 재시도 토큰 quota 10 / server 100, 소진 0 | 대상 아님 |

- **목표 (2) 판정: 병렬도 4 달성 / 병렬도 2 182.4초 근소 미달 / 병렬도 1 222.4초.** 판정 기준은 병렬도 4입니다(2026-12-01 사람 결정, 4절). 병렬도 2의 2회차 182,411ms = 계산 하한 161.7초 + count 쿼리 등 5.1초 + 버킷 손실 약 15.6초(두 작업이 모두 예약하지 않는 빈 구간, 가설)이고, 병렬도 4에서는 손실이 5.5·7.5초로 줄었습니다.
- 병렬도 1이 계산보다 긴 이유는 `acquire` sleep이 예약 시각보다 늦게 깨는 몫(호출당 약 8.8ms 이상, Windows 타이머 해상도 **가설**)과 청크 넘김(약 9.4초)입니다.
- 운영 기본 병렬도 1은 그대로이고, 사용자가 100만 규모에 가까워지면 4로 올립니다(사람 결정).
- 여섯 회차 모두 진행 기록 `COMPLETED`, `resume_count` 0, 커서 1,002,945, 선점 경합 로그 0줄입니다. 재개 스케줄러는 회차가 첫 실행 시각(기동 약 5분 뒤) 전에 끝나 동작하지 않았습니다(추정).

## 남은 리스크
- **목표 (2) 달성은 병렬도 4·가짜 발송기 0ms 기준이고 여유가 7.3~9.7초입니다**(측정 결과). 실제 FCM 왕복이 있으면 아래 SDK 실행기 상한이 더해지고, 병렬도 4로 올렸을 때 운영 커넥션 풀(최대 5개 사용)의 여유는 미확인입니다.
- **실제 FCM 처리량 미확인**
  - `sendEach`는 메시지마다 SDK 실행기(100 스레드)에서 요청한다고 결정 기록에 적혀 있습니다(`2026-11-30-push-bundle-send.md:45-46`, javap 근거. 이번에 다시 보지 않음).
  - 그렇다면 상한은 100 ÷ 왕복 시간입니다. 왕복이 12.5ms를 넘으면 8,000/s에 못 미치고, 50ms면 약 2,000/s라 100만 토큰에 약 8.9분(램프업 포함 534.4초, 결과 문서 9절)이 걸립니다(계산). 버킷과 상한만으로 180초 안에 들려면 왕복이 약 14.6ms 이하여야 합니다(계산, 결과 문서 9절). 실제 왕복 시간은 미확인입니다.
- **인스턴스가 둘이어도 발송은 하나만 합니다.** 선점은 DB 유니크로 합니다. 다만 30분 판정은 DB 시각이 아니라 앱 `Clock` 기준이라, 두 컨테이너의 시계가 크게 어긋나면 판정이 틀릴 수 있습니다(같은 호스트라 작다고 봄, 미확인). 시계는 `systemDefaultZone`의 `LocalDateTime`이라 두 컨테이너의 JVM 시간대가 다르면 몇 시간 어긋납니다. 운영 시간대는 여전히 미확인입니다(`Dockerfile`에 TZ 설정 없음, 2026-12-01 grep).
- **측정에서 확인하지 못한 것**: 재개 스케줄러의 실제 재개, 재시도 소진 경로, 429·5xx가 섞인 결과, 정지 해제 순간의 속도 초과는 실측하지 않았습니다. 재개 선점 분기와 소진은 단위·통합 테스트가 있고, 429·5xx가 섞인 결과를 다루는 배치 테스트는 이름으로 찾지 못했습니다(`DailyQuestionOpenedNotificationBatchServiceTest` grep 2026-12-01).
- **재개하면 중복이 생길 수 있습니다.** 진행 중이던 청크(최대 병렬도 × 1,000명)는 다시 발송됩니다.
- **선점당한 실행은 발송을 멈추지 않습니다.** 30분 판정으로 다른 인스턴스가 선점하면 이전 실행은 기록만 쓰지 않고 남은 청크를 계속 보내므로, 두 실행이 같은 회원에게 보낼 수 있습니다(PR 리뷰 ④의 상한으로 429 정지가 길어 판정을 넘길 가능성은 줄었지만 없어지지 않음).
- **재개 지연**: 크래시부터 재개까지 최대 약 35분(30분 판정 + 5분 주기)입니다. 판정을 10분에서 30분으로 늘려 약 15분에서 늘었습니다(PR 리뷰 반영).
- **Retry-After가 길게 오면 실행이 오래 멈출 수 있었습니다 → 상한으로 완화(PR 리뷰 ④).** 한 번의 429 정지는 최대 120초(`quota-max-wait-seconds`)입니다. 서버가 더 긴 대기를 요구했는데 120초 뒤 다시 보내면 429가 이어질 수 있고, 그때는 재시도 소진으로 셉니다.
- **오래 걸리는 청크가 판정을 넘길 수 있습니다.** 429 정지는 **묶음** 하나에 최대 4회(재시도 전 3회 + 소진 뒤 1회, 상한 120초면 최대 약 480초)입니다. 한 청크는 보통 묶음 3개(500 + 500 + 약 50토큰)이고, 같은 작업 스레드가 묶음을 차례로 보내므로 앞 묶음이 소진 뒤 건 정지도 다음 묶음의 `acquire`를 막습니다. 그래서 그 청크 자신의 묶음에서 생기는 정지만 최대 3×3 + 2 = 11회, 약 1,320초이고 다른 청크의 정지까지 더해질 수 있습니다(2026-12-01 verifier 지적으로 "청크 하나 최대 약 480초"를 고침). 이 최악 대기(약 22분)는 30분 판정보다 짧지만, 다른 청크의 정지가 더해져 30분 넘게 커서를 못 옮기면 살아 있는 실행을 다른 인스턴스가 가져갈 수 있습니다. 계산상 한 청크는 평균 약 1,050.6토큰(100만 시드 전체 청크 평균 = 1,053,803 ÷ 1,003, 결과 문서 4절. 토큰 있는 회원만 1,000명이면 약 1,167토큰)이고 램프업 시작 속도 133/s에서도 약 8~9초라 여유가 있지만, 실제 FCM 지연에서는 미확인입니다.
- **`FAILED` 재개는 최대 3회입니다.** DB가 오래 내려가 있으면 오늘 남은 회원은 발송되지 않습니다.
- **SDK와 앱의 재시도가 곱해집니다.** SDK가 503을 이미 4회 재시도하므로, `UNAVAILABLE`은 최악의 경우 (1+4) × (1+3) = 20번 요청됩니다(계산).
- **호출 전체 예외의 ErrorCode 매핑은 미확인입니다.** 네트워크 오류 등이 어느 `ErrorCode`로 오는지 실제로 확인하지 못했습니다. 여기서 빠지는 오류는 지금처럼 `FAILED`가 됩니다.

## PR 리뷰 반영 (2026-12-01, CodeRabbit)
2026-12-01 사람 결정으로 후속 커밋 하나에 반영합니다. 상태 줄은 그대로 둡니다.

| 지적 | 분류 | 반영 |
|---|---|---|
| ① 청크 실패·인터럽트 뒤에도 배치 스레드가 새 청크를 계속 제출함 | 타당 | 다음 페이지 조회 전과 세마포어 획득 뒤에 `chunkFailure`·인터럽트 표시를 확인해 제출을 멈춤. 테스트: 병렬도 2(실제 풀·동기 executor)에서 첫 청크 `Error`·인터럽트 → 페이지 조회 횟수 고정, 다음 청크 토큰 조회·발송 `never()`. 기존 인터럽트 테스트(뒤 청크 계속 발송을 기대)는 새 동작으로 기대값을 바꿈 |
| ② 재시도 소진 시 마지막 429를 무시함 | 타당 | 소진 때 마지막 결과가 429면 `pauseFor`만 걺(재발송 없음). 5xx·성공은 걸지 않음 |
| ③ `MessagingErrorCode`가 null인 토큰별 오류를 플랫폼 `ErrorCode`로 보지 않음 | 부분 타당 | 재시도 3종만 `RETRYABLE`로 바꿈. 그 밖의 null 케이스는 상태·오류 코드(null) 모두 그대로 둠. `PushResult.isQuotaExceeded()`는 이미 `RESOURCE_EXHAUSTED`를 429로 봄(코드 확인) |
| ④ Retry-After 상한 없음 | 타당 | `quota-max-wait-seconds`(기본 120초)로 자름. yaml env 줄은 추가하지 않음(측정에서 바꿀 값이 아님) |
| ⑤ README의 `N/R + r/2`가 램프업 안에서 끝나는 경우에 틀림 | 타당 | README 11-4를 두 경우로 나누고 역함수 식을 적음. 결과 문서 2절·결정 기록 "이유"에 같은 한정을 붙임. 이 계약 "계산"의 식은 100만 토큰(램프업 뒤에 끝남)에 대한 것이라 그대로 둠 |
| ⑥ 버킷이 SDK 503 자체 재시도를 세지 않음 | 부분 타당(문서만) | 결정 기록 "그 밖"에 한 줄. SDK 재시도를 끌 수 있는지는 미확인 |
| (후속) 정체 판정 10분이 청크 최악 대기보다 짧음 | 사람 결정(2026-12-01) | `NotificationBatchRunService.STALE_RUNNING_AFTER` 10분 → 30분. 429 정지 상한 120초에서 청크 하나 최악 대기가 묶음 3개 × 재시도 전 3회 + 앞 묶음 소진 뒤 2회 = 11회 ≈ 1,320초(22분)라 10분이면 살아 있는 실행을 선점할 수 있음. 크래시 뒤 재개 최대 지연은 약 15분 → 약 35분. 경계 테스트(정확히 30분이면 진행 중, 1µs 넘으면 선점) |
| ⑦ 정지 해제 순간 속도 초과 | 반영 안 함(이미 문서화) | 결정 기록 "트레이드오프"와 README 11-4에 (N−1)×500토큰 문구가 이미 있음을 확인 |

- 소유권을 잃은 실행(다른 인스턴스가 선점)은 기록만 쓰지 않고 발송은 계속합니다. 이번 반영으로 바뀌지 않았으며 여전히 남은 리스크입니다.

## 참고
- 조사: 2026-12-01 researcher 보고(발송 경로, SDK 재시도 javap, 측정 수치, 선택지)
- 결정 기록: `2026-12-01-question-notification-parallel-chunks.md`(운영 병렬도·재개를 #241로 미룸), `2026-11-30-push-bundle-send.md`, `2026-11-29-daily-question-push-only.md`, `2026-11-05-external-call-outside-transaction.md`, `2026-11-02-archunit-explicit-exceptions.md`(C9)
- 베이스라인 `loadtest/results/2026-11-25-bulk-notification-baseline.md` `:220-256`(FCM 한도, 목표 (2) 계산)
- lessons-log: `:33`, `:34`, `:50`, `:53`, `:55`, `:60`, `:62`
