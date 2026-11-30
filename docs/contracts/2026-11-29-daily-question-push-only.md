# 작업 계약: 오늘의 질문 도착 알림을 푸시 전용으로 바꾸고 대상 토큰을 청크로 조회

- **관련 이슈**: #238 (상위 #235 ①, Epic #236 ⑤)
- **브랜치**: `Refactor/#238-daily-question-push-only` (origin/develop d82b2f1 기준. Orca 브랜치에서 이름 변경 완료)
- **상태**: 승인됨 (2026-11-29. 측정 환경 이전 제안 포함)

## 목표
오늘의 질문 도착 알림 배치가 알림을 저장하지 않고 푸시만 보내게 바꿉니다. 지금은 회원마다 트랜잭션 1개(회원 재조회, 알림 INSERT, 토큰 조회)를 엽니다. 이를 회원 청크 단위로 바꿉니다(회원 id 키셋 페이지 1회 + 토큰 IN 조회 1회). 발송은 이번에도 **회원 1명당 `PushSender.send` 1회**로 둡니다. 묶음 발송은 #239에서 합니다. 같은 조건(가짜 발송기 0ms)으로 1만·10만을 측정해 베이스라인(초당 77.9명)과 비교하고, 이 단계의 기여도를 남깁니다.

## 결정 사항 (2026-11-28~29 사람 선택)
- **저장 안 함**: 매일 같은 문구이고 홈에서도 보이는 알림이라 알림함 저장이 가치를 주지 않습니다. 알림함에 남기는 방식(on write, on read)은 기각했고, 비교는 결정 기록에 남깁니다.
- **기존 행 정리 없음**: `DAILY_QUESTION_OPENED`는 `origin/main`에 없습니다(2026-11-29 `git cat-file -e origin/main:<배치 서비스>` 실패, `NotificationType` grep 0건). 운영 DB에 행이 없으므로 마이그레이션을 쓰지 않습니다. dev DB에 남은 행은 그대로 둡니다.
- **push data는 `type`만**: `notificationId`를 넣지 않습니다. 이동 화면(작성 페이지, 안 되면 홈)은 FE가 정하고, PR 본문에 FE 확인 사항으로 적습니다.
- **목표 (1)의 정의**: "100만 명의 토큰을 1분 안에 발송기로 넘김". 판정은 #240에서 합니다.

## 설계 (오케스트레이터 제안, 승인 대상)
1. **청크 읽기**: `TeamMemberRepository.findDistinctMemberIdsWithActiveMembership`를 키셋 버전으로 바꿉니다. 조건에 `m.id > :afterMemberId`를 더하고 `order by m.id`, `limit :size`로 읽습니다. 지금 이 메서드의 main 사용처는 배치 하나뿐입니다(`DailyQuestionOpenedNotificationBatchService.java:57`).
2. **토큰 조회**: 청크의 회원 id로 `member_device_token`을 IN 조회합니다(`id`, `member_id`, `fcm_token` projection, `repository/notification/projection`). 결과는 `groupingBy(memberId)`로 묶습니다(결정 기록 2026-09-19 groupingby 패턴).
3. **발송 메서드**: `NotificationService`에 저장 없는 발송 메서드를 새로 만듭니다(예: `sendPushOnly(memberId, deviceTokens, payload)`, NOT_SUPPORTED). 이 메서드는 지금의 `toPushMessage`(notificationId가 null이면 넣지 않음, `NotificationService.java:88-95`)와 `handleResults`를 그대로 씁니다. 기존 `send`는 리스너 5곳이 쓰므로 바꾸지 않습니다.
4. **청크 크기**: `DailyQuestionOpenedNotificationProperties`에 `chunkSize`를 추가합니다. 기본값은 1000이고, 1 미만이면 기본값으로 바꿉니다(cron과 같은 방식).
5. **받는 사람 정의는 그대로**: 활성 팀에 활성 멤버십이 있는 활성 회원 전원입니다. 토큰 0개인 회원도 포함합니다. 그래서 `recipientCount`가 베이스라인과 같은 정의(10만 시드 기준 100,243)로 남습니다. 토큰 0개인 회원은 발송기를 부르지 않고 success로 셉니다(지금과 같음).
6. **로그와 지표 이름은 그대로**: `batch started. recipientCount=`, `completed. ... elapsedMs=`, `notification.batch.*`를 유지합니다. `run-batch-measure.sh:377-443`가 이 이름에 의존합니다.
   - started 로그는 전체 대상 수를 미리 알 수 없게 되므로, 시작 시점에 `count` 쿼리 1회로 구합니다.
   - `recipient.query.duration`은 청크 조회(회원 페이지와 토큰 조회)를 청크마다 기록합니다. `_sum`은 조회 시간의 합계가 됩니다.

