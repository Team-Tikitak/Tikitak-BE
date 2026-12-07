# 오늘의 질문 도착 알림의 기본 발송 시각을 KST 자정에서 KST 10:03으로 옮긴다

- **날짜**: 2026-12-02
- **관련 이슈**: #242 (상위 #235, Epic #236 ⑤)
- **상태**: 결정됨 (2026-12-02 사람 결정, 계약 승인)
- **계약**: [2026-12-02-question-push-send-time](../contracts/2026-12-02-question-push-send-time.md)

## 상황 (Context)
- 오늘의 질문 도착 알림 배치의 기본 cron은 `0 0 0 * * *`(매일 KST 00:00:00)이었다. 기본값은 `DailyQuestionOpenedNotificationProperties.DEFAULT_CRON` 한 곳에만 있고, cron이 null·빈 값이면 이 값을 쓴다. `application.yaml`은 `${DAILY_QUESTION_OPENED_NOTIFICATION_CRON:}`(빈 값 → 기본값)이다.
- FCM 문서는 :00·:15·:30·:45 앞뒤 2분을 피하라고 권고한다. 자정 정각은 이 권고와 정면으로 겹친다(베이스라인 `loadtest/results/2026-11-25-bulk-notification-baseline.md` 6절, 8절 후보 8).
- 자정 푸시는 사용자를 깨울 수 있다.
- "오늘의 질문"은 조회할 때마다 `KstDateProvider.today()`(KST 날짜 경계)로 계산하고, 질문을 배정하는 배치는 없다(`DailyQuestionService.java:186-197`). 앱의 질문은 자정에 바뀌고, 알림은 언제 보내든 그날의 질문을 가리킨다.

## 검토한 선택지 (Options considered)

| 안 | 채택 여부 | 이유 |
|---|---|---|
| KST 10:03 (`0 3 10 * * *`) | 채택 | 오전 10시대로 옮겨 자정 푸시 문제를 없앤다. 10:00 정각은 FCM 권고(:00 앞뒤 2분)와 충돌해 :03을 골랐다(2026-12-02 사람 결정) |
| KST 00:03 | 기각 | FCM 권고는 지키지만 자정 푸시 문제는 남는다(사람 선택) |
| 랜덤 지터 | 기각 | Spring cron으로 표현할 수 없어 새 코드가 필요하다. 이미 60초 램프업 토큰 버킷(#241)이 있어 얻는 것이 작다(**추정**) |
| cron 값 검증(자정 전 시각 금지) 추가 | 기각 | 추가하지 않는다(2026-12-02 사람 결정). 위험은 아래 "남은 리스크"에 남긴다 |

## 결정 (Decision)
- `DailyQuestionOpenedNotificationProperties.DEFAULT_CRON`을 `"0 3 10 * * *"`로 바꾼다. env override(`DAILY_QUESTION_OPENED_NOTIFICATION_CRON`) 구조, yaml, 배치 서비스, 재개 스케줄러는 바꾸지 않는다.
- 동작 변경

| 경우 | 이전 | 이후 |
|---|---|---|
| cron env 없음 또는 빈 값 (운영 기본) | 매일 KST 00:00:00 실행 | 매일 KST 10:03:00 실행 |
| cron env에 값 지정 | 그 값 | 그 값 (변경 없음) |
| cron `-` (테스트·측정) | 등록 안 함 | 등록 안 함 (변경 없음) |
| 재개 스케줄러(5분 주기) | 00:00 이후 오늘 행이 생기면 재개 | 10:03 전에는 오늘 행이 없어 `NO_RUN`으로 아무것도 안 함, 이후 같음 |
| 크래시 뒤 재개 | 같은 날 안에서만 재개(자정 직후 시작이라 여유 약 24시간) | 같은 날 안에서만 재개(여유 약 14시간) |

## 이유 (Rationale)
- **날짜·질문·중복 방지 키가 바뀌지 않는다.** 앱의 질문은 자정에 바뀌고, 같은 날 10:03에 보내도 대상 날짜·질문·중복 방지 키 `(type, run_date)`(`NotificationBatchRunService.java:69-85`)가 같다. 메시지는 날짜와 무관한 고정 문구다(`DailyQuestionOpenedNotificationBatchService.java:111-112`).
- **다른 배치와 시각이 겹치지 않는다.** 정리 배치들은 04:00~04:45, outbox 재시도는 `0 */30 * * * *`이다. 10:03은 어느 것과도 같은 시각이 아니다. 스케줄러 풀은 1이다(계약 [2026-11-24-daily-question-opened-notification](../contracts/2026-11-24-daily-question-opened-notification.md) 87줄. 이번에는 다시 확인하지 않음).
- **다음 회피 구간 전에 끝난다(가짜 발송기 기준).** 100만 명 규모에서 병렬도 1이 222.4초 걸렸다(가짜 발송기 0ms, `loadtest/results/2026-12-01-question-push-rate-retry.md` 16줄). 10:03에 시작하면 약 10:06:42에 끝나 :15 회피 구간(10:13~10:17) 전이다(계산). 실제 FCM 왕복 기준 소요는 **미확인**이다.

## 트레이드오프 / 남은 리스크
- **자정부터 10:03 사이에 이미 답한 사람에게도 "도착" 알림이 간다.** 대상 쿼리는 답변 여부를 거르지 않는다. 거를지는 이번 범위 밖이다.
- **운영·dev GitOps에 `DAILY_QUESTION_OPENED_NOTIFICATION_CRON`이 설정돼 있으면 기본값을 바꿔도 시각이 바뀌지 않는다(미확인).**
- **env에 자정 직전 시각(23:xx 등)을 넣으면 알림과 질문이 어긋난다.** `run_date`는 실행일(KST)로 맞게 기록되지만, 곧 끝나는 질문에 대해 "도착" 알림이 가고 자정 뒤에 앱을 연 사용자는 다음 날 질문을 본다. 실행이 자정을 넘기면 재개 스케줄러는 새 날짜로 찾아 `NO_RUN`이 되므로(`NotificationBatchRunService.java:80-85`) 남은 발송을 이어받지 않는다. 검증하는 장치는 없다(사람 결정).
- **배포를 피해야 하는 시간대가 자정에서 10:03 전후로 바뀐다.** #241 이후로는 DB 선점이 중복을 막는다([2026-12-01-question-push-rate-retry-resume](2026-12-01-question-push-rate-retry-resume.md)).
- **push data `type`과 이동 화면은 FE가 정한다(#238).** 발송 시각 변경도 FE와 공유한다.
