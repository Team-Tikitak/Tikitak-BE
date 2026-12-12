# 오늘의 질문 도착 알림은 청크 안에서 토큰 500개 이하 묶음마다 한 번 발송하고, 결과 길이가 다르면 토큰을 지우지 않는다

- **날짜**: 2026-11-30
- **관련 이슈**: #239 (상위 #235 ②, Epic #236 ⑤)
- **상태**: 결정됨 (2026-11-30 사람 결정, 계약 승인)
- **계약**: [2026-11-30-push-bundle-send](../contracts/2026-11-30-push-bundle-send.md). 측정 결과: `loadtest/results/2026-11-30-push-bundle-send.md`

## 상황 (Context)
- #238 뒤 오늘의 질문 도착 알림 배치(`DailyQuestionOpenedNotificationBatchService`)는 청크(회원 1,000명) 단위로 대상과 토큰을 읽지만, 발송은 토큰 있는 회원마다 `PushSender.send`를 1회 불렀다. 10만 시드에서 호출 수는 토큰 있는 회원 수인 90,182회다(`loadtest/results/2026-11-29-daily-question-push-only.md` 2절 "토큰 있는 사람").
- FCM `sendEach`(firebase-admin 9.4.3)는 호출 한 번에 메시지 500개까지 받고, 넘으면 `IllegalArgumentException`을 던진다(조사 javap: `"messages list must not contain more than 500 elements"`).
- 결과(`PushResult`)는 인덱스로 토큰과 짝짓는다(`NotificationService.handleResults`). 회원 1명(토큰 1~2개)일 때는 결과 수가 어긋나도 영향이 그 회원 토큰뿐이었지만, 묶음 발송이면 한 번에 최대 500개 토큰의 짝이 어긋날 수 있다. #238까지 `handleResults`는 결과 길이를 검증하지 않았다([2026-11-24-push-sender-loadtest-selection](2026-11-24-push-sender-loadtest-selection.md) "남은 리스크").

## 검토한 선택지 (Options considered)

| 주제 | 채택 | 기각한 안과 이유 |
|---|---|---|
| 묶음 단위 | 청크 안에서 회원 순서대로 토큰을 모아 500개 이하 묶음. 한 회원의 토큰은 한 묶음에만 넣고, 다음 회원을 넣으면 500을 넘을 때 그 전까지를 보낸다 | 한 회원의 토큰을 여러 묶음에 나누는 안: 묶음이 실패하면 그 묶음의 회원을 failure로 세는데(`notification.batch.sends`는 회원 단위), 한 회원이 두 묶음에 걸치면 그 회원을 어느 묶음 결과로 셀지 정해야 한다. 회원 한 명의 토큰이 500개를 넘는 경우는 비현실적이라 따로 처리하지 않는다(2026-11-30 사람 결정) |
| 묶음 범위(청크 안 / 전역) | 청크(회원 1,000명) 안에서만 묶는다. 청크가 끝나면 남은 토큰을 500개 미만이어도 보낸다 | 청크를 넘어 전역으로 묶는 안: 10만 기준 호출이 약 211회(조사 추정)로 더 줄지만, 청크 사이에 토큰을 버퍼링해야 해서 청크 루프 구조와 #241(재개·진행 기록) 설계가 복잡해진다. 2026-11-30 사람이 청크 안 묶음을 선택했다(2026-12-01 critic 반영으로 기각 이유 추가) |
| 결과 길이 검증 | 결과 수와 토큰 수가 다르면 그 호출의 토큰을 하나도 지우지 않고 error 로그 1건, 예외는 던지지 않음 | 예외를 던지는 안: `FcmPushSender`는 `FirebaseMessagingException`을 전부 FAILED로 바꿔 돌려준다(`FcmPushSender.java:52-55`). 길이가 다른 결과도 "무엇이 실패했는지 알 수 없는 발송"이라 같은 결과(삭제 없음, 예외 없음)로 맞췄다 |
| `notification.batch.sends` 단위 | 지금처럼 회원 단위. 발송 호출 수는 새 카운터 `notification.batch.push.calls{type}` | `sends`를 호출(묶음) 단위로 바꾸는 안: 기존 메트릭 의미 변경이라 계약 "하지 말 것"에 있다. 이전 결과 문서·대시보드가 회원 단위로 읽는다 |
| FCM 호출 방식 | `sendEach` 그대로 | `sendEachForMulticast` 전환: 안에서 `sendEach`를 부르므로 동작이 같다(조사 javap) |
| 리스너 경로(개인 알림 5종) | 발송 단위를 바꾸지 않는다. 공유하는 `handleResults` 길이 가드만 적용된다 | 리스너도 묶는 안: 이번 범위는 대량 배치다. 계약에서 사람이 추천안(바꾸지 않음)을 기본값으로 수락했고, 따로 적은 기각 이유는 없다(계약 "기본값으로 정한 것", "하지 말 것") |
| 가짜 발송기의 500개 초과 처리 | 실제 SDK처럼 쉬기 전에 `IllegalArgumentException`. ArchUnit C9에 `LoadTestPushSender#send` 하나만 명시 예외로 등록 | `BusinessException`: HTTP 오류용 예외를 측정 코드에 쓰게 된다. 검사 제거: 실제 FCM과 동작이 달라져 묶음이 500을 넘는 버그를 측정에서 못 잡는다(계약 "구현 중 결정") |