## 의도된 동작 변경

| 경우 | 이전 | 이후 |
|---|---|---|
| 정상 발송 | 회원마다 `notification` 행 INSERT 후 푸시. data에 `type`·`notificationId` | 행을 만들지 않음. data는 `type`만 |
| 알림 목록·안 읽은 수 API | 질문 도착 알림이 매일 1건씩 늘어남 | 늘지 않음(이 타입의 새 행이 없음) |
| 조회와 발송 사이 탈퇴 | 발송할 때 회원을 다시 조회해 건너뜀(warn, success로 셈) | 다시 조회하지 않음. 남는 틈은 청크 하나를 처리하는 시간. 탈퇴하면 토큰도 지워지므로(`MeService.java:199-201`) 토큰 조회가 탈퇴 뒤라면 발송하지 않음. 틈 안의 경쟁은 남은 리스크 |
| FCM 미설정(`isAvailable=false`) | 회원마다 알림만 저장, 발송 없음 | 대상 조회 없이 warn 로그 1줄을 남기고 끝냄 |
| 대상 수 count 쿼리 실패 | (해당 없음) | 예외 전파, 발송 0건(지금의 대상 조회 실패와 같은 결과) |
| 회원 페이지 조회 실패(청크 k번째) | 조회는 처음 1회뿐이라 발송 0건, 예외 전파 | 앞 청크는 이미 발송됨. 예외 전파로 배치 중단, completed 로그 없음. 재개는 #241 |
| 토큰 IN 조회 실패 | 회원 단위 send 안에서 실패, 그 회원만 failure | 그 청크의 회원 전원을 failure로 세고 error 로그를 남긴 뒤 다음 청크로 진행 |
| 발송기 예외, 무효 토큰 삭제 실패 | 그 회원만 failure, 계속 진행 | 같음 |
| UNREGISTERED 토큰 | 그 토큰을 별도 트랜잭션으로 삭제 | 같음 |
| `recipientCount`(started·completed 로그, `notification.batch.recipients`)와 처리 수 | 시작 때 읽은 전체 목록의 크기라 success + failure와 항상 같음 | 시작 시점 count 쿼리 값. 배치 도중 회원·멤버십·팀 상태가 바뀌면 실제 처리 수(completed 로그의 success + failure)와 다를 수 있음(2026-11-30 critic 지적 반영) |
| 배치 도중 팀 탈퇴·멤버십·팀 비활성화 | 시작 때 전체 목록을 읽고 발송 때는 회원 상태만 다시 확인. 멤버십·팀 변경은 배치가 끝날 때까지(10만 기준 약 21분) 반영되지 않음 | 반영되지 않는 틈이 청크 하나를 처리하는 시간으로 줄어듦. 발송 직전 재검증은 하지 않음(#239 묶음 발송과 충돌) |
| 트랜잭션 | 회원마다 쓰기 트랜잭션 1개 | 청크마다 읽기 2회(Spring Data 기본 readOnly). 쓰기 트랜잭션은 무효 토큰 삭제 때만 열림. 커밋 실패 경로는 삭제 트랜잭션뿐이고 지금과 같음 |

리스너 5곳의 `NotificationService.send` 경로: **변경 없음**.

## 범위: 건드려도 되는 파일
- `src/main/java/kusitms/spin/tikitak/service/notification/DailyQuestionOpenedNotificationBatchService.java`
- `src/main/java/kusitms/spin/tikitak/service/notification/NotificationService.java` (메서드 추가만, 기존 `send` 변경 금지)
- `src/main/java/kusitms/spin/tikitak/service/notification/NotificationPersistService.java` (`DeviceTokenTarget`을 재사용할 때만, 필요하면 읽기 메서드 추가)
- `src/main/java/kusitms/spin/tikitak/repository/team/TeamMemberRepository.java` (위 메서드를 키셋으로 바꾸고 count 메서드 추가)
- `src/main/java/kusitms/spin/tikitak/repository/notification/MemberDeviceTokenRepository.java`, 새 `repository/notification/projection/*`
- `src/main/java/kusitms/spin/tikitak/global/config/DailyQuestionOpenedNotificationProperties.java`
- 테스트: `DailyQuestionOpenedNotificationBatchServiceTest`, `NotificationServiceTest`, `DailyQuestionOpenedNotificationPropertiesTest`, `TeamMemberRepositoryIntegrationTest`, `MemberDeviceTokenRepositoryIntegrationTest`
- 문서: 새 `loadtest/results/2026-11-29-daily-question-push-only.md`, 새 `docs/decisions/2026-11-29-daily-question-push-only.md`, `docs/decisions/README.md`(색인 한 줄), 이 계약

## 완료 조건
- [x] `./gradlew test`, `./gradlew integrationTest`, `./gradlew spotlessCheck` 통과 — 2026-11-29 `./gradlew test integrationTest spotlessCheck --rerun-tasks`(16:45:28~16:50:01, 종료 코드 0). `build/test-results`: test 527건, integrationTest 158건, 실패·에러·건너뜀 0. 결과 파일 생성 시각 16:47:55·16:49:55로 이번 실행 구간 안
- [x] 배치 단위 테스트 (`DailyQuestionOpenedNotificationBatchServiceTest`, 커밋 1)
  - 청크 경계(청크 크기 2, 회원 5명이면 페이지 3회, `afterMemberId`가 앞 페이지의 마지막 id) — `readsMemberPagesByKeysetUntilShortPage`, 빈 마지막 페이지는 `stopsOnEmptyPageWhenLastPageIsFull`
  - 토큰 0개 회원은 발송기를 부르지 않고 success — `countsMemberWithoutTokensAsSuccessWithoutSending`
  - 토큰 조회 실패 시 그 청크 회원 수만큼 failure가 늘고 다음 청크를 진행 — `countsChunkAsFailureWhenTokenQueryFailsAndContinues`
  - 회원 페이지 실패 시 예외 전파 — `propagatesMemberPageFailure`
  - FCM 미설정 시 리포지토리 호출 없음(`never()`) — `skipsWhenPushIsNotAvailable`(`verifyNoInteractions(teamMemberRepository, deviceTokenRepository)`)
  - `NotificationPersistService.saveForActiveMember`가 배치 경로에서 호출되지 않음(`never()`) — `doesNotSaveNotificationAndSendsTypeOnlyData`
- [x] `NotificationService` 새 메서드 테스트: `PushMessage.data`에 `notificationId`가 없고 `type`이 있음, 무효 토큰 삭제가 기존과 같음 — `NotificationServiceTest`의 `sendPushOnlyDoesNotSaveAndBuildsDataWithTypeWithoutNotificationId`, `sendPushOnlyDeletesOnlyInvalidTokens`
- [x] 통합 테스트(Testcontainers)
  - 키셋 쿼리가 회원 id 오름차순, 중복 없이, 비활성 회원·멤버십·팀을 빼고 `afterMemberId` 다음부터 `size`개를 줌 — `TeamMemberRepositoryIntegrationTest.findDistinctMemberIdsWithActiveMembershipReadsKeysetPages`
  - count가 같은 조건의 개수 — 같은 클래스의 `countDistinctMemberIdsWithActiveMembership` 단언
  - 토큰 IN 조회가 요청한 회원의 토큰만 줌 — `MemberDeviceTokenRepositoryIntegrationTest.findTokenRowsByMemberIdsReturnsOnlyRequestedMembersTokens`
- [x] `run-batch-measure.sh --delay-ms 0`로 1만·10만 각 1회 측정. 결과 문서에 베이스라인과 같은 표 형식(`recipientCount`, `elapsedMs`, 초당 처리, pgss 상위 문장)을 쓰고 집계값마다 원시 파일을 적음(implementer 규칙)
  - `loadtest/results/2026-11-29-daily-question-push-only.md`. 10만 RUN_ID `20261129-163509`: 100,243명, 8,904ms, 초당 11,258.2명(베이스라인 77.9명의 144.5배). 1만 `20261129-164000`: 10,024명, 2,479ms, 초당 4,043.6명(55.7배)
  - 두 회차 모두 외부 부하 판정 `CONTAMINATION: POSSIBLE`(측정 앱 자신을 빼지 못한 몫이 큼, 결과 문서 1절). 재측정 여부는 따로 정함
  - 포트 예약(Windows 제외 범위 8036~8235)으로 실패한 `20261129-163024` 회차는 결과로 쓰지 않음. 앱 포트를 9182·9183으로 바꾼 뒤 측정
- [x] 측정 회차 뒤 `select count(*) from notification where type='DAILY_QUESTION_OPENED'`가 0인지 확인해 결과 문서에 남김 — 두 회차 모두 0(`raw/20261129-163645-notification-count-push-only-100k-0ms.txt`, `raw/20261129-164125-notification-count-push-only-10k-0ms.txt`, 결과 문서 3절)
- [x] 결정 기록: 저장하지 않기로 한 이유, 기각한 대안(on write A·B, on read C)과 그 이유, FE 확인 사항 — `docs/decisions/2026-11-29-daily-question-push-only.md`, 색인 `docs/decisions/README.md`

## 커밋 구성
1. 코드와 테스트(청크 읽기, 저장 없는 발송, Properties)
2. 측정 결과 문서와 결정 기록, 계약 상태 갱신
3. 키셋 쿼리 수정과 재측정 (2026-11-30 추가, 사람 승인)
   - 이유: 커밋 2 측정의 10만 EXPLAIN에서 `m.id > :afterMemberId`가 `team_member` 인덱스 조건으로 들어가지 않아, 페이지 위치에 비례해 읽는 행이 늘어남(afterMemberId 50000 페이지 53,388행, 16.5ms. `raw/20261129-explain-keyset-100k.txt`). 100만 추정이 선형 88.8초에서 약 240초로 바뀜(결과 문서 6절)
   - 작업: `findDistinctMemberIdsWithActiveMembership`이 `idx_team_member_member_status_team (member_id, status, team_id)`의 `member_id` 범위 스캔을 쓰게 함(예: `tm.member.id > :afterMemberId` 조건 추가, 또는 member 기준 EXISTS 형태). 결과 집합과 순서는 같아야 함(기존 통합 테스트 그대로 통과)
   - 완료 조건
     - [x] 10만 DB에서 afterMemberId 0 / 50000 / 마지막 근처 3개 페이지의 EXPLAIN (ANALYZE, BUFFERS)를 원시 파일로 남김. 읽는 행이 페이지 위치와 관계없이 청크 크기 수준임 — `raw/20261130-171823-explain-keyset-compare-100k.txt`(17:18:23, 측정 잠금 안, 10만 측정 전). 0 / 50000 / 99000 페이지에서 `team_member` 읽은 행 1,046 / 1,049 / 1,308행, 3.996 / 4.280 / 3.308ms(수정 전 쿼리는 같은 DB에서 1,046 / 53,388 / 104,894행). 일반 계획(force_generic_plan)도 1,046 / 1,049 / 1,053행. 결과 문서 10-3
     - [x] 1만·10만 재측정(`--delay-ms 0`). 결과 문서에 "수정 후" 절을 추가해 커밋 2 회차와 비교하고, 100만 추정을 다시 계산함 — 결과 문서 10절
       - 10만 `20261130-171855`: 100,243명, 8,257ms, 초당 12,140.4명(베이스라인 대비 155.9배, 커밋 2 회차 8,904ms 대비 1.078배). 키셋 pgss 101회 합계 1,693.6 → 575.0ms(평균 16.769 → 5.693ms, 최대 35.6 → 17.0ms)
       - 1만 A `20261130-171340` 3,169ms(초당 3,163.1명), 추가 회차 B `20261130-171523` 2,298ms(4,362.1명). 바뀌지 않은 토큰 조회도 2.3~3.5배 느려 1만은 환경 변동에 묻힘(결과 문서 10-6)
       - 100만 추정: 선형 약 82.4초(수정 전 88.8초~약 240초). 키셋 위치 비례 보정이 빠짐(결과 문서 10-8, 추정)
       - 세 회차 모두 `CONTAMINATION: POSSIBLE`. 측정 앱 PID를 빼는 근사 보정 뒤 평균 2.01 / 2.10 / 1.39로 기준 2.5 아래(결과 문서 10-7). 측정 뒤 `DAILY_QUESTION_OPENED` 0건
     - [x] 결과 집합과 순서가 같음 — 기존 통합 테스트 그대로 통과. 1만·10만 DB에서 전체 결과 차집합 0, 3페이지 id 목록 md5 동일(위 EXPLAIN 원시 파일과 `raw/20261130-165326-explain-keyset-compare-10k.txt`)
     - [x] `./gradlew test integrationTest spotlessCheck --rerun-tasks` 통과 — 2026-11-30 17:07:23~17:12:36, test 527건, integrationTest 159건(회귀 테스트 1건 추가), 실패·에러·건너뜀 0. 결과 파일 생성 시각 17:10:15·17:12:28로 실행 구간 안
     - 범위: `TeamMemberRepository.java`, 필요하면 `TeamMemberRepositoryIntegrationTest.java`, 결과 문서, 이 계약. 마이그레이션 없음 — 이 네 파일만 바꿈. 마이그레이션 없음
   - 구현 중 결정 (커밋 3)
     - **`tm.member.id` 대신 `fk(tm.member)`**: 작업 예시의 `tm.member.id > :afterMemberId`는 Hibernate가 `join tm.member m`을 재사용해 `m1_0.id > ?`로 바꿔 효과가 없었다(무효 회차 `20261130-170012`의 pgss SQL). `team_member.member_id`를 직접 가리키는 HQL `fk()`로 썼다. EXISTS 형태(b)는 1만 EXPLAIN에서 같은 문제(`team_member`를 처음부터 읽음)가 남아 고르지 않았다(결과 문서 10-2)
     - **회귀 테스트 추가**: 결과가 같은 두 SQL을 결과로는 구분할 수 없어서, `TeamMemberRepositoryIntegrationTest`에 Hibernate `StatementInspector`로 생성 SQL에 `tm*.member_id > ?`가 있는지 보는 테스트를 더했다. `tm.member.id` 버전에서 실패하는 것을 확인했다. 이 클래스에 `@TestPropertySource`가 붙어 Spring 테스트 컨텍스트가 하나 더 만들어진다
     - **1만 추가 회차(B)**: 지정 회차(A)에서 바뀌지 않은 토큰 조회까지 느려서 환경 변동을 보려고 한 번 더 쟀다

## 측정 환경 (2026-11-29 확인)
- 이 폴더에는 `loadtest/.env`가 없고(.gitignore 대상), Docker가 꺼져 있습니다.
- #215 폴더(`../test`)의 `.env`는 `LOADTEST_PROJECT=tikitak-loadtest-push`(55433/56380/59091/53001, 앱 8082·8083)입니다.
- 제안: #215 폴더에서 `docker compose ... down`(볼륨 유지)을 한 뒤, 그 `.env`를 이 폴더로 복사하고 여기서 `up`합니다.
  - 스크립트의 `working_dir` 확인(`run-batch-measure.sh:154`)이 이 폴더를 가리키게 됩니다.
  - 규모를 바꿀 때는 README 11-2대로 `pgdata`만 지웁니다.
  - 측정 잠금(`measure-lock.sh`)을 씁니다. #232 폴더(`../test-10`)의 측정과 겹치지 않게 합니다.

## 하지 말 것
- 기존 `NotificationService.send`와 리스너 경로 변경
- 묶음 발송, 병렬 처리, 속도 조절, 재개(#239~#241 범위)
- `PushSender` 인터페이스와 `LoadTestPushSender`의 지연 의미 변경
- `loadtest/README.md` 수정(PR #237과 충돌). 측정 절차가 바뀌지 않으므로 필요 없음
- 마이그레이션 추가
- 사람 승인 없이 커밋·푸시

## 구현 중 결정 (커밋 1 `1bcf5ea`, 설계와 다르게 한 것)
- **`NotificationService.isPushAvailable()` 추가**: 설계 3은 "메서드 추가"를 `sendPushOnly`로만 적었다. 동작 변경 표의 "FCM 미설정이면 대상 조회 없이 warn 1줄"을 지키려면 배치가 조회 전에 발송 가능 여부를 알아야 해서, `pushSender.isAvailable()`을 그대로 돌려주는 메서드를 하나 더 만들었다(`NotificationService.java`, 배치 첫 줄에서 호출).
- **`recipient.query.duration`에서 count 쿼리 제외**: 설계 6은 "청크 조회(회원 페이지와 토큰 조회)를 청크마다 기록"이라고만 적었다. 시작 시점 count 쿼리는 이 타이머 밖이다(배치 서비스에서 `queryTimer` 시작 전에 실행). 그래서 `elapsedMs` = count 쿼리 + `recipient_query_duration_seconds_sum` + `send_duration_seconds_sum` + 루프 오버헤드이고, `recipient_query_sum`에는 count 쿼리 시간이 들어 있지 않다.
- **`send.duration`을 청크마다 기록**: 베이스라인에서는 발송 루프 전체를 1회 기록했다. 이번에는 청크마다 기록하므로 `notification_batch_send_duration_seconds_count`와 `..._recipient_query_duration_seconds_count`는 실행당 1이 아니라 청크 수를 뜻한다. 조회 타이머는 대상 수가 청크 크기의 배수일 때 마지막 빈 페이지 조회 1회가 더해지고, 발송 타이머는 토큰 조회가 성공한 청크만 센다(배치 서비스 코드 기준). `_sum`은 여전히 전체 합계라 `run-batch-measure.sh` 요약은 그대로 읽힌다. `loadtest/README.md` 11-4의 "`elapsedMs`(받는 사람 조회 + 발송 루프)" 설명과는 count 쿼리만큼 다르다(README는 이 계약에서 수정하지 않음).

## 남은 리스크
- **(확인됨, 새 리스크로 바뀜)** 키셋 쿼리 실행 계획: 10만 DB EXPLAIN(`raw/20261129-explain-keyset-100k.txt`)과 pgss(101회 평균 16.769ms, 최대 35.6ms)로 확인했습니다. `distinct`는 Merge Join 결과를 `Unique`로 걸러 따로 정렬하지 않고 `limit`에서 끊습니다. 다만 `m.id > :afterMemberId`가 `team_member` 쪽 인덱스 조건에 붙지 않아, 중간 페이지(afterMemberId 50000)는 1,049행을 만들려고 `team_member` 인덱스를 처음부터 53,388행 읽었습니다(16.5ms, 첫 페이지 4.0ms). 페이지 비용이 위치에 비례해 늘어, 100만에서는 키셋 쿼리만 약 168초로 추정합니다(결과 문서 5·6절, 추정). 이 개선은 같은 계약의 커밋 3으로 추가했습니다(아래).
  - **(2026-11-30 커밋 3에서 해소)** `fk(tm.member) > :afterMemberId`를 더해 `team_member` Index Cond가 `member_id > N AND status`가 됐습니다. 10만 EXPLAIN에서 읽는 행이 페이지 위치와 관계없이 1,046~1,308행이고(`raw/20261130-171823-explain-keyset-compare-100k.txt`), 측정 pgss는 101회 평균 5.693ms, 최대 17.0ms입니다(`raw/20261130-171855-batch-push-only-keyset-100k-0ms-pgss.csv`). 100만 추정은 선형 약 82.4초입니다(결과 문서 10-8, 추정).
  - **남은 것**: 같은 범위를 두 테이블에 걸어 planner의 행 수 추정이 낮게 나옵니다(99000 페이지 추정 17행, 실제 1,308행). 이번 페이지·측정에서는 계획에 문제가 없었고, 100만에서 계획이 바뀌는지는 미확인입니다. 청크 조회 시간의 대부분(10만 약 5.07초)은 DB 밖이고 원인은 미확인입니다(결과 문서 10-6, 추정).
- 청크를 읽은 뒤 발송하기 전에 탈퇴한 회원에게 한 번 더 발송될 수 있습니다(틈은 청크 하나를 처리하는 시간).
- FE가 이 푸시를 받았을 때 `notificationId`로 읽음 API를 부르는지 미확인입니다.

## 참고
- 조사: 2026-11-28 researcher 보고(호출 경로, 회원당 쿼리 4회, 실패 처리 표)
- 결정 기록: `2026-11-05-external-call-outside-transaction.md`, `2026-11-24-push-sender-interface.md`, `2026-09-19-groupingby-for-one-to-many-batch-maps.md`
- lessons-log: :33(`never()`로 분기 고정), :38·:44(트랜잭션 경로 표), :55(측정 집계값 출처)
