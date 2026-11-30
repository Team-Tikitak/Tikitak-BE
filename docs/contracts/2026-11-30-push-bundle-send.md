# 작업 계약: 질문 도착 알림 500개 묶음 발송과 결과 길이 가드

- **관련 이슈**: #239 (상위 #235 ②, Epic #236 ⑤)
- **브랜치**: `Refactor/#239-push-multicast-batch` (origin/develop 5520778 기준. Orca 브랜치에서 이름 변경 완료)
- **상태**: 완료 (2026-12-01, PR #244)

## 목표
오늘의 질문 도착 알림 배치가 회원마다 `PushSender.send`를 1회씩 부르던 구조를, 청크 안에서 토큰 최대 500개 묶음마다 1회 부르도록 바꿉니다. 10만 기준 호출 수가 약 9만 회에서 약 300회로 줄어듭니다(조사 추정). 묶음 발송에서 결과와 토큰의 짝이 어긋나 엉뚱한 토큰을 지우지 않도록 `handleResults`에 길이 가드를 넣습니다. 가짜 발송기 지연의 의미를 "발송 1회"로 문서에 맞추고, 1만·10만을 측정해 기록합니다.

## 결정 사항 (2026-11-30 사람 선택)
- **묶음 단위**: 청크(회원 1,000명) 안에서 회원 순서대로 토큰을 모아 500개 이하 묶음을 만듭니다. 한 회원의 토큰은 한 묶음에만 넣습니다. 다음 회원을 넣으면 500을 넘으면 그 전까지를 보냅니다. 회원 한 명의 토큰이 500개를 넘는 경우는 비현실적이라 따로 처리하지 않습니다(2026-11-30 사람 결정). 회원당 토큰 수 상한은 코드에 없으므로(`MemberDeviceTokenRepository`, `DeviceTokenService` grep 결과 상한 없음), 그런 회원이 생기면 그 회원만 담긴 501개 이상 묶음이 `send`에서 IAE를 받고 그 회원 1명이 failure로 세집니다(아래 동작 변경 표의 RuntimeException 행).
- **길이 가드**: 결과 수와 토큰 수가 다르면 그 호출의 토큰을 하나도 지우지 않습니다. error 로그 1건만 남기고 결과는 처리하지 않습니다. 예외는 던지지 않으므로 배치는 그 묶음 회원을 success로 셉니다(2026-12-01 critic 반영으로 "모든 토큰을 발송 실패로 봅니다" 표현을 실제 동작에 맞게 고침). `FcmPushSender`가 `FirebaseMessagingException`을 전부 FAILED로 바꾸는 처리(`FcmPushSender.java:52-55`)와 결과가 같습니다.
- **`notification.batch.sends` 단위**: 지금처럼 회원 단위로 둡니다. 발송 호출 수는 새 카운터 `notification.batch.push.calls{type}`로 셉니다.
- **측정 지연**: 0ms(#238과 같은 조건)와 지연 50ms를 잽니다. 50ms는 FCM 왕복 시간을 실측한 값이 아니라 가정입니다.
- **기본값으로 정한 것** (2026-11-30 사람이 추천안 수락):
  - 리스너 5곳(`NotificationEventListener`)은 바꾸지 않습니다. 단, 공유하는 `handleResults` 길이 가드는 리스너 경로에도 적용됩니다.
  - FCM 호출은 `sendEach`를 그대로 씁니다. `sendEachForMulticast`도 안에서 `sendEach`를 부르므로 동작이 같습니다(조사 javap).
  - 토큰 삭제 쿼리(`deleteAllById`, id마다 SELECT+DELETE)는 바꾸지 않습니다.
  - 가짜 발송기도 500개를 넘는 입력이면 `IllegalArgumentException`을 던집니다. firebase-admin 9.4.3의 `sendEach`가 같은 경우 IAE를 던지므로 이와 맞춥니다(조사 javap: `"messages list must not contain more than 500 elements"`).

## 설계 (오케스트레이터 제안, 승인 대상)
1. **`PushSender`**: 상수 `MAX_TOKENS_PER_SEND = 500`을 추가합니다. javadoc에 "`tokens`는 1~500개, 넘으면 IAE"를 적습니다. `FcmPushSender`는 SDK가 이미 IAE를 던지므로 코드를 바꾸지 않습니다.
2. **`LoadTestPushSender`**: 500개를 넘으면 지연 전에 IAE를 던집니다. 지연은 지금처럼 `send` 호출 1회당 1번입니다. 코드는 바뀌지 않고 javadoc만 "발송 1회"로 고칩니다.
3. **`NotificationService`**:
   - 회원 id를 담은 발송 대상 record `PushTarget(memberId, deviceTokenId, fcmToken)`를 `NotificationService` 안에 둡니다.
   - `sendPushOnly(memberId, deviceTokens, payload)`를 `sendPushOnly(List<PushTarget> targets, payload)`로 바꿉니다. main 호출부는 배치 하나뿐입니다(`DailyQuestionOpenedNotificationBatchService.java:133`). `NOT_SUPPORTED`, 발송 불가 시 warn, 빈 목록이면 return은 그대로 둡니다. 목록이 500개를 넘는 것은 호출부 책임이고 그대로 `PushSender`에 넘깁니다.
   - `handleResults(List<PushTarget>, List<PushResult>)`로 바꿉니다. `send`(리스너 경로)는 `DeviceTokenTarget`을 `PushTarget`으로 바꿔 넘깁니다. FAILED warn 로그의 memberId는 토큰마다 `PushTarget.memberId`를 씁니다.
   - 길이 가드: `results.size() != targets.size()`이면 error 로그(토큰 수, 결과 수, 회원 수)를 남기고 삭제 없이 return합니다.
4. **배치**:
   - 청크의 회원을 순서대로 돌며 위 규칙으로 묶음을 만들고, 묶음마다 `sendPushOnly`를 1회 부릅니다.
   - 묶음이 성공하면 그 묶음의 회원 수만큼 success로 셉니다. 예외가 나면 그 묶음의 회원 전부를 failure로 세고, error 로그(회원 수, 첫·마지막 회원 id)를 남긴 뒤 다음 묶음으로 갑니다.
   - 토큰이 없는 회원은 지금처럼 발송 없이 success로 셉니다.
   - 묶음마다 `notification.batch.push.calls`를 1 올립니다(예외가 나도 셉니다).
   - 그 밖의 메트릭 이름·의미, 청크 조회, 토큰 조회 실패 처리는 바꾸지 않습니다.

## 의도된 동작 변경
| 경우 | 경로 | 이전 | 이후 |
|---|---|---|---|
| 정상 발송 | 배치 | 토큰 있는 회원마다 `send` 1회, 무효 토큰 삭제 트랜잭션도 회원마다 | 묶음(≤500 토큰)마다 `send` 1회, 삭제 트랜잭션도 묶음마다 1회(id 최대 500개) |
| `send`가 RuntimeException(500 초과 IAE 포함) | 배치 | 그 회원 1명 failure, 다음 회원 진행(`BatchService.java:137-141`) | 그 묶음의 회원 전부 failure, 다음 묶음 진행 |
| 무효 토큰 삭제 중 DB 오류 | 배치 | 그 회원 1명 failure(푸시는 이미 발송) | 그 묶음 회원 전부 failure(푸시는 이미 발송) |
| `FirebaseMessagingException` | 배치·리스너 | 전부 FAILED, 토큰마다 warn, 삭제 없음, 회원 success | 같음 |
| 결과가 토큰보다 짧음 | 배치·리스너 | 앞쪽만 짝지어 처리(INVALID면 삭제), 나머지는 로그 없이 무시, 배치는 success | error 로그 1건, 삭제 없음, 배치는 success, 리스너는 예외 없음 |
| 결과가 토큰보다 김 | 배치 | `IndexOutOfBoundsException`, 삭제 없음, 그 회원 failure | error 로그 1건, 삭제 없음, 묶음 회원 success |
| 결과가 토큰보다 김 | 리스너 | IOOBE가 리스너 catch까지 가서 error 로그(`NotificationEventListener` catch) | `handleResults`의 error 로그 1건, 예외 없음 |
| 길이는 같은데 순서가 어긋남 | 배치·리스너 | 감지 못 함 | 감지 못 함(남은 리스크) |
| 메트릭 | 배치 | `sends` 회원 단위 | `sends` 회원 단위(같음) + `push.calls` 새로 추가 |

근거: 이전 열은 2026-11-30 researcher 보고의 실패 경로 표(코드 인용)와 위 파일:라인. 트랜잭션 경계는 바꾸지 않습니다. `NOT_SUPPORTED` 구간에서 발송하고, 삭제만 `NotificationPersistService.deleteDeviceTokens`(`@Transactional`)의 새 트랜잭션에서 하는 구조는 같고, 한 번에 지우는 id 수만 늘어납니다.

## 범위: 건드려도 되는 파일
- `src/main/java/kusitms/spin/tikitak/service/notification/push/PushSender.java`, `LoadTestPushSender.java`
- `src/main/java/kusitms/spin/tikitak/service/notification/NotificationService.java`, `DailyQuestionOpenedNotificationBatchService.java`
- `src/main/java/kusitms/spin/tikitak/global/config/LoadTestProperties.java` (javadoc만)
- 테스트: `NotificationServiceTest`, `DailyQuestionOpenedNotificationBatchServiceTest`, `LoadTestPushSenderTest` (필요하면 `NotificationEventListenerTest`)
- `src/test/java/kusitms/spin/tikitak/architecture/ConventionArchTest.java`: C9에 메서드 예외 상수를 만들고 `LoadTestPushSender#send` 하나만 이유와 함께 등록 (2026-11-30 구현 중 추가, 아래 "구현 중 결정")
- 측정·문서: `loadtest/scripts/run-batch-measure.sh`(:21 문구, 요약에 `push.calls` 추가), `loadtest/.env.example`(:87 문구), `loadtest/README.md`(지연 의미 문구, 11-4에 `push.calls`), 새 결과 `loadtest/results/2026-11-30-push-bundle-send.md` + `raw/`, 새 결정 기록 `docs/decisions/2026-11-30-push-bundle-send.md` + `docs/decisions/README.md` 색인 한 줄, 기존 결정 기록 `2026-11-24-push-sender-loadtest-selection.md`(:28, :57, :59에 "#239에서 바뀜" 표시), 이 계약

## 완료 조건
- [ ] `./gradlew test` 통과, `./gradlew spotlessCheck` 통과
- [ ] 묶음 테스트(배치): (a) 토큰 합이 500을 넘으면 회원을 쪼개지 않고 두 묶음으로 나눔 (b) 합이 정확히 500이면 한 묶음 (c) 토큰 없는 회원은 발송 없이 success (d) 한 묶음 예외 시 그 묶음 회원 수만큼 failure, 다음 묶음은 발송 (e) `push.calls`가 묶음 수와 같음. 각 테스트는 `sendPushOnly`에 넘긴 목록 전체를 기대 목록과 `eq`로 비교한다(lessons-log 2026-11-19 조건 객체 항목).
- [ ] 길이 가드 테스트(`NotificationServiceTest`): 결과가 짧을 때와 길 때 모두 INVALID_TOKEN 결과가 있어도 `deleteDeviceTokens`가 `never()`, 예외 없음. 길이가 같을 때는 INVALID_TOKEN 토큰만 삭제(회귀).
- [ ] 리스너 경로(`send`) 기존 테스트가 그대로 통과하거나, 시그니처 변경에 따른 수정만 있음.
- [ ] `LoadTestPushSenderTest`: 501개 입력이면 IAE이고 지연(sleep)이 일어나지 않음, 500개는 정상.
- [ ] "회원 한 명" 지연 표현 grep: `LoadTestPushSender.java`, `LoadTestProperties.java`, `run-batch-measure.sh`, `.env.example`, `README.md`에서 "회원 한 명/1명" 지연 문구 0건(결정 기록·이전 결과 문서의 과거 서술은 "#239에서 바뀜" 표시만).
- [ ] 측정: 같은 10만 시드에서 #239 코드 0ms 1만·10만, 50ms 1만·10만, 비교용 #238 코드(5520778) 50ms 1만을 잽니다. 결과 문서에 집계값마다 원시 파일·구간·표본 수를 적습니다. #238 코드 50ms 10만은 약 75분(90,182회 × 50ms)으로 추정해 실측하지 않고 "추정"으로 표시합니다.
- [ ] `push.calls` 실측값이 계산(10만 약 301회, 조사 추정)과 맞는지 결과 문서에서 대조

## 커밋 구성
1. 코드와 테스트: `PushSender` 상수·javadoc, `LoadTestPushSender` IAE, `NotificationService` `PushTarget`·묶음 `sendPushOnly`·길이 가드, 배치 묶음·`push.calls`
2. 측정과 문서: 지연 의미 문구, 스크립트 요약, 측정 결과, 결정 기록, 계약 갱신

## 측정 환경 (2026-11-30 확인)
- `tikitak-loadtest-push` 컨테이너 4개가 떠 있고, compose `working_dir`는 `refactor-100-1/loadtest`(#238 폴더)입니다(`docker inspect` 라벨).
- 이 폴더에는 `loadtest/.env`가 없습니다. #238 때와 같이 `refactor-100-1`에서 `down`(볼륨 유지) → `.env` 복사 → 여기서 `up` 합니다. 앱 포트는 그 `.env`의 9182/9183입니다.
- `measure-lock.sh`(스크립트가 자동으로 씀)와 외부 부하 샘플러를 씁니다. 1만으로 줄일 때는 README 11-2대로 `pgdata`만 지웁니다.
- #238 코드 비교 회차는 별도 worktree(5520778, detached)에서 빌드해 같은 DB로 잽니다.

## 하지 말 것
- 리스너 경로의 발송 단위 변경, `NotificationEventListener` 수정
- `FcmPushSender` 호출 방식 변경(`sendEachForMulticast` 전환, 내부 분할)
- 병렬 처리·속도 조절·재시도·재개(#240, #241), 발송 시각 변경(#242)
- 토큰 삭제 쿼리 변경, 무효 토큰 판정 조건(UNREGISTERED만) 변경
- 기존 메트릭 이름·의미 변경, 마이그레이션 추가
- 사람 승인 없이 커밋·푸시

## 구현 중 결정 (2026-11-30, 커밋 1)
- **ArchUnit C9 명시 예외**: 가짜 발송기의 500개 초과 `IllegalArgumentException`이 C9(service·controller의 raw 예외 생성 금지, 예외 목록 없음, `ConventionArchTest.java:170-177`)에 걸렸습니다. 계약 단계에서 이 규칙을 확인하지 않았습니다. 사람이 "C9에 명시 예외 추가"를 골랐습니다(기각: `BusinessException`은 HTTP 오류용 예외를 측정 코드에 쓰는 것이라서, 검사 제거는 실제 FCM과 동작이 달라져서). 다른 규칙의 예외 상수와 같은 방식으로 `LoadTestPushSender#send` 하나만, "실제 SDK `sendEach`의 IAE를 흉내 내는 측정용 발송기의 전제조건 위반이며 비즈니스 규칙 실패가 아님"이라는 이유와 함께 등록합니다. 새 예외라 PR 리뷰 대상입니다(결정 기록 `2026-11-02-archunit-explicit-exceptions.md`).
- **기존 `LoadTestPushSenderTest` 입력 축소**: 새 500개 상한 때문에 1,000·10,000개 입력 테스트를 500개(또는 500개씩 나눠 보내기)로 바꿨습니다.
- **`sendPushOnly` 발송 불가 warn 로그**: 회원이 여럿이라 `memberId=` 대신 `targetCount=`를 남깁니다.
- **critic 반영 (2026-12-01, 후속 커밋)**: 길이 가드 error 로그·javadoc·이 계약 "길이 가드"의 "모두 발송 실패로 봄" 표현을 실제 동작(결과 미처리, 토큰 삭제 건너뜀, 예외 없음, 배치는 success)에 맞게 고쳤고(동작·로그 인자는 그대로), 결정 기록에 "청크를 넘어 전역으로 묶는 안"의 기각 이유와 `push.calls`가 청크 크기·토큰 분포에 따라 달라진다는 설명을 추가했습니다.

## 측정 결과 (2026-12-01, 커밋 2)
결과 문서 `loadtest/results/2026-11-30-push-bundle-send.md`. 모두 1회 측정, 외부 부하 판정 POSSIBLE(측정 앱을 근사로 빼면 다섯 회차 모두 기준 아래).
- 같은 시드(40번 SQL 기본값, 가짜 발송기 seed 0·실패율 0)로 #239 코드 0ms 1만·10만, 50ms 1만·10만, #238 코드(`5520778`, 별도 worktree 빌드) 50ms 1만을 쟀습니다. 10만 회차를 먼저 하고 `pgdata`만 지워 1만으로 재시드했습니다. 측정 뒤 DB는 1만 시드 상태입니다.
- `push.calls` 실측: 10만 301, 1만 31(0ms·50ms 모두). 측정 DB에서 같은 묶음 규칙으로 계산한 값(301, 31)과 조사 추정(약 301)과 같습니다(결과 문서 6절).
- 0ms: `elapsedMs` 10만 8,257 → 7,599ms, 1만 2,298~3,169 → 2,132ms. #238 코드 1만 두 회차끼리도 871ms 차이라 전체 시간 차이는 편차 범위로 봅니다. 발송 구간은 10만 1.496 → 0.248초, 1만 0.409~0.484 → 0.051초로 줄었습니다.
- 50ms: 1만 #238 코드 556,913ms → #239 코드 3,687ms(151.0배). 10만 #239 코드 22,456ms. #238 코드 10만은 실측하지 않고 약 4,517초(계약식 90,182회 × 50ms + 0ms 회차) ~ 약 5,562초(1만 실측 호출당 61.58ms 적용)로 추정했습니다.
- 50ms는 가정값이고 가짜 발송기가 토큰 수 비례 지연을 흉내 내지 않아, 50ms 배수는 묶음 효과를 크게 보여 줄 수 있습니다(결과 문서에 명시).

## 남은 리스크
- 길이가 같고 순서만 어긋나면 감지하지 못합니다. 실제 SDK는 `ApiFutures.allAsList`로 입력 순서를 지킵니다(결정 기록 `2026-11-24-push-sender-interface.md:71`, javap).
- 묶음 하나가 실패하면 최대 수백 명이 함께 failure로 세집니다. 재시도는 #241에서 다룹니다.
- 실제 FCM에서 `sendEach` 500건의 벽시계 시간은 미확인입니다. SDK 기본 실행기가 100 스레드라는 것은 javap로 봤습니다.
  - (2026-12-01 확인) `FirebaseConfig`는 그 기본값을 씁니다. `buildOptions`가 `setThreadManager`를 부르지 않고(`FirebaseConfig.java`), firebase-admin 9.4.3 `FirebaseOptions` 생성자는 빌더 값이 null이면 `FirebaseThreadManagers.DEFAULT_THREAD_MANAGER`를 넣습니다(javap). 기본 실행기는 `ThreadPoolExecutor(100, 100, 60초)`입니다(`FirebaseThreadManagers$DefaultThreadManager` javap).
- 50ms 지연은 가정이고, 가짜 발송기는 토큰 수에 비례하는 지연을 흉내 내지 않습니다. 실제 500건 호출은 1건 호출보다 오래 걸릴 것이므로(벽시계 시간 미확인), 50ms 결과는 묶음 효과를 크게 보여 줄 수 있습니다(결과 문서에 명시).
- (2026-12-01 측정) 지연 50ms가 실제로는 호출당 약 60ms였습니다(세 50ms 회차 모두 발송 sum ÷ 호출 수 60.7~61.7ms). 원인은 미확인(가설: Windows 타이머 해상도)이고, 두 코드에 똑같이 적용되어 비교에는 영향이 없습니다(결과 문서 5절).

## 참고
- 조사: 2026-11-30 researcher 보고(발송 경로, 실패 경로 표, firebase-admin 9.4.3 javap)
- 결정 기록: `2026-11-24-push-sender-interface.md`, `2026-11-24-push-sender-loadtest-selection.md`, `2026-11-29-daily-question-push-only.md`, `2026-11-05-external-call-outside-transaction.md`
- 이전 계약·결과: `docs/contracts/2026-11-29-daily-question-push-only.md`, `loadtest/results/2026-11-29-daily-question-push-only.md`, 베이스라인 `loadtest/results/2026-11-25-bulk-notification-baseline.md` 8절 후보 5·9
- lessons-log: :33(`never()`로 분기 고정), :55(측정 집계값 출처), 2026-11-19 조건 객체 `eq` 비교, :60(계약 변경 시 기존 문서 grep)
