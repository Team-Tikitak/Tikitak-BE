# 작업 계약: 질문 도착 알림 기본 발송 시각을 KST 10:03으로 옮긴다

- **관련 이슈**: #242 (상위 #235, Epic #236 ⑤)
- **브랜치**: `Refactor/#242-question-push-send-time` (develop에서 분기)
- **상태**: 완료 (2026-12-02, PR #247)

## 목표
오늘의 질문 도착 알림 배치의 기본 cron을 `0 0 0 * * *`(KST 자정 정각)에서 `0 3 10 * * *`(KST 10:03:00)으로 바꾼다. FCM 권고(:00·:15·:30·:45 앞뒤 2분 회피)를 지키고, 자정 푸시가 사용자를 깨우는 문제도 없앤다. env override(`DAILY_QUESTION_OPENED_NOTIFICATION_CRON`) 구조는 그대로 둔다.

## 결정 (사람, 2026-12-02)
- 발송 시각: **오전 10시대, 10:03**. 10:00 정각은 FCM 권고와 충돌해 :03을 골랐다.
- cron 값 검증(자정 전 시각을 막는 검증)은 **추가하지 않는다**. 위험은 결정 기록에 남긴다.
- 기각한 안
  - 00:03: FCM 권고는 지키지만 자정 푸시 문제는 남는다(사람 선택).
  - 랜덤 지터: Spring cron으로 표현할 수 없어 새 코드가 필요하다. 이미 60초 램프업 토큰 버킷(#241)이 있어 이득이 작다(추정).

## 근거 (코드 확인)
- 기본값은 한 곳에만 있다: `DailyQuestionOpenedNotificationProperties.java:40` `DEFAULT_CRON`, `:59-61` blank/null이면 기본값. yaml `application.yaml:105`는 `${...:}`(빈 값 → 기본값).
- "오늘의 질문"은 조회할 때마다 `KstDateProvider.today()`(KST 날짜 경계)로 계산된다(`DailyQuestionService.java:186-197`). 질문을 배정하는 배치는 없다. 따라서 앱의 질문은 자정에 바뀌고, 알림을 같은 날 10:03에 보내도 대상 날짜·질문·중복 방지 키 `(type, run_date)`(`NotificationBatchRunService.java:69-85`)가 같다.
- 메시지는 날짜와 무관한 고정 문구다(`DailyQuestionOpenedNotificationBatchService.java:111-112`).
- 겹치는 배치: 04:00~04:45 정리 배치들, outbox 재시도 `0 */30 * * * *`. 10:03은 어느 것과도 같은 시각이 아니다. 스케줄러 풀은 1이다(계약 `2026-11-24-daily-question-opened-notification.md:87`. 이번에는 다시 확인하지 않음).
- 100만 명 규모 소요: 병렬도 1에서 222.4초(가짜 발송기 0ms, `loadtest/results/2026-12-01-question-push-rate-retry.md:16`). 10:03에 시작하면 약 10:06:42에 끝나 :15 회피 구간(10:13~10:17) 전이다(계산). 실제 FCM 왕복 기준은 미확인.

## 의도된 동작 변경
| 경우 | 이전 | 이후 |
|---|---|---|
| cron env 없음 또는 빈 값 (운영 기본) | 매일 KST 00:00:00 실행 | 매일 KST 10:03:00 실행 |
| cron env에 값 지정 | 그 값 | 그 값 (변경 없음) |
| cron `-` (테스트·측정) | 등록 안 함 | 등록 안 함 (변경 없음) |
| 재개 스케줄러(5분 주기) | 00:00 이후 오늘 행이 생기면 재개 | 10:03 전에는 오늘 행이 없어 `NO_RUN`으로 아무것도 안 함, 이후 같음 |
| 크래시 뒤 재개 | 같은 날 안에서만 재개(자정 직후 시작이라 여유 약 24시간) | 같은 날 안에서만 재개(여유 약 14시간) |

## 범위: 건드려도 되는 파일
- `src/main/java/kusitms/spin/tikitak/global/config/DailyQuestionOpenedNotificationProperties.java`: `DEFAULT_CRON` 값, javadoc `:8` "비어 있으면 매일 자정"
- `src/test/java/kusitms/spin/tikitak/global/config/DailyQuestionOpenedNotificationPropertiesTest.java`: 기대값 `:63`, `:76`, `:385`, DisplayName `:57`, `:68`, `:379`
- `docs/decisions/2026-12-02-question-push-send-time.md` (새 파일)과 `docs/decisions/README.md` 색인 한 줄
- `loadtest/results/2026-11-25-bulk-notification-baseline.md`: 후보 8에 "#242에서 KST 10:03으로 처리" 메모 한 줄
- 이 계약 파일

## 완료 조건
- [ ] `DEFAULT_CRON`이 문자 단위로 `"0 3 10 * * *"`이다.
- [ ] 바인딩 경로 테스트 3개(키 없음, 빈 문자열, `ApplicationContextRunner` + `ScheduledTaskHolder` 등록)가 `"0 3 10 * * *"`를 기대하고 통과한다. DisplayName에 "자정"이 남지 않는다.
- [ ] `src/main`, `src/test`에서 `"0 0 0 \* \* \*"`를 grep하면 0건이다.
- [ ] `application.yaml`, `src/test/resources/application.yaml`, 배치 서비스, 재개 스케줄러는 바뀌지 않는다(`git diff --stat`으로 확인).
- [ ] `./gradlew spotlessCheck`, `./gradlew test` 통과. DB·쿼리를 건드리지 않으므로 `integrationTest`는 필요 없다.
- [ ] 결정 기록에 다음이 있다: 선택(10:03)과 이유, 기각한 안, 남은 리스크.

## 남은 리스크 (결정 기록에 옮긴다)
- 자정부터 10:03 사이에 이미 답한 사람에게도 "도착" 알림이 간다. 대상 쿼리는 답변 여부를 거르지 않는다. 거를지는 범위 밖이다.
- 운영·dev GitOps에 `DAILY_QUESTION_OPENED_NOTIFICATION_CRON`이 설정돼 있으면 기본값을 바꿔도 시각이 바뀌지 않는다(미확인).
- env에 자정 직전 시각(23:xx 등)을 넣으면 `run_date`는 실행일(KST)로 맞게 기록되지만, 곧 끝나는 질문에 대해 "도착" 알림이 가고 자정 뒤에 앱을 연 사용자는 다음 날 질문을 본다. 실행이 자정을 넘기면 재개 스케줄러는 새 날짜로 찾아 `NO_RUN`이 되므로(`NotificationBatchRunService.java:80-85`) 남은 발송을 이어받지 않는다. 검증하는 장치는 없다(사람 결정).
- 배포를 피해야 하는 시간대가 자정에서 10:03 전후로 바뀐다. #241 이후로는 DB 선점이 중복을 막는다.
- push data `type`과 이동 화면은 FE가 정한다(#238). 발송 시각 변경도 FE와 공유한다.

## 커밋 구성
1. 커밋 하나: 기본 cron 변경 + 테스트 + 결정 기록 + 색인 + 베이스라인 메모 + 계약

## 하지 말 것
- 범위 밖 리팩터링, 손으로 하는 포맷 정리
- yaml env 이름이나 구조 변경, cron 검증 추가, 지터 구현
- 과거 계약·결정 기록의 "자정" 표현 수정 (그 시점의 기록이므로 그대로 둔다)
- 사람 승인 없이 커밋/푸시

## 참고
- `loadtest/results/2026-11-25-bulk-notification-baseline.md:231-236`, `:300-302` (FCM 권고, 후보 8)
- `docs/decisions/2026-12-01-question-push-rate-retry-resume.md` (재개·중복 방지)
- lessons-log `:34` (Properties 기본값은 바인딩 경로로 확인)
