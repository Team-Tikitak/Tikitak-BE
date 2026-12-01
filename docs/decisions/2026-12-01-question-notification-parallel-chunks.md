# 오늘의 질문 도착 알림 배치는 키셋 조회를 순차로 두고 청크의 토큰 조회·발송만 전용 고정 풀에서 병렬로 처리한다(운영 기본 병렬도 1)

- **날짜**: 2026-12-01
- **관련 이슈**: #240 (상위 #235 ③, Epic #236 ⑤)
- **상태**: 결정됨 (2026-12-01 사람 결정, 계약 승인)
- **계약**: [2026-12-01-question-notification-parallel-chunks](../contracts/2026-12-01-question-notification-parallel-chunks.md). 측정 결과: `loadtest/results/2026-12-01-question-notification-parallel.md`

## 상황 (Context)
- #239 뒤 오늘의 질문 도착 알림 배치(`DailyQuestionOpenedNotificationBatchService`)는 한 스레드에서 청크(회원 1,000명)마다 "키셋 페이지 조회 → 토큰 IN 조회 → 500개 묶음 발송"을 차례로 했다. #239 결과의 10만 0ms에서 청크 조회가 `elapsedMs`의 86.9%였다(`loadtest/results/2026-11-30-push-bundle-send.md` 3절).
- 목표 (1)은 "100만 명을 1분 안에 발송기로 넘김"(가짜 발송기 0ms 기준)이다. 계약을 쓸 때 100만 값은 10만 실측을 선형으로 늘린 추정뿐이었다(#238 결과 10-8 약 82.4초, 목표의 72.8%로 판단). 100만 실측은 이번이 처음이다.
- 운영 배치는 스케줄러 스레드(풀 1)에서 돌고, API와 같은 Hikari 풀을 쓴다. FCM SDK는 자체 실행기(100 스레드)로 요청을 보낸다([2026-11-30-push-bundle-send](2026-11-30-push-bundle-send.md) "남은 리스크").

## 검토한 선택지 (Options considered)

| 주제 | 채택 | 기각한 안과 이유 |
|---|---|---|
| 병렬 구조 | **A**: 키셋 페이지 조회는 배치 스레드에서 지금처럼 순서대로 한다. 청크마다 "토큰 IN 조회 + 묶음 발송"을 작업 하나로 만들어 전용 executor에 넘긴다 | **B**(id 범위를 나눠 키셋까지 병렬): 범위 경계 계산과 #241 재개 설계(범위마다 진행 위치)가 복잡해진다. A로 목표를 못 채우면 후속 이슈로 내기로 했다(2026-12-01 사람 결정). 측정 결과 목표를 채워 지금은 내지 않는다(아래 "이유") |
| 스레드 종류 | 고정 크기 플랫폼 스레드 풀(`ThreadPoolTaskExecutor`, core = max = 병렬도, 큐 = 병렬도) | 가상 스레드: 병렬도가 한 자릿수이고 DB 풀(10)과 FCM SDK 실행기(100)에 묶여 얻을 이점이 없다. 가상 스레드여도 동시 실행 상한용 세마포어가 어차피 필요하다. 전역 `spring.threads.virtual`은 계약 "하지 말 것"이다 |
| 동시 실행 상한 | 배치 스레드가 `Semaphore(병렬도)`를 `acquireUninterruptibly`로 얻고 제출, 작업이 `finally`에서 놓는다(슬라이딩 윈도우). 진행 중인 청크는 최대 병렬도개이고, 키셋 조회는 앞 청크 처리와 겹쳐 진행된다. 세마포어가 막으므로 큐(용량 = 병렬도)는 차지 않고, 제출 거부는 종료 중일 때만이다(`AsyncConfig` 주석) | 계약에서 따로 비교한 안은 없다(계약 설계 3번, 오케스트레이터 제안을 사람이 승인) |
| 기존 `notificationExecutor` 재사용 | 쓰지 않고 전용 빈 `dailyQuestionOpenedNotificationExecutor`를 만든다 | 재사용: 계약 "하지 말 것"(`notificationExecutor` 변경 금지, 리스너 5곳이 씀)에 따라 쓰지 않았다. 두 안을 측정으로 비교하지는 않았다 |
| 운영 기본 병렬도 | **1** (측정할 때만 env로 올림). 운영 값은 #241에서 속도 조절과 함께 정한다 | 기본 4 등: #241의 토큰 버킷이 없는 상태에서 병렬도를 올리면 실제 FCM 한도(분당 60만)를 넘을 수 있다. 또 배치가 API와 같은 Hikari 풀을 병렬도 + 1개까지 쓴다 |
| 페이지 조회 실패·제출 거부 | 새 청크 제출을 멈추고, 이미 넘긴 청크가 모두 끝날 때까지 기다린 뒤 원래 예외를 그대로 던진다. completed 로그·batch timer는 남기지 않는다(지금과 같음) | 계약에서 따로 비교한 안은 없다(2026-12-01 사람 결정). 기다린 뒤 던지는 것은 "메서드는 모든 청크가 끝난 뒤 반환한다"는 지금 동작을 지키기 위해서다. Runner·측정 스크립트가 이 동작에 의존한다(계약 설계 3번) |
| 작업 밖으로 빠져나온 예외(`Error` 등) | 작업이 `RuntimeException \| Error` 중 처음 것을 `AtomicReference`에 기록하고, 배치 스레드가 모든 작업을 기다린 뒤 그 객체를 그대로 던진다 | future에서 꺼내 던지기: `CompletionException`을 벗겨야 하고, 새 예외로 감싸면 ArchUnit C9(raw 예외 금지)에 걸린다. 같은 객체를 다시 던지면 새 예외가 없다 |
| `parallelism` 타입 | `Integer`. null이거나 1 미만이면 1 | `int`: yaml의 `${DAILY_QUESTION_OPENED_NOTIFICATION_PARALLELISM:}`가 env 없이 빈 값이면 null로 바인딩되고 `int`에 넣지 못해 `ConfigurationPropertiesBindException`으로 기동이 실패한다(커밋 1 implementer 실험, 계약 "구현 중 결정"). 계약 설계의 "비어 있으면 0 → 1"은 틀린 전제였다 |
| 지표 | 새 타이머 `notification.batch.member.page.duration`(키셋 1회, 배치 스레드). `notification.batch.recipient.query.duration`은 "토큰 IN 조회만"(작업 스레드)으로 의미를 바꾸고, 바뀐 의미를 README 11-4·결과 문서에 적는다 | 의미 유지("키셋 + 토큰"): 두 조회가 다른 스레드에서 돌아 한 타이머로 잴 수 없다(계약 설계 4번) |

## 결정 (Decision)
- `DailyQuestionOpenedNotificationProperties.parallelism`(`Integer`, 기본 1). `application.yaml` `parallelism: ${DAILY_QUESTION_OPENED_NOTIFICATION_PARALLELISM:}`.
- `AsyncConfig.dailyQuestionOpenedNotificationExecutor`: `ThreadPoolTaskExecutor`, core = max = 큐 용량 = 병렬도, 스레드 이름 `daily-question-notification-`, `waitForTasksToCompleteOnShutdown=true`, `awaitTerminationSeconds=20`.
- 배치: 키셋 조회(배치 스레드) → 세마포어 획득 → `CompletableFuture.runAsync(청크 작업, executor)`. 작업은 지금의 토큰 조회·토큰 조회 실패 처리·묶음 만들기·`sendBundle`을 그대로 옮긴 것이고, 끝날 때 세마포어를 놓는다. success/failure 집계는 `LongAdder`. 모든 작업이 끝난 뒤 반환한다.
- 청크 안 묶음 구성과 순서는 그대로다. 청크 사이 발송 순서는 정해지지 않는다.
- 트랜잭션 경계는 바꾸지 않았다. 실행 스레드만 바뀐다.

## 이유 (Rationale)
- **측정.** 자세한 수치와 출처는 결과 문서에 있다. 모두 1회 측정이고 외부 부하 판정은 POSSIBLE(보정하면 기준 아래)이다.
  - 목표 (1)은 달성했다. 100만 0ms `elapsedMs`가 병렬도 1 27,434ms, 4 24,942ms, 8 25,079ms다.
  - **다만 목표는 #239 코드에서 이미 달성돼 있었다.** 같은 100만 시드에서 #239 코드(`23fa77b`)가 36,485ms였다. 계약을 쓸 때의 100만 값(#238 결과 10-8 약 82.4초)과 #239 10만 실측을 같은 방법으로 늘린 값(약 76.0초, 결과 문서 5절 계산)은 모두 10만 실측의 선형 추정이었다. 같은 코드 실측과 비교할 수 있는 #239 코드는 추정이 실측의 2.08배였다(#238 코드는 100만 실측이 없어 비교 불가. 원인은 10만 회차에 섞인 고정비로 보는 **가설**, 결과 문서 5절).
  - 이번 변경의 기여는 같은 시드에서 36,485 → 24,942ms(1.46배)다. 병렬도 1만으로도 키셋 조회가 앞 청크 처리와 겹쳐 27,434ms(1.33배)다.
  - 10만 50ms(가정값)에서는 병렬도 8이 발송 지연을 겹쳐 숨겨 #239 결과의 22,456ms가 5,474ms가 됐다(다른 날 비교, 4.10배). 실제 FCM 왕복이 길수록 병렬의 효과가 크다.
- **구조 B를 지금 하지 않는 이유.** 병렬도 4 이상(100만)에서는 배치 스레드의 키셋 순차 조회(`member_page` sum)와 배치 타이머 시작~started 로그 간격(count 쿼리 pgss 3.6~4.0초 포함, 결과 문서 8절)을 더한 값이 `elapsedMs`의 98.8~99.6%라 A의 하한에 닿았다(병렬도 4 → 8 개선 없음). 하한을 더 낮추려면 B가 필요하지만, 목표가 운영 기본(병렬도 1)으로도 채워졌고(목표의 45.7%), #241 전에는 운영 병렬도를 올리지 않는다. B는 그만큼의 복잡도(범위 경계, 범위별 재개)를 들일 이유가 아직 없다. 규모가 더 커지거나 운영 DB에서 키셋이 느리면 다시 본다.
- **운영 기본 1.** 병렬도 1도 구조상 키셋과 청크 처리가 겹쳐 #239보다 빠르고, 동시에 보내는 묶음은 여전히 1개라 FCM으로 나가는 속도는 #239와 같은 성격이다. 속도 조절이 생기는 #241에서 풀 크기와 함께 올릴지 정한다.

## 트레이드오프 / 남은 리스크
- **예외 전파 시점이 바뀌었다.** 작업 밖으로 빠져나온 예외(`Error`, 작업 안 `catch (Exception)`에 안 걸리는 `RuntimeException`)는 이전에는 배치 스레드에서 즉시 전파됐고, 이제는 다른 작업이 모두 끝난 뒤 전파된다. 그동안 배치 스레드는 작업 실패를 바로 알지 못해 페이지 조회가 끝날 때까지 새 청크를 계속 제출할 수 있다. 작업 안의 토큰 조회·묶음 발송은 `catch (Exception)`으로 감싸져 있어 실제로 빠져나오는 `RuntimeException`은 거의 없다.
- **커넥션.** 배치가 Hikari 풀을 최대 병렬도 + 1개까지 쓴다. 측정(풀 10)에서는 획득 대기가 작았고 샘플 기준 active 최대 3이었다(결과 문서 3·4절). 운영 풀 크기는 확인하지 않았다.
- **지표 의미 변경.** `recipient.query.duration`을 #239까지의 값과 바로 비교하면 안 된다. 병렬일 때 작업 스레드 타이머 sum은 `elapsedMs`를 넘는다(README 11-4, 결과 문서 9절).
- 배치는 여전히 스케줄러 스레드(풀 1)를 끝날 때까지 잡는다(지금과 같음).
- **완료 대기는 executor 종료 설정에 기댄다.** 전용 executor는 `waitForTasksToCompleteOnShutdown=true`라 종료 시 `shutdown()`으로 큐에 있던 청크도 실행한다(`AsyncConfig`). 이 설정을 끄면 Spring이 `shutdownNow`로 큐의 청크를 버리고, 그 청크의 future가 끝나지 않아 배치 스레드가 완료 대기에서 멈출 수 있다(세마포어도 반환되지 않음). 설정은 `AsyncConfigTest`가 고정한다(2026-12-01 critic 지적).
- 측정은 이 PC·로컬 Docker Postgres 기준이다. 운영 DB에서의 100만 count 쿼리(로컬 약 3.6~4.0초)와 키셋 1,003회 시간은 미확인이다.
