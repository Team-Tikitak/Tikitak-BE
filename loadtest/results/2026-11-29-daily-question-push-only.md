# 오늘의 질문 도착 알림 푸시 전용·청크 조회 (#238) — 2026-11-29

#238(상위 #235 ①) 커밋 1(`1bcf5ea`)을 베이스라인(`2026-11-25-bulk-notification-baseline.md`, 이하 "베이스라인")과 같은 조건으로 측정했다. 조건은 로컬 Docker Postgres, 가짜 발송기(`LoadTestPushSender`) 지연 0ms, 받는 사람 1만·10만이다. 100만은 실측하지 않고 추정했다.
계약: `docs/contracts/2026-11-29-daily-question-push-only.md`. 결정 기록: `docs/decisions/2026-11-29-daily-question-push-only.md`. 절차: `loadtest/README.md` 11절.

원시 파일은 `loadtest/results/raw/`에 있다(커밋하지 않는다). 표기는 베이스라인과 같다. 원시 파일에서 다시 계산한 값은 "계산", 근거 있는 짐작은 "추정"(계산식 포함), 확인하지 않은 원인 설명은 "가설", 원시 파일 없이 콘솔에서 본 값은 "콘솔 확인, 원시 파일 없음"으로 표시했다.

**두 회차 모두 외부 부하 샘플러가 `CONTAMINATION: POSSIBLE`을 냈다**(1절 "다른 부하"). 재측정 여부는 따로 정한다. 아래 수치는 이 상태 그대로의 1회 측정값이다.

## 요약

| | 1만 | 10만 | 100만 (**추정**) |
|---|---|---|---|
| 받는 사람 | 10,024명 | 100,243명 | 1,000,000명 |
| 전체 소요(`elapsedMs`) | 2.479초 | 8.904초 | 선형 약 88.8초. 키셋 쿼리 증가분을 보정하면 약 240초(6절) |
| 초당 처리 | 4,043.6명 | 11,258.2명 | 선형이면 10만과 같음 |
| 회원당 시간 | 0.2473ms | 0.0888ms | 선형 0.0888ms |
| 베이스라인 대비 | 55.7배 (138.127초 → 2.479초) | **144.5배** (1,287.027초 → 8.904초) | |

- 출처: 1만 `20261129-164000-batch-push-only-10k-0ms-summary.txt`, 10만 `20261129-163509-batch-push-only-100k-0ms-summary.txt`의 배치 종료 로그 `recipientCount`·`elapsedMs`.
  - 초당 처리 = `recipientCount ÷ elapsedMs`(요약 파일의 `recipients_per_sec`와 같다).
  - 회원당 시간 = `elapsedMs ÷ recipientCount`.
  - 배수 = 베이스라인 `elapsedMs` ÷ 이번 `elapsedMs`(계산).
