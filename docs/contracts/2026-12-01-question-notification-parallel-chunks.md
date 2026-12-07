# 작업 계약: 질문 도착 알림 청크 병렬 처리

- **관련 이슈**: #240 (상위 #235 ③, Epic #236 ⑤)
- **브랜치**: `Refactor/#240-question-notification-parallel` (origin/develop 23fa77b 기준. Orca 브랜치에서 이름 변경 완료)
- **상태**: 완료 (2026-12-01, PR #245)

## 목표
오늘의 질문 도착 알림 배치가 청크(회원 1,000명)의 토큰 조회와 발송을 전용 executor에서 병렬로 처리하게 합니다. 병렬도는 설정값(`*Properties`)으로 둡니다. 10만·100만을 가짜 발송기(0ms)로 실측해 목표 (1) "100만 명을 1분 안에 발송기로 넘김"을 판정합니다.

## 결정 사항 (2026-12-01 사람 선택)
- **구조 A**: 키셋 페이지 조회는 배치 스레드에서 지금처럼 순서대로 합니다. 청크마다 "토큰 IN 조회 + 묶음 발송"을 작업 하나로 만들어 전용 executor에 넘깁니다. 기각한 B(id 범위를 나눠 키셋까지 병렬)는 범위 경계 계산과 #241 재개 설계가 복잡해져서 뺐습니다. A로 목표를 못 채우면 B를 후속 이슈로 냅니다.
- **운영 기본 병렬도 1**: 속도 조절(토큰 버킷)이 #241에 있어서, 그 전에 병렬도를 올리면 실제 FCM 한도(분당 60만)를 넘을 수 있습니다. 측정할 때만 env로 올립니다. 운영 값은 #241에서 정합니다.
- **페이지 조회 실패**: 새 청크 제출을 멈추고, 이미 넘긴 청크가 모두 끝날 때까지 기다린 뒤 원래 예외를 다시 던집니다(지금처럼 completed 로그와 batch timer는 남기지 않음).
- **측정**: 10만 × 병렬도 1/2/4/8(0ms). 100만은 병렬도 1과 10만에서 가장 좋은 값 1~2개(0ms)(실제로 돈 값: 10만 상위 두 값인 병렬도 8(4,688ms)·4(4,986ms). 2026-12-01 측정). 참고로 10만 최적 병렬도 50ms 1회, 기여도 기록용으로 #239 코드(23fa77b) 100만 0ms 1회를 잽니다.
- **스레드 종류**: 고정 크기 플랫폼 스레드 풀(오케스트레이터 제안). 병렬도가 한 자릿수이고 DB 풀(10)과 FCM SDK 실행기(100)에 묶이므로 가상 스레드로 얻을 이점이 없습니다. 가상 스레드였다면 상한용 세마포어가 어차피 필요합니다.

## 설계 (오케스트레이터 제안, 승인 대상)
1. **Properties**: `DailyQuestionOpenedNotificationProperties`에 `parallelism`을 추가합니다. 1 미만이면 기본값 1을 씁니다. `application.yaml`에 `parallelism: ${DAILY_QUESTION_OPENED_NOTIFICATION_PARALLELISM:}`를 추가합니다(비어 있으면 0 → 1).
2. **전용 executor**: `AsyncConfig`에 `dailyQuestionOpenedNotificationExecutor` 빈을 추가합니다. `ThreadPoolTaskExecutor`, core = max = `parallelism`, 큐 용량 = `parallelism`, 스레드 이름 접두사 `daily-question-notification-`, `waitForTasksToCompleteOnShutdown=true`, `awaitTerminationSeconds=20`. 기존 `notificationExecutor`(리스너 5곳)는 건드리지 않습니다.
3. **배치**:
   - 생성자에 `@Qualifier`로 위 executor를 주입합니다(`lombok.config`가 없어 `@RequiredArgsConstructor`가 필드의 `@Qualifier`를 복사하지 않으므로 생성자를 직접 씁니다).
   - 배치 스레드: 키셋 페이지 조회 → `Semaphore(parallelism)` 획득(`acquireUninterruptibly`) → 작업 제출. 작업은 끝날 때 `finally`에서 세마포어를 놓습니다. 그래서 진행 중인 청크는 최대 `parallelism`개이고, 키셋 조회는 앞 청크 처리와 겹쳐 진행됩니다.
   - 작업(청크 하나): 지금의 토큰 조회, 토큰 조회 실패 처리, 묶음 만들기·`sendBundle`을 그대로 옮깁니다. 청크 안의 묶음 구성과 순서는 바뀌지 않습니다.
   - success/failure 집계는 `LongAdder`(또는 `AtomicLong`)로 바꿉니다.
   - 완료 대기: 제출한 작업의 `CompletableFuture`를 모아 마지막에 모두 끝날 때까지 기다립니다. 메서드는 지금처럼 모든 청크가 끝난 뒤 반환합니다(Runner·측정 스크립트가 여기에 의존).
   - 페이지 조회 실패·제출 거부(`TaskRejectedException`): 제출을 멈추고, 제출한 작업을 모두 기다린 뒤 원래 예외를 다시 던집니다.
   - 작업에서 빠져나온 예외(`Error` 등, 작업 안의 `catch (Exception)`에 안 걸리는 것): 모든 작업을 기다린 뒤 처음 것의 원래 예외(CompletionException을 벗긴 것)를 다시 던집니다. 새 예외 객체는 만들지 않습니다(ArchUnit C9).
   - 로그: 토큰 조회 실패·묶음 실패 로그에 지금처럼 `afterMemberId`/회원 id가 들어가 있어 스레드가 섞여도 청크를 구분할 수 있습니다. started 로그에 `parallelism`을 추가합니다.
4. **지표**:
   - 새 타이머 `notification.batch.member.page.duration{type}`: 키셋 페이지 조회 1회(배치 스레드).
   - `notification.batch.recipient.query.duration`: 의미를 "키셋 + 토큰 조회"에서 **"토큰 IN 조회"만**으로 바꿉니다(작업 스레드). 두 조회가 다른 스레드에서 돌아 하나로 잴 수 없기 때문입니다.
   - `notification.batch.send.duration`: 청크 하나의 발송 루프(의미 같음, 작업 스레드).
   - 병렬일 때 작업 스레드 타이머의 sum은 벽시계 시간을 넘을 수 있습니다. 결과 문서와 README 11-4에 적습니다.

## 의도된 동작 변경
| 경우 | 이전 | 이후 |
|---|---|---|
| 정상(병렬도 1, 운영 기본) | 배치 스레드 하나가 페이지 조회 → 토큰 조회 → 발송을 차례로 | 페이지 조회는 배치 스레드, 토큰 조회+발송은 executor 스레드 1개. 다음 페이지 조회가 앞 청크 처리와 겹침. 동시에 보내는 묶음은 여전히 1개 |
| 정상(병렬도 N) | 해당 없음 | 청크 최대 N개를 동시에 처리. 청크 사이 발송 순서는 정해지지 않음, 청크 안 묶음 순서는 같음 |
| 키셋 페이지 조회 실패 | 예외 전파, 앞 청크는 발송 완료 | 제출한 청크가 모두 끝난 뒤 같은 예외 전파 |
| 토큰 IN 조회 실패 | 그 청크 전원 failure, 다음 청크 계속 | 같음(작업 안) |
| 묶음 발송 예외 | 그 묶음 회원 전원 failure, 다음 묶음 계속 | 같음(작업 안) |
| 작업에서 `Error` 발생 | 배치 스레드에서 즉시 전파 | 다른 작업을 모두 기다린 뒤 같은 `Error` 전파. 그동안 새 청크는 계속 제출될 수 있음(페이지 조회가 끝날 때까지) |
| 작업 밖으로 빠져나온 `RuntimeException` (verifier 지적으로 추가) | 배치 스레드에서 즉시 전파 | 다른 작업을 모두 기다린 뒤 같은 예외 전파(`Error`와 같은 경로). 작업 안의 토큰 조회·묶음 발송은 `catch (Exception)`으로 감싸져 있어 실제로 빠져나오는 경우는 거의 없음 |
| executor 제출 거부(종료 중) | 해당 없음 | 제출 멈춤, 제출한 작업 대기 후 `TaskRejectedException` 전파 |
| 앱 종료 중 진행 청크 | 배치 스레드에서 계속(스케줄러 `awaitTermination` 기본 false) | executor가 진행 중 작업을 최대 20초 기다림 |
| 지표 | `recipient.query.duration` = 키셋+토큰 | `recipient.query.duration` = 토큰만, `member.page.duration` 새로 추가 |

트랜잭션 경계는 바꾸지 않습니다. 조회는 리포지토리 기본 readOnly 트랜잭션, 발송은 `NOT_SUPPORTED`, 토큰 삭제는 `deleteDeviceTokens`의 트랜잭션 그대로이고, 실행 스레드만 바뀝니다. 커넥션은 동시에 최대 `parallelism`(작업) + 1(키셋)개까지 잡을 수 있습니다(근거: 2026-12-01 researcher 보고, `DailyQuestionOpenedNotificationBatchService.java`, `NotificationService.java:102-116`, `NotificationPersistService.java:53-56`).

## 범위: 건드려도 되는 파일
- `src/main/java/kusitms/spin/tikitak/service/notification/DailyQuestionOpenedNotificationBatchService.java`
- `src/main/java/kusitms/spin/tikitak/global/config/DailyQuestionOpenedNotificationProperties.java`, `AsyncConfig.java`
- `src/main/resources/application.yaml` (`parallelism` 한 줄)
- 테스트: `DailyQuestionOpenedNotificationBatchServiceTest`, `DailyQuestionOpenedNotificationPropertiesTest`, (필요하면) `LoadTestConfigTest`, `AsyncConfig` 테스트 새로 추가 가능
- 측정·문서: `loadtest/scripts/run-batch-measure.sh`(`--parallelism` 인자, 요약에 병렬도·`member_page_duration`), `loadtest/.env.example`, `loadtest/README.md`(11-2 100만 행, 11-3 인자, 11-4 지표 의미), 새 결과 `loadtest/results/2026-12-01-question-notification-parallel.md` + `raw/`, 새 결정 기록 `docs/decisions/2026-12-01-question-notification-parallel-chunks.md` + `docs/decisions/README.md` 색인 한 줄, 이 계약
- `loadtest/sql/00_common.sql`: 100만 시드가 실제로 실패할 때만, 고치기 전에 멈추고 보고

## 완료 조건
- [x] `./gradlew test` 통과, `./gradlew spotlessCheck` 통과
- [x] 기존 배치 테스트는 동기 executor(`Runnable::run`)를 주입해 순서 단언(`InOrder`, `verifyNoMoreInteractions`)이 그대로 통과한다. 지표 이름 변경에 따른 수정만 허용.
- [x] 새 테스트(실제 스레드 2개 이상 executor):
  - (a) 청크 여러 개를 모두 처리하고 success/failure 합이 회원 수와 같다
  - (b) 동시에 실행되는 작업 수가 `parallelism`을 넘지 않는다(작업 안에서 동시 실행 수 최댓값 기록)
  - (c) 키셋 k번째 조회가 실패하면 이미 제출한 청크의 `sendPushOnly`가 모두 끝난 뒤 같은 예외 객체가 전파되고, k번째 이후 페이지는 조회하지 않는다(`never()` 또는 호출 횟수 고정)
  - (d) 작업에서 `Error`가 나면 다른 작업이 끝난 뒤 같은 `Error` 객체가 전파된다
- [x] Properties 테스트: `parallelism` 미설정·0·음수면 1, 설정값 바인딩(`propertiesRunner` 경로, lessons :34). 실제 배치 빈을 만드는 `schedulingRunner`가 새 executor 빈과 함께 뜬다.
- [x] executor 빈 테스트: core·max·큐 용량이 `parallelism`과 같고, `notificationExecutor` 설정은 그대로다.
- [x] 측정: 결정 사항의 회차를 모두 잽니다. 결과 문서에 집계값마다 원시 파일·구간·표본 수를 적습니다(lessons :55). 100만 시드 시간과 디스크 사용량을 기록합니다.
- [x] 목표 (1) 판정: 100만 0ms `elapsedMs` ≤ 60,000ms면 달성, 아니면 미달과 함께 `member.page.duration` sum ÷ `elapsedMs`로 키셋이 하한인지 판단해 적습니다.
- [x] 기여도: 같은 100만 시드에서 #239 코드와 이번 코드(최적 병렬도)의 `elapsedMs` 비교를 결과 문서에 적습니다.

## 커밋 구성
1. 코드와 테스트: Properties `parallelism`, 전용 executor 빈, 배치 병렬화·지표, yaml 한 줄, 테스트
2. 측정과 문서: 스크립트 인자·요약, `.env.example`, README, 결과 문서, 결정 기록, 계약 갱신

## 하지 말 것
- 토큰 버킷·속도 조절·재시도·재개·중복 방지(#241), 발송 시각 변경(#242)
- id 범위 분할 병렬 키셋(구조 B)
- 운영 기본 병렬도를 1보다 크게 설정
- `notificationExecutor`, `NotificationEventListener`, `NotificationService`, `PushSender` 계열 변경
- 청크 안 묶음 규칙, 키셋 쿼리, 토큰 삭제 쿼리 변경, 마이그레이션 추가
- 전역 가상 스레드(`spring.threads.virtual`) 설정
- 사람 승인 없이 커밋·푸시

## 구현 중 결정 (2026-12-01, 커밋 1)
- **`parallelism` 타입 `Integer`**: 설계 1번의 "비어 있으면 0 → 1"은 틀린 전제였습니다. `${ENV:}`의 빈 값은 null로 바인딩되고 `int`에는 null을 넣을 수 없어 `ConfigurationPropertiesBindException`으로 기동이 실패합니다(implementer 실험). 그래서 `Integer`로 두고, null이거나 1 미만이면 1을 씁니다. yaml 줄은 계약 그대로입니다. main `application.yaml`을 env 없이 읽는 바인딩 테스트를 추가했습니다(`src/test/resources/application.yaml`이 main yaml을 가려 `TikitakApplicationTests`로는 잡히지 않음).
- **작업 예외 전달**: future에서 꺼내지 않고 작업이 `RuntimeException | Error` 중 처음 것을 `AtomicReference`에 기록합니다. 배치 스레드는 모든 작업을 기다린 뒤 그 객체를 그대로 던집니다(새 예외 객체 없음, C9 통과). 페이지 조회 실패와 작업 예외가 함께 나면 페이지 조회 예외가 전파됩니다.

## 측정 결과 (2026-12-01, 커밋 2)
결과 문서: `loadtest/results/2026-12-01-question-notification-parallel.md`. 모두 1회 측정이고, 외부 부하 판정은 아홉 회차 모두 POSSIBLE(앱 Java를 빼는 근사 보정 뒤 기준 아래)입니다.
- **목표 (1) 달성**: 100만 0ms `elapsedMs` 병렬도 1 27,434ms, 4 24,942ms, 8 25,079ms(모두 ≤ 60,000ms).
- **다만 #239 코드(`23fa77b`)도 같은 100만 시드에서 36,485ms로 이미 60초 안이었습니다.** 계약을 쓸 때 근거로 삼은 100만 값은 10만 실측의 선형 추정(#238 결과 10-8 약 82.4초)이었습니다. 같은 코드 실측과 비교할 수 있는 #239 코드는 같은 방법의 추정 약 76.0초가 실측의 2.08배였습니다(#238 코드는 100만 실측이 없어 비교 불가. 결과 문서 5절, 원인은 10만 회차의 고정비로 보는 가설).
- **기여도**: 같은 100만 시드에서 #239 36,485 → #240 병렬도 4 24,942ms(1.46배). 병렬도 1만으로 27,434ms(1.33배).
- **10만 0ms**: 병렬도 1/2/4/8 = 6,478 / 5,278 / 4,986 / 4,688ms. **10만 50ms 병렬도 8**: 5,474ms(#239 결과 22,456ms, 다른 날 비교 4.10배).
- **하한**: 100만 병렬도 4·8에서 `member_page` sum ÷ `elapsedMs`가 81.8%·81.5%, 배치 타이머 시작~started 로그 간격(count 쿼리 pgss 3.6~4.0초 포함)을 더하면 98.8%·99.6%로 키셋 순차 조회가 하한입니다(병렬도 4 → 8 개선 없음). 목표를 이미 채워 구조 B는 후속 이슈로 내지 않습니다(결정 기록).
- **100만 시드**: `00_common.sql` 3분 7초, `40_bulk_notification.sql` 1분 12초, 재시드 전체 약 5분 13초, DB 752MB, `pgdata` 볼륨 2.154GB. 받는 사람 1,002,945명, 토큰 1,053,803개.
- 계약 밖 사실: 첫 10만 병렬도 1 회차(01:58)는 PC 메모리 부족으로 측정 명령이 중단돼 결과로 쓰지 않고 09:15부터 다시 쟀습니다(결과 문서 1절).

## 남은 리스크
- 배치는 여전히 스케줄러 스레드(풀 1)를 끝날 때까지 잡아, 그동안 다른 `@Scheduled` 6개가 밀립니다(지금과 같음).
- 병렬도를 올리면 배치가 API와 같은 Hikari 풀(운영 기본 10, 확인 안 함)을 최대 `parallelism`+1개까지 씁니다. 운영 값을 정할 때(#241) 풀 크기와 함께 봐야 합니다.
- `Error`가 나도 페이지 조회가 끝날 때까지 제출이 이어질 수 있습니다(작업 실패를 배치 스레드가 바로 알지 못함).
- (2026-12-01 critic 지적) 완료 대기는 전용 executor의 `waitForTasksToCompleteOnShutdown=true`에 기댑니다. 끄면 종료 시 `shutdownNow`가 큐의 청크를 버려 배치가 완료 대기에서 멈출 수 있습니다. `AsyncConfigTest`가 이 설정을 고정합니다. 같은 critic의 "`Error` 시 `send.duration` 미기록"은 #239 코드와 같은 동작이라 반영하지 않았습니다.
- 100만 시드: `team_id` ≥ 100000이면 팀 이름이 잘려 겹칩니다(unique 없음). **(2026-12-01 측정으로 일부 해소)** 배치 측정에는 영향이 없었습니다(재시드 무결성 0, 배치 쿼리가 팀 이름을 쓰지 않음, 받는 사람 수 일치). 겹친 행 수와 다른 측정에서의 영향은 미확인입니다. 시드 시간·디스크는 위 "측정 결과"에 기록했습니다.
- 청크 조회 시간의 대부분이 DB 밖이었고 원인은 미확인입니다(`2026-11-29-daily-question-push-only.md:452`). 키셋만 순차라 그 몫이 하한이 될 수 있습니다. **(2026-12-01 측정으로 확인)** 100만 병렬도 4 이상에서 키셋 순차 조회가 하한이 됐습니다(위 "측정 결과"). DB 밖 시간의 원인은 여전히 미확인입니다.
- 측정은 이 PC·로컬 Docker Postgres 기준입니다. 운영 DB에서 100만 count 쿼리(로컬 약 3.6~4.0초)와 키셋 1,003회 시간은 미확인입니다.

## 참고
- 조사: 2026-12-01 researcher 보고(발송 흐름, 공유 상태 표, 실패 경로 표, 측정 수치)
- 결정 기록: `2026-11-30-push-bundle-send.md`, `2026-11-29-daily-question-push-only.md`, `2026-11-05-external-call-outside-transaction.md`, `2026-11-02-archunit-explicit-exceptions.md`
- 이전 결과: `loadtest/results/2026-11-30-push-bundle-send.md`(10만 0ms 7,599ms, 청크 조회 86.9%), 베이스라인 `2026-11-25-bulk-notification-baseline.md` 8절 후보 6·7
- lessons-log: :33(`never()`로 분기 고정), :34(Properties 바인딩 경로 테스트), :53(목록 `eq` 비교), :55(측정 집계값 출처), :57(시드 FK 트리거), :60(계약 변경 시 기존 문서 grep), :62(측정 스크립트 working_dir 확인)