## 결정 (Decision)
- `PushSender.MAX_TOKENS_PER_SEND = 500`. `send`의 `tokens`는 1~500개이고 넘으면 IAE다. 나누는 것은 호출부 책임이다. `FcmPushSender`는 SDK가 이미 IAE를 던지므로 바꾸지 않는다.
- `NotificationService.sendPushOnly(List<PushTarget>, payload)`: 회원 id·토큰 id·FCM 토큰을 담은 `PushTarget` 목록을 받아 `send`를 1회 부른다. `handleResults(List<PushTarget>, List<PushResult>)`가 길이 가드를 한다. 리스너 경로 `send`는 `DeviceTokenTarget`을 `PushTarget`으로 바꿔 같은 `handleResults`를 쓴다.
- 배치는 묶음마다 `sendPushOnly`를 1회 부르고 `notification.batch.push.calls`를 1 올린다(예외가 나도 센다). 묶음이 성공하면 그 묶음 회원 수만큼 success, 예외가 나면 그 묶음 회원 전부 failure로 세고 다음 묶음으로 간다. 토큰 없는 회원은 발송 없이 success다.
- `LoadTestPushSender`의 지연은 `send` 호출(발송) 1회당 1번이다(코드는 그대로, 문서만 "회원 한 명"에서 "발송 1회"로 고침). 500개를 넘으면 쉬기 전에 IAE를 던진다.
- ArchUnit C9(`ConventionArchTest`)에 메서드 예외 상수 `C9_RAW_EXCEPTION_EXCEPTIONS`를 만들고 `LoadTestPushSender#send` 하나만 이유와 함께 등록했다. 새 예외라 PR 리뷰 대상이다([2026-11-02-archunit-explicit-exceptions](2026-11-02-archunit-explicit-exceptions.md)).

