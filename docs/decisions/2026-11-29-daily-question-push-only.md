# 오늘의 질문 도착 알림은 알림함에 저장하지 않고 푸시만 보낸다

- **날짜**: 2026-11-29
- **관련 이슈**: #238 (상위 #235 ①, Epic #236 ⑤)
- **상태**: 결정됨 (2026-11-28~29 사람 결정, 계약 승인)
- **계약**: [2026-11-29-daily-question-push-only](../contracts/2026-11-29-daily-question-push-only.md). 측정 결과: `loadtest/results/2026-11-29-daily-question-push-only.md`

## 상황 (Context)
- 오늘의 질문 도착 알림 배치(`DailyQuestionOpenedNotificationBatchService`, #214)는 활성 팀에 활성 멤버십이 있는 활성 회원 전원에게 매일 한 번 알림을 보낸다.
- #214 구현은 개인 알림과 같은 `NotificationService.send`를 회원마다 불렀다. 회원마다 트랜잭션 1개를 열고 회원 재조회, `notification` 행 INSERT, 토큰 조회를 했다.
- 베이스라인(#215, `loadtest/results/2026-11-25-bulk-notification-baseline.md`)에서 10만 명에 1,287.0초(초당 77.9명)였다. 10만 회차 앱 문장 DB 시간 36,000.0ms 중 알림 INSERT가 20,754.0ms(57.7%)였다.
- 100만 명 규모(Epic #236)로 가면 이 배치 하나가 `notification`에 하루 약 100만 행을 쌓는다. 지금 `notification` 행을 지우는 정리 배치는 없다.

## 검토한 선택지 (Options considered)

| 선택지 | 내용 | 기각 이유 |
|---|---|---|
| **저장 안 함, 푸시만 (채택)** | 행을 만들지 않고 이미 조회한 토큰으로 푸시만 보낸다(`NotificationService.sendPushOnly`) | 아래 "남은 리스크" |
| A. JDBC `INSERT … SELECT` (on write) | 청크마다 회원 1,000명분 알림을 SQL 한 문장으로 넣는다 | 빠르지만 하루 약 100만 행 누적 문제는 그대로 남는다. 리포지토리에 없던 JDBC 직접 쓰기 패턴이 새로 생긴다. 테스트용 H2(`src/test/resources/application.yaml`의 `jdbc:h2:mem:...;MODE=PostgreSQL`)와 Postgres 문법 차이 때문에 테스트 경로를 따로 나눠야 한다 |
| B. `SEQUENCE` id + Hibernate JDBC batch (on write) | `Notification` id를 IDENTITY에서 SEQUENCE로 바꿔 Hibernate 배치 INSERT를 쓴다 | 저장량 문제는 A와 같다. 엔티티를 영속성 컨텍스트에 올리는 비용이 남는다. id 전략 변경이 개인 알림 리스너 5곳의 `send` 경로에도 영향을 준다 |
| C. 브로드캐스트 1행 (on read) | 하루에 공지 행 1개만 저장하고, 조회할 때 회원별 알림과 합친다 | 알림 목록·안 읽은 수·단건 읽음·전체 읽음 4개 API(`NotificationController` `GET /api/v1/me/notifications`, `/unread-count`, `PATCH /{notificationId}/read`, `/read-all`)를 모두 UNION 형태로 바꿔야 한다. 공지 행과 개인 알림 행의 id 충돌, 회원별 읽음 상태 저장, 대상 규칙(그날 활성 멤버십이 있던 회원만)을 조회 시점에 재현하는 문제가 생긴다. FE도 바뀐다. 장기적으로 전체 공지 기능이 생기면 다시 검토한다 |

## 결정 (Decision)
- `DAILY_QUESTION_OPENED`는 `notification` 행을 만들지 않는다. 알림함 목록과 안 읽은 수에 나타나지 않는다.
- push data에는 `type`(`DAILY_QUESTION_OPENED`)만 넣는다. `notificationId`는 넣지 않는다(`NotificationService.toPushMessage`에 null을 넘김).
- 푸시를 눌렀을 때 이동할 화면(작성 페이지, 안 되면 홈)은 FE가 정한다.
- 개인 알림 5종(`FEED_COMMENT`, `FEED_COMMENT_REPLIED`, `DAILY_QUESTION_UPLOADED`, `FEED_UPLOADED`, `FEED_TAGGED`)은 지금처럼 저장 후 발송(on write)한다. `NotificationEventListener`의 `send` 호출 5곳은 바꾸지 않는다.
- 기존 행 정리 마이그레이션은 쓰지 않는다. dev DB에 남은 이 타입의 행은 그대로 둔다.

## 이유 (Rationale)
- **알림함에 남길 가치가 없다.** 매일 같은 문구("오늘의 질문이 도착했어요")이고, 오늘의 질문은 홈 화면에서 바로 보인다.
- **안 읽은 수를 오염시킨다.** 저장하면 매일 1건씩 안 읽은 알림이 늘어, 개인 알림(댓글·태그 등)이 왔는지 안 읽은 수로 알기 어려워진다.
- **저장량.** 100만 명이면 하루 약 100만 행, 1년이면 약 3.65억 행이 쌓인다(계산: 1,000,000 × 365). 정리 배치가 없다.
- **속도.** 저장을 빼면 회원당 INSERT와 FK 검사, 회원 재조회, 회원별 트랜잭션이 사라진다. 청크 조회와 함께 측정한 10만 명 결과는 8.904초(초당 11,258.2명, 베이스라인의 144.5배)다. 1회 측정이고 외부 부하 판정은 POSSIBLE이다(`loadtest/results/2026-11-29-daily-question-push-only.md`). 저장 제거와 청크 조회의 몫을 따로 재지는 않았다. 키셋 쿼리를 고친 뒤(같은 PR 커밋 3) 10만은 8.257초(초당 12,140.4명, 155.9배)다(결과 문서 10절).
- **운영에 정리할 행이 없다.** `origin/main`(2026-11-29 fetch, `9723573`)에는 배치 서비스 파일이 없고(`git cat-file -e origin/main:src/main/java/kusitms/spin/tikitak/service/notification/DailyQuestionOpenedNotificationBatchService.java` 실패), `git grep DAILY_QUESTION_OPENED origin/main -- src/` 결과가 0건이다. `origin/main`의 `NotificationType`은 `FEED_COMMENT`, `FEED_COMMENT_REPLIED`, `DAILY_QUESTION_UPLOADED` 3개뿐이다. 운영 DB에 이 타입의 행이 생긴 적이 없다고 본다(운영 DB를 직접 조회하지는 않았다).

## 트레이드오프 / 남은 리스크
- **FE 확인 필요**: FE가 이 푸시를 받았을 때 data의 `notificationId`로 읽음 API(`PATCH /api/v1/me/notifications/{notificationId}/read`)를 부르는지 **미확인**이다. 부른다면 이 푸시에는 `notificationId`가 없으므로 FE가 이 타입을 건너뛰어야 한다. PR 본문에 FE 확인 사항으로 적는다.
- 알림함에서 "어제 질문 알림"을 다시 볼 수 없다. 사용자가 푸시를 놓치면 홈 화면으로만 알 수 있다.
- 발송 기록이 DB에 남지 않는다. 누구에게 보냈는지는 배치 로그(`recipientCount`, `successCount`, `failureCount`)와 지표(`notification.batch.*`)로만 안다. 회원 단위 재발송·중복 방지(#241)에는 따로 진행 기록이 필요하다.
- 청크를 읽은 뒤 발송 전에 탈퇴한 회원에게 한 번 더 발송될 수 있다(틈은 청크 하나를 처리하는 시간). 탈퇴는 토큰도 지우므로(`MeService.java:201` `deleteAllByMemberId`) 토큰 조회가 탈퇴 뒤라면 발송하지 않는다.
- 전체 공지 기능이 생기면 C(브로드캐스트 1행)를 다시 검토한다.