- **이 단계(#235 ①)의 기여도**: 10만 기준 144.5배(초당 77.9명 → 11,258.2명)다. 목표 (1) 초당 약 16,667명의 67.5%(계산: 11,258.2 ÷ 16,667)다. 목표 달성 판정은 #240에서 한다.
- **남은 병목**: 10만 `elapsedMs`의 73.9%가 청크 조회(`recipient_query_duration_seconds_sum` 6.583초)다. 그중 키셋 회원 페이지 쿼리는 페이지가 뒤로 갈수록 느려진다. `team_member` 인덱스를 처음부터 다시 읽기 때문이다(5절 EXPLAIN). 100만에서는 선형보다 크게 늘 것으로 추정한다(6절).
- 측정 뒤 `select count(*) from notification where type='DAILY_QUESTION_OPENED'`는 두 회차 모두 0이었다(3절).

## 1. 환경과 조건

베이스라인 1절과 같은 PC, 같은 compose 설정이다. 다른 점만 적는다.

| 항목 | 값 | 근거 |
|---|---|---|
| 작업 폴더 | `refactor-100-1`, 프로젝트 `tikitak-loadtest-push`, Postgres 55433, 앱 **9182**·actuator **9183** | `-summary.txt`의 `project`, `.env`. 베이스라인은 8082·8083이었다. 바꾼 이유는 아래 "실패한 회차" |
| JVM | Java HotSpot 22.0.2+9-70, 힙 옵션 없음 | `-app.log`(`using Java 22.0.2`), `-prometheus.txt`(`jvm_info`). 베이스라인과 같다 |
| 앱 | `build/libs/tikitak-0.0.1-SNAPSHOT.jar`(2026-11-29 16:29:36 빌드), 프로필 `dev,loadtest` | jar 수정 시각, `-app.log`(`The following 2 profiles are active: "dev", "loadtest"`) |
| 측정 당시 코드 | `git_head=1bcf5ea`, src 미커밋 변경 없음 | `-summary.txt` |
| Hikari 풀 | 최대 10 | `-summary.txt` `hikari_maximum_pool_size=10` |
| 가짜 발송기 | 지연 0ms, 실패율 0, 무효 토큰 0, seed 0 | `-summary.txt` [조건], `-app.log`(`Load test push sender enabled. delayMs=0, ...`) |
| 청크 크기 | 1000(기본값. `.env`·스크립트가 덮어쓰지 않음) | `DailyQuestionOpenedNotificationProperties` 기본값. 10만 회원 페이지 calls 101 = 1000명 100개 + 243명 1개(계산)로 맞는다 |
| Flyway | V1~V26 | 10만: 측정 전 `flyway_schema_history` 최신(installed_rank 기준) version 26(오케스트레이터 확인. 원시 근거: 실패 회차 `20261129-163024-batch-push-only-100k-0ms-app.log:46` `now at version v26`). 1만: `20261129-163756-reseed-10k.log`(`Successfully applied 26 migrations`, `26\|t`) |

### 측정 방법

`run-batch-measure.sh`가 한 회차를 묶는 방식은 베이스라인과 같다(README 11-3). 이번에는 그 바깥을 래퍼(scratchpad의 `run-one.sh`, 저장소 밖)로 감쌌다. 래퍼는 `measure-lock.sh` 안에서 다음 순서로 실행한다.

1. 외부 부하 샘플러 `external-load-sampler.sh start`
2. `run-batch-measure.sh --delay-ms 0 --label <label>`
3. 샘플러 `stop`
4. `notification` 타입별 count를 psql로 원시 파일에 남김

| 회차 | 실행 명령 | RUN_ID | 외부 부하 접두사 |
|---|---|---|---|
| 10만 | `bash loadtest/scripts/measure-lock.sh bash run-one.sh push-only-100k-0ms` | `20261129-163509` | `20261129-163445-ext-push-only-100k-0ms` |
| 1만 | `bash loadtest/scripts/measure-lock.sh bash run-one.sh push-only-10k-0ms` | `20261129-164000` | `20261129-163936-ext-push-only-10k-0ms` |

명령 줄은 원시 파일에 남지 않는다(콘솔 확인, 원시 파일 없음). 측정 순서는 베이스라인과 반대(10만 → 1만)다. 10만 DB가 이미 준비돼 있었기 때문이다.

**매 회차 새 JVM이다.** 베이스라인과 같다. 배치가 몇 초 만에 끝나므로 JIT 웜업 몫이 베이스라인보다 훨씬 크게 섞인다(4절).

### 실패한 회차 (결과로 쓰지 않음)

`20261129-163024-batch-push-only-100k-0ms-*`와 `20261129-163004-ext-push-only-100k-0ms-*`는 **포트 예약으로 실패한 회차이고, 결과로 쓰지 않는다.**
- 앱 로그 `Web server failed to start. Port 8082 was already in use.`(`-app.log:88`), `-summary.txt`의 `result=app-failed`.
- 원인: 2026-11-29 Windows TCP 제외 범위에 8036~8135와 8136~8235가 있었다(`netsh interface ipv4 show excludedportrange protocol=tcp`, 콘솔 확인, 원시 파일 없음). 같은 시각 8082를 LISTEN하는 프로세스는 없었다(`netstat`, 콘솔 확인).
- 그 뒤 오케스트레이터가 `.env`를 9182·9183으로 바꾸고 Prometheus를 다시 만들었다.
- 이 회차의 앱이 포트 바인딩 전에 Flyway V26을 적용했다(`-app.log`, `Successfully applied 1 migration ... now at version v26`).
- 같은 회차의 40번 SQL이 토큰·알림을 다시 시드했다. 정상 10만 회차도 시작할 때 40번을 다시 실행하므로 결과에는 영향이 없다.
- 이 회차의 count 파일 `20261129-163149-notification-count-push-only-100k-0ms.txt`(0건)는 배치가 돌지 않은 상태의 값이라 근거로 쓰지 않는다.

### 구간 (KST)

| 회차 | 시드(40번) 시작 | 앱 기동 | `Started TikitakApplication` | 배치 시작(계산) | 배치 종료 |
|---|---|---|---|---|---|
| 10만 | 16:35:09 | 16:35:19 | 16:36:09.060 (46.574초) | 16:36:09.637 | 16:36:18.541 |
| 1만 | 16:40:00 | 16:40:05 | 16:40:54.469 (45.64초) | 16:40:54.900 | 16:40:57.379 |

- 배치 시작 = 종료 로그 시각 − `elapsedMs`(계산). 10만은 Runner 시작 로그(16:36:09.578)와 맞는다.
- `batch started` 로그(10만 16:36:10.584, 1만 16:40:55.521)는 배치 시작보다 늦다(10만 0.947초, 1만 0.621초, 계산). 시작 로그가 count 쿼리 뒤에 찍히기 때문이다(4절).
- 출처: `-summary.txt`(`app_launched_at`, `app_started`, `started_log`, `completed_log`), `-app.log`.
- 앱 기동 시간은 베이스라인(30.0초, 31.565초)보다 약 15초 길다. 외부 부하 때문으로 본다(**가설**, 아래).

### 다른 부하

- **다른 작업 폴더 환경은 멈춰 있었다.** 두 회차의 `-docker-ps.txt`에는 `tikitak-loadtest-push-*` 4개만 있고, `other_containers`는 비어 있다. 외부 부하 요약의 "다른 컨테이너"도 시작·끝 모두 "없음", CPU 합계 평균 0.0%다.
- **측정 잠금**: 두 회차, 1만 재시드, EXPLAIN 모두 `measure-lock.sh` 안에서 했다. 잠금 시각은 콘솔에만 있다(콘솔 확인, 원시 파일 없음).
  - 10만: 16:34:45~16:36:47
  - EXPLAIN: 16:37:25~16:37:27
  - 재시드: 16:37:56~16:39:17
  - 1만: 16:39:36~16:41:27
- **외부 부하 샘플러 판정은 두 회차 모두 `CONTAMINATION: POSSIBLE`이다.**

| | 10만 | 1만 | 출처 |
|---|---|---|---|
| 샘플러 구간 | 16:34:47~16:36:39, 호스트 샘플 45개 | 16:39:39~16:41:20, 40개 | `-contamination.txt` |
| 외부 프로세스 평균 / 최대 / 4.0 이상 샘플 | 4.55 / 6.78 / 29개 | 4.48 / 6.81 / 24개 | 〃 |
| 주요 프로세스 | `java` 평균 1.84, `asdsvc` 1.37, `svchost` 0.53 | `java` 1.89, `asdsvc` 1.31, `svchost` 0.49 | 〃 |
| 호스트 여유 메모리 (시작 → 끝) | 2,421 → 2,541MB / 16,199MB | 2,781 → 2,807MB | 〃 |
| 측정 앱 Java를 뺀 외부 평균 / 최대 / 4.0 이상 | 2.72 / 3.71 / 0개 (45샘플) | 2.60 / 3.42 / 0개 (40샘플) | 계산, 아래 |
| 그중 배치 구간 샘플 | 5개(16:36:10~16:36:18) 평균 2.53 | 2개(16:40:56~16:40:57) 평균 2.63 | 계산 |

- **판정의 상당 부분은 측정 앱 자신이다.** 샘플러는 앱 PID를 시작 시점과 30초마다 찾는다(`external-load-sampler.ps1` `Get-AppPid`). 두 회차 모두 `app_pid`가 끝까지 0이라 측정 앱을 빼지 못했다(`-contamination.txt` "PID 시작 0, 끝 0", `-load-host.csv`의 `app_pid` 열 전부 0).
  - `top_external`의 `java(35820)`·`java(37028)`가 각 회차 앱 PID다(`-app.log` `with PID 35820`, 회차 앱 로그의 PID 37028).
- 위 표의 "측정 앱 Java를 뺀 값"은 각 샘플의 `external_cpu`에서 `top_external`(상위 5개) 안의 그 PID 값만 뺀 **근사**다(계산). 앱이 상위 5개 밖이었던 샘플은 빼지 못했다.
- 뺀 뒤에도 평균이 기준 2.5를 조금 넘는다. 주된 몫은 `asdsvc`(평균 1.3~1.4, 백신 서비스로 추정)와 `svchost`다. 호스트 여유 메모리는 약 2.4~2.8GB였다.
- **같은 앱의 다른 `@Scheduled` 배치**: 30분 주기 `ObjectDeleteOutboxRetryBatchService`(`0 */30 * * * *`)는 16:30, 17:00에 돈다. 새벽 배치(04:00~04:45)도 있다. 두 배치 구간(16:36:09~16:36:19, 16:40:54~16:40:58)은 어느 쪽과도 겹치지 않는다(시각 비교). 두 회차 `-pgss.csv`에 `object_delete_outbox` 문장이 없다(grep 0건).
- `-app.log`의 `AsyncRequestNotUsableException` ERROR(10만 16:36:13~14에 3건, 1만 16:40:59에 3건)는 샘플러의 `curl --max-time 2`가 끊은 것이다. 베이스라인·README 11-4와 같은 현상이다. 배치 실행이 몇 초뿐이라 Hikari·JVM 샘플이 거의 없다(3절).

## 2. 시드

| 항목 | 1만 | 10만 | 출처 |
|---|---|---|---|
| `00_common.sql` `normal_teams` | 2,340 (기본 `seed=0.217`) | 23,340(으로 추정) | 1만: `20261129-163756-reseed-10k.log`. 10만: 오케스트레이터가 준비. 이 폴더에 시드 원시 파일 없음. team 23,343·회원 100,243이 베이스라인 10만과 같아 같은 값으로 추정 |
| `00_common.sql` 소요 | real 2.674초 | | `-reseed-10k.log` |
| team / member / team_member | 2,343 / 10,024 / 10,483 | 23,343(측정 전 psql, 콘솔 확인. ACTIVE 팀은 EXPLAIN count의 `Seq Scan on team` `rows=23343`) / 100,243 / ACTIVE 104,894 | 1만: `-reseed-10k.log` "건수". 10만 team_member: EXPLAIN count 쿼리의 `status = ACTIVE` Seq Scan `rows=104894`(`20261129-explain-keyset-100k.txt`. 전체 행 수는 세지 않음) |
| 40번 실행 (`seed_seconds`) | 2초 | 7초 | `-summary.txt` |
| 토큰 | 10,548 | 105,323 | `-seed.log` "건수" |
| 토큰 0 / 1 / 2개 회원 | 1,006 / 7,488 / 1,530 | 10,061 / 75,041 / 15,141 | `-seed.log` 분포 |
| ANDROID / IOS | 6,423 / 4,125 | 63,216 / 42,107 | `-seed.log` 플랫폼 |
| 무결성 | 0 / 0 / 0, 최대 길이 16 | 0 / 0 / 0, 최대 길이 17 | `-seed.log` |
| 받는 사람 예상(`recipients` / 토큰 있는 사람 / 그 토큰) | 10,024 / 9,018 / 10,548 | 100,243 / 90,182 / 105,323 | `-seed.log` 마지막 표 |

모든 값이 베이스라인 2절과 같다.

**1만 재시드 절차**(README 11-2, `20261129-163756-reseed-10k.log`):
1. 확인: `docker compose ls -a`에서 `tikitak-loadtest-push` 행의 CONFIG FILES가 `...\refactor-100-1\loadtest\docker-compose.yml`이고, `config` name이 `tikitak-loadtest-push`였다. 스크립트가 두 조건을 검사했다.
2. `down` → `docker volume rm tikitak-loadtest-push-pgdata`. 이 볼륨만 지웠다. 직후 `docker volume ls`에 `tikitak-loadtest-push-{grafana,prometheus}`와 다른 폴더 볼륨이 남아 있었다.
3. `up -d --wait`.
4. 앱 기동(Flyway 26개 적용) 후 종료.
5. `00_common.sql`(`normal_teams=2340`). 40번은 측정 스크립트가 실행했다.

## 3. 결과

| 항목 | 1만 | 10만 | 출처 / 계산 |
|---|---|---|---|
| 받는 사람(`recipientCount`) | 10,024 | 100,243 | `-summary.txt` 배치 로그. 이번 코드에서는 **시작 시점 count 쿼리 값**이다(4절) |
| `successCount` / `failureCount` | 10,024 / 0 | 100,243 / 0 | 〃 |
| 가짜 발송기가 받은 토큰 | SUCCESS 10,548, FAILED 0, INVALID 0 | SUCCESS 105,323, FAILED 0, INVALID 0 | `-summary.txt` Prometheus. 시드의 `recipient_tokens`와 같다 |
| 전체 소요(`elapsedMs`) | 2,479ms | 8,904ms | 배치 종료 로그. `notification_batch_duration_seconds_sum` 2.47988 / 8.90433초와 같다 |
| 청크 조회(`recipient_query_duration_seconds_sum`) | 1.435초 (57.9%), `_count` 11, `_max` 0.464초 | 6.583초 (73.9%), `_count` 101, `_max` 0.466초 | `-summary.txt`, `-prometheus.txt`. 비율은 `elapsedMs` 대비(계산) |
| 발송(`send_duration_seconds_sum`) | 0.405초 (16.3%), `_count` 11, `_max` 0.110초 | 1.361초 (15.3%), `_count` 101, `_max` 0.135초 | 〃 |
| 나머지(count 쿼리 + 루프·메트릭) | 0.639초 (25.8%) | 0.960초 (10.8%) | 계산: `elapsedMs` − 위 두 합 |
| 초당 처리 | 4,043.6명 | 11,258.2명 | 계산(`recipients_per_sec`와 같다) |
| 회원당 시간 | 0.2473ms | 0.0888ms | 계산 |
| 커넥션 점유 합계 / 횟수 | 0.583초 / 24회 | 3.746초 / 204회 | `-prometheus.txt` `hikaricp_connections_usage_seconds_sum`/`_count`(앱 기동부터 누적). 10만 204 = 회원 페이지 101 + 토큰 101 + count 1 + 1(무엇인지 미확인). 1만 24 = 11 + 11 + 1 + 1 |
| 커넥션 획득 대기 합계 | 0.0064초 | 0.0080초 | `hikaricp_connections_acquire_seconds_sum` |
| Hikari active 최대 / pending 최대 | 배치 구간 안 값 있는 샘플 0개 | 1 / 0 (값 있는 샘플 6개, 16:36:13~16:36:18) | `-hikari.csv`. 1만은 구간 안 샘플(16:40:57)이 비어 있다 |
| JVM `process_cpu_usage` | 배치 구간 샘플 0개 | 0.1347 = 논리 CPU 1.08개 (샘플 1개, 16:36:18) | `-jvm.csv`(5초 간격) |
| 측정 앱 CPU(호스트 샘플러, 근사) | `java(37028)` 평균 3.78개 (배치 구간 2샘플) | `java(35820)` 평균 3.07개 (배치 구간 5샘플) | `-load-host.csv`의 `top_external`(계산). JIT 컴파일 스레드·GC를 포함한 프로세스 전체 값이다 |
| 힙 사용 | (샘플 없음) | 112.8MiB (16:36:18 1샘플) | `-jvm.csv` |
| GC(앱 기동부터 누적) | minor 2회, 0.039초 | minor 8회, 0.110초 | `-prometheus.txt` `jvm_gc_pause_seconds` |
| 측정 뒤 `DAILY_QUESTION_OPENED` 행 | **0** | **0** | `20261129-164125-notification-count-push-only-10k-0ms.txt`(16:41:25), `20261129-163645-notification-count-push-only-100k-0ms.txt`(16:36:45). 두 파일 모두 타입별 집계가 0행으로, `notification` 테이블이 비어 있다 |

샘플은 순간값이다. 배치가 몇 초뿐이라 Hikari(1초)·JVM(5초) 샘플은 대표값이 되지 못한다. 자원 사용은 Prometheus 누적값과 호스트 샘플러 근사값으로만 본다.

### `pg_stat_statements`

reset부터 덤프까지(앱 기동 쿼리 포함)의 값이다.
- 10만 `20261129-163509-batch-push-only-100k-0ms-pgss.txt`: 문장 24개, calls 243, 합계 2,176.7ms, `shared_blks_read` 890
- 1만 `20261129-164000-batch-push-only-10k-0ms-pgss.txt`: 문장 24개, calls 63, 합계 100.5ms, `shared_blks_read` 0

| 쿼리 | 1만 calls / 합계 / 평균 (최대) | 10만 calls / 합계 / 평균 (최대) | 누가 보내나 |
|---|---|---|---|
| 키셋 회원 페이지 `select distinct m1_0.id ... and m1_0.id>$4 order by m1_0.id fetch first $5 rows only` | 11 / 59.5ms / 5.409ms (8.7) | 101 / 1,693.6ms / 16.769ms (35.6), blks_read 890 | 앱(청크마다 1회) |
| count `select count(distinct m1_0.id) ...` | 1 / 13.8ms | 1 / 259.4ms | 앱(배치 시작 1회) |
| 토큰 IN 조회 `select mdt1_0.id,mdt1_0.member_id,mdt1_0.fcm_token ... in ($1,...)` (1000개) | 10 / 23.0ms / 2.302ms, rows 10,523 | 100 / 218.2ms / 2.182ms, rows 105,055 | 앱(청크마다 1회) |
| 〃 마지막 청크(IN 개수가 달라 문장이 따로 잡힘) | 1 / 0.1ms, rows 25 (24명) | 1 / 1.0ms, rows 268 (243명) | 〃 |
| `BEGIN` / `COMMIT` | 2 / 1 | 2 / 1 | 기동 쿼리로 보인다. 청크 조회마다 `BEGIN`이 잡히지 않은 이유는 미확인 |

- `insert into notification`, `select ... from member where id=$1`(회원 재조회), 회원 단건 토큰 조회, FK 검사(`FOR KEY SHARE`)는 두 회차 모두 없다.
  - 베이스라인에서는 회원 수만큼 있었다. 10만 기준 INSERT 100,243회 20,754.0ms, 재조회 8,342.2ms, 토큰 6,751.3ms, FK 5,670.5ms였다.
- 토큰 rows 합계 10,523 + 25 = 10,548, 105,055 + 268 = 105,323으로 시드 토큰 수와 같다(계산).
- **배치 문장 DB 시간**: 1만 59.5 + 13.8 + 23.0 + 0.1 = 96.4ms(`elapsedMs`의 3.9%), 10만 1,693.6 + 259.4 + 218.2 + 1.0 = 2,172.2ms(24.4%)(계산). 베이스라인 10만은 앱 문장 36,000.0ms였다.
- **회원당 쿼리 수**: 10만 (101 + 1 + 101) ÷ 100,243 = **0.00203**(약 494명당 1문장), 1만 (11 + 1 + 11) ÷ 10,024 = 0.00229(계산). 베이스라인은 회원당 앱 문장 3개 + `BEGIN` 1개였다.
- 10만의 `shared_blks_read` 890은 모두 키셋 쿼리 몫이다. DB 컨테이너 재기동 뒤 첫 실행이라 캐시가 일부 비어 있었던 것으로 본다(**가설**). 1만은 재시드 직후라 0이다.

## 4. 이번 코드에서 `elapsedMs`와 지표의 뜻 (베이스라인과 다른 점)

계약 "구현 중 결정"과 배치 서비스 코드(`DailyQuestionOpenedNotificationBatchService`) 기준이다.

- **`elapsedMs` = count 쿼리 + `recipient_query_duration_seconds_sum` + `send_duration_seconds_sum` + 루프·메트릭 오버헤드.**
  - count 쿼리는 `recipient.query.duration` 타이머 밖에서 실행된다. 그래서 `recipient_query_sum`에는 count 쿼리가 빠져 있다.
  - 3절의 "나머지"(10만 0.960초, 1만 0.639초)에 count 쿼리가 들어 있다. 10만은 시작 로그까지 0.947초였고, count의 DB 시간은 259.4ms였다.
  - README 11-4의 "`elapsedMs`(받는 사람 조회 + 발송 루프)" 설명과는 count 쿼리만큼 다르다(README는 이 작업에서 고치지 않는다).
- **`recipient.query.duration`·`send.duration`의 `_count`는 청크 수다.** 베이스라인에서는 실행당 1이었다. 조회 타이머는 대상 수가 청크 크기의 배수일 때 마지막 빈 페이지 조회 1회가 더해진다. 이번 두 회차는 배수가 아니어서(100,243, 10,024) 빈 페이지 조회가 없었다(pgss calls 101·11). `_sum`은 여전히 합계다.
- **`recipientCount`는 시작 시점 count 값이다.** 청크를 도는 동안 회원이 늘거나 줄어도 바뀌지 않는다. 이번에는 배치 중 회원 변화가 없어 `successCount`와 같다.
- **청크 조회 시간의 대부분은 DB 밖이다.** 10만 `recipient_query_sum` 6.583초 중 두 문장의 Postgres 실행 시간은 1,912.8ms(키셋 1,693.6 + 토큰 219.2, 계산)다. 나머지 약 4.67초는 앱↔DB 왕복, Hibernate 쿼리 처리, 결과 매핑, JIT 웜업이다(**추정**, 프로파일링하지 않음).
  - 커넥션 점유 합계가 3.746초(204회)라서, 이 중 약 2.8초 이상은 커넥션을 잡기 전후의 앱 처리다(추정: 6.583 − 3.746, 커넥션 점유에 count 몫이 섞임).
  - 첫 청크 조회가 `_max` 0.466초(10만)·0.464초(1만)로 가장 컸다(첫 호출의 쿼리 컴파일·JIT로 추정).
- **1만이 회원당 2.8배 느린 이유**: 1만은 배치가 2.5초뿐이라 고정 비용 몫이 크다. 고정 비용은 첫 쿼리 약 0.46초, count와 시작 처리 약 0.6초, JIT 웜업이다(**가설**). 근거는 `_max`와 "나머지" 값이다.

## 5. 키셋 쿼리 실행 계획

계약 "남은 리스크"의 "키셋 쿼리의 `distinct`·`order by m.id`·`limit` 실행 계획 미확인"을 확인했다. 10만 측정 직후 같은 10만 DB에서 `EXPLAIN (ANALYZE, BUFFERS)`를 한 번 했다. 원시 파일은 `20261129-explain-keyset-100k.txt`(16:37:27, 측정 잠금 안)다. 파라미터는 status 3개 모두 `'ACTIVE'`, size 1000이고, SQL은 pgss에 잡힌 Hibernate 문장 그대로다.

| afterMemberId | 계획 | 실행 시간 | `team_member` 인덱스에서 읽은 행 |
|---|---|---|---|
| 0 (첫 페이지) | Merge Join(`team_member` Index Only Scan `idx_team_member_member_status_team` + `member_pkey` Index Scan `id > 0`) + Unique + Limit | 4.020ms (버퍼 878) | 1,046 |
| 50000 (중간) | team_member·member Merge Join(첫 페이지와 달리 Nested Loop(Memoize team) 아래에 위치) | 16.470ms (버퍼 1,341) | **53,388** (그중 merge 결과 1,049) |
| 100000 (마지막 243명) | Nested Loop(`member_pkey` `id > 100000` → `team_member` Index Only Scan `member_id = m.id`) | 1.184ms | 255 |
| count | Seq Scan 3개 + Hash Join 2개 + Sort + Aggregate | 160.851ms | 104,894 (Seq Scan) |

- **중간 페이지가 느린 이유**: `m1_0.id > $4` 조건은 `member` 쪽 Index Cond에만 붙는다. `team_member` 쪽 Index Only Scan은 `Index Cond: (status = 'ACTIVE')`뿐이라 `member_id`의 처음부터 읽는다. afterMemberId 50000에서 1,049행을 만들려고 53,388행을 읽었다.
  - 그래서 페이지 하나의 비용이 페이지 위치에 비례해 커진다고 본다(**추정**: 두 점 4.0ms → 16.5ms와 읽은 행 수).
  - pgss 10만 평균 16.769ms, 최대 35.6ms(101회)는 "첫 페이지 약 4ms에서 마지막 쪽 약 35ms로 늘어난다"는 모양과 맞는다(평균 ≈ 최대의 절반).
- 마지막 페이지처럼 남은 행이 적으면 planner가 Nested Loop를 고른다. 중간 페이지는 행 수 추정(`rows=52541`)이 커서 Merge Join을 고른다.
- `distinct`는 Merge Join 결과를 정렬 순서 그대로 `Unique`로 걸러서 따로 정렬하지 않는다. `limit`은 위에서 끊는다. 정렬 비용 문제는 없다.
- count 쿼리는 전체를 해시 조인한다(10만 160.9ms, 측정 중 pgss 259.4ms). 대상 수에 선형으로 늘 것으로 본다(추정).
- 개선 방법은 이 계약 범위 밖이다. 예: 조건에 `tm.member.id > :afterMemberId`를 같이 넣어 `team_member` 인덱스 범위를 좁힌다(EXPLAIN으로 확인하지 않음, 후속 이슈 후보).

## 6. 선형성과 100만 추정

| | 1만 | 10만 | 비율 |
|---|---|---|---|
| 받는 사람 | 10,024 | 100,243 | 10.00배 |
| 전체 소요 | 2.479초 | 8.904초 | 3.59배 |
| 회원당 시간 | 0.2473ms | 0.0888ms | 0.359배 |
| 키셋 쿼리 DB 합계 | 59.5ms (11회, 평균 5.409) | 1,693.6ms (101회, 평균 16.769) | 28.5배 (회당 평균 3.1배) |
| 토큰 IN 조회 DB 합계 | 23.1ms | 219.2ms | 9.5배 |
| count 쿼리 | 13.8ms | 259.4ms | 18.8배 |

계산. 출처는 3절과 같다.

- 전체 소요는 회원 수에 비례하지 않았다(10배에 3.6배). 고정 비용(JIT 웜업, 첫 쿼리)이 1만에서 대부분이기 때문으로 본다(**가설**, 4절).
- **키셋 쿼리만 선형보다 빨리 늘었다.** 회원 10배에 28.5배다. 페이지 수(10배) × 페이지당 평균(3.1배)이며, 5절 EXPLAIN의 "뒤 페이지일수록 `team_member`를 더 읽는다"와 맞다.

**100만 추정 (0ms 조건, 모두 추정)**

- **선형(베이스라인과 같은 방식)**: 1,000,000 × 0.08882ms(10만 회원당 시간) = **약 88.8초**. 초당 약 11,258명이다.
- **키셋 보정**: 키셋 쿼리 비용이 페이지 위치에 비례한다고 보면(5절), 100만에서는 페이지 1,000개 × 평균 약 167.7ms(16.769ms × 10) ≈ 167.7초다. 선형 추정에 들어 있는 키셋 몫(1.6936초 × 10 = 16.9초)을 이것으로 바꾸면 88.8 − 16.9 + 167.7 ≈ **약 240초(4분)**다.
  - 이 보정은 100만에서도 planner가 같은 Merge Join을 고른다고 가정한다. DB CPU 2개·캐시 512MB 안에서의 변화도 보지 않았다.
- 어느 쪽이든 목표 (1)(1분 안, 초당 약 16,667명)에는 못 미친다. 판정은 #240에서 한다.
- 청크 단위로 읽으므로 받는 사람 ID 전체를 메모리에 올리지 않는다. 10만 힙은 112.8MiB(1샘플)였다.

## 7. 이 단계의 기여도 (#235 하위 단계 기록용)

| | 베이스라인(#215) | 이번(#238, ① 저장 안 함 + 청크 조회) | 배수 |
|---|---|---|---|
| 10만 `elapsedMs` | 1,287,027ms | 8,904ms | **144.5배** |
| 10만 초당 처리 | 77.9명 | 11,258.2명 | 144.5배 |
| 10만 회원당 시간 | 12.839ms | 0.0888ms | 144.5배(계산: 12.8391 ÷ 0.088824) |
| 1만 `elapsedMs` | 138,127ms | 2,479ms | 55.7배 |
| 10만 회원당 DB 문장 | 4 (앱 3 + `BEGIN`) | 0.00203 | |
| 10만 DB 실행 시간 | 42,039.4ms(pgss 전체) | 2,176.7ms(pgss 전체) | 19.3배 |

- 출처: 베이스라인 3절과 이 문서 3절. 배수는 계산이다.
- 두 측정 모두 같은 PC, 같은 compose, 같은 시드 값, 새 JVM 1회씩이다.
- 이번 회차는 외부 부하 판정이 POSSIBLE이다(1절). 베이스라인은 외부 부하 기록이 없다.
- 발송은 이번에도 회원 1명당 `PushSender.send` 1회다(묶음 발송은 #239). 0ms 조건이라 발송 몫(10만 1.361초)이 작다. 실제 FCM 지연이 붙으면 발송이 다시 지배할 것으로 본다(추정, 베이스라인 4절 50ms 추정 참고).

## 8. 남은 리스크·미확인

- **외부 부하 POSSIBLE.** 측정 앱 자신을 빼지 못한 것이 큰 몫이다. 빼고 근사해도 평균 2.6~2.7로 기준 2.5를 조금 넘는다(1절). 재측정 여부는 오케스트레이터가 정한다.
- **1회 측정이다.** 규모마다 1회씩만 쟀다.
- **키셋 쿼리가 페이지 위치에 비례해 느려진다(5절).** 100만 추정은 이 가정과 planner 선택에 따라 88.8초~약 240초로 벌어진다. 100만 실측은 하지 않았다.
- **청크 조회 시간 중 DB 밖 몫(10만 약 4.67초)은 프로파일링하지 않은 추정이다.** 청크 조회마다 `BEGIN`이 pgss에 잡히지 않은 이유(리포지토리 기본 readOnly 트랜잭션이 실제로 열리는지)와 커넥션 점유 204회 중 1회가 무엇인지도 미확인이다.
- **샘플이 거의 없다.** 배치가 몇 초뿐이라 Hikari·JVM 샘플러가 배치 구간을 거의 잡지 못했다(3절).
- **10만 시드는 이 폴더 원시 파일이 없다.** 오케스트레이터가 준비했다. `normal_teams=23340`은 건수가 베이스라인과 같다는 점에서 추정했다. 1만은 이번에 다시 시드한 원시 파일(`-reseed-10k.log`)이 있다.
- 왕복 시간이 운영과 다른 점은 베이스라인 9절과 같다. 이번 구조는 청크당 왕복 2회라 영향이 작아졌다(추정).
- **측정 뒤 DB는 1만 시드 상태다.** 10만 DB는 이 문서 작성 시점에 남아 있지 않다.

## 9. 원시 파일 목록 (`loadtest/results/raw/`)

| 접두사·파일 | 내용 |
|---|---|
| `20261129-163509-batch-push-only-100k-0ms-*` | 10만 측정: `summary.txt`, `app.log`, `seed.log`, `docker-ps.txt`, `hikari.csv`, `jvm.csv`, `pgss.txt`/`.csv`, `prometheus.txt`, `prometheus-batch.txt` |
| `20261129-163445-ext-push-only-100k-0ms-*` | 10만 외부 부하: `load-host.csv`, `load-docker.csv`, `load-meta.txt`, `contamination.txt` |
| `20261129-163645-notification-count-push-only-100k-0ms.txt` | 10만 측정 뒤 `DAILY_QUESTION_OPENED` count, 타입별 count |
| `20261129-explain-keyset-100k.txt` | 10만 DB의 인덱스 목록, 키셋 쿼리 3개 위치와 count의 EXPLAIN ANALYZE |
| `20261129-163756-reseed-10k.log` | 1만 재시드: 프로젝트 확인, down, pgdata 삭제, up, Flyway, `00_common.sql` 출력 |
| `20261129-164000-batch-push-only-10k-0ms-*` | 1만 측정: 10만과 같은 구성 |
| `20261129-163936-ext-push-only-10k-0ms-*` | 1만 외부 부하 |
| `20261129-164125-notification-count-push-only-10k-0ms.txt` | 1만 측정 뒤 count |
| `20261129-163024-batch-push-only-100k-0ms-*`, `20261129-163004-ext-push-only-100k-0ms-*`, `20261129-163149-notification-count-push-only-100k-0ms.txt` | **포트 예약으로 실패한 회차, 결과로 쓰지 않음**(1절) |
| `flyway-app.log`, `flyway-app.pid` | 1만 재시드 때 Flyway용 앱 로그 |

원시 파일이 없는 값(콘솔 확인): 실행 명령 줄, 측정 잠금 시각, Windows 포트 제외 범위와 `netstat` 결과, 10만 시드 준비(오케스트레이터), 10만 측정 전 team 수(23,343, ACTIVE 팀은 EXPLAIN에 근거 있음)와 Flyway 버전(실패 회차 app.log에 근거 있음).