## 이유 (Rationale)
- **호출 수.** 10만 시드에서 호출 수가 90,182회(#238 코드, 토큰 있는 회원 수)에서 301회로 줄었다(측정 `notification_batch_push_calls_total` 301, 시드 토큰 분포로 계산한 값과 같음). 실제 FCM 왕복 시간은 미확인이지만, 왕복 시간이 호출 수에 비례해 쌓이는 구조에서 벗어난다.
  - `push.calls` 값은 청크 크기와 회원별 토큰 분포에 따라 달라진다. 이번 실측 301(10만)·31(1만)은 청크 1,000명과 이번 시드 기준이다.
- **측정.** 자세한 수치와 출처는 결과 문서에 있다. 모두 1회 측정이고 외부 부하 판정은 POSSIBLE(보정하면 기준 아래)이다.
  - 지연 0ms에서는 발송 몫이 원래 작아서 전체 시간 차이가 편차 범위다(10만 8.257 → 7.599초. #238 코드 1만 두 회차끼리도 0.871초 차이). 발송 구간만 보면 10만 1.496 → 0.248초로 줄었다.
  - 지연 50ms(가정값)에서는 호출 수 차이가 그대로 전체 시간 차이가 된다. 1만 실측 556.9 → 3.7초(151.0배), 10만은 #239 22.5초, #238 코드는 약 75~93분으로 추정(실측 안 함).
  - 50ms 결과는 가짜 발송기가 토큰 수에 비례하는 지연을 흉내 내지 않아 묶음 효과를 크게 보여 줄 수 있다.
- **길이 가드.** 묶음 발송에서는 짝이 어긋났을 때 엉뚱한 토큰을 지우는 범위가 최대 500개로 커진다. 지우지 않는 쪽이 안전하다. 이때 남은 무효 토큰은 다음 발송에서 다시 결과를 받아 판정된다(`handleResults`는 매 호출의 결과로만 지운다).

## 트레이드오프 / 남은 리스크
- 길이가 같고 순서만 어긋나면 감지하지 못한다. 실제 SDK는 `ApiFutures.allAsList`로 입력 순서를 지킨다([2026-11-24-push-sender-interface](2026-11-24-push-sender-interface.md) javap).
- 묶음 하나가 예외로 끝나면 최대 수백 명이 함께 failure로 세진다. 재시도는 #241에서 다룬다.
- 실제 FCM에서 `sendEach` 500건의 벽시계 시간은 **미확인**이다. (#252 갱신: 로컬 PC에서 dry run으로 잰 값은 실제 토큰 동시 1 기준 353~552ms, 중앙값 약 375ms다(같은 토큰 반복). 로컬 PC 실측(#252, dry run)은 [loadtest/results/2026-12-09-fcm-dryrun-throughput.md](../../loadtest/results/2026-12-09-fcm-dryrun-throughput.md). dev 서버에서 잰 값은 중앙값 458.5ms(420~592ms, [loadtest/results/2026-12-12-fcm-dryrun-throughput-dev.md](../../loadtest/results/2026-12-12-fcm-dryrun-throughput-dev.md)))
  - `FirebaseConfig`가 SDK 기본 실행기를 쓰는 것은 확인했다(2026-12-01). `buildOptions`가 `setThreadManager`를 부르지 않고(코드), firebase-admin 9.4.3 `FirebaseOptions` 생성자는 빌더의 값이 null이면 `FirebaseThreadManagers.DEFAULT_THREAD_MANAGER`를 넣는다(javap). 기본 실행기는 `ThreadPoolExecutor(100, 100, 60초)`다(`FirebaseThreadManagers$DefaultThreadManager` javap).
  - `sendEach`가 메시지마다 이 실행기로 요청을 보낸다는 것은 조사 단계 javap 기준이고 이번에 다시 보지 않았다. (#252에서 javap로 다시 확인, 2026-12-09: `sendEachOpAsync`가 메시지마다 `callAsync` → `FirebaseApp.submit` → 기본 실행기에 작업을 넘기고, 작업마다 `FirebaseMessagingClient.send(message, dryRun)`을 동기로 부른다)
- 회원당 토큰 수 상한은 코드에 없다(`MemberDeviceTokenRepository`, `DeviceTokenService` grep). 토큰이 500개를 넘는 회원이 생기면 그 회원만 담긴 묶음이 IAE를 받고 그 회원 1명이 failure로 세진다.
- 무효 토큰 삭제는 묶음마다 한 트랜잭션에서 id 최대 500개를 지운다. `deleteAllById`(id마다 SELECT+DELETE)는 바꾸지 않았다.
