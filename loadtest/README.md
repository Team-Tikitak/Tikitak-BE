# loadtest — 조회 API 부하 측정 환경

로컬 Docker Postgres에 대량 시드를 넣고, 같은 조건에서 조회 API를 측정하기 위한 자산이다.
#217(피드·알림 조회 API 베이스라인)에서 만들었고, #215도 같은 환경과 공통 시드를 쓴다.

**dev Supabase나 prod DB에 접속하거나 시드를 넣지 않는다.** 이 디렉터리의 모든 것은 로컬 컨테이너 전용이다.

## 구성

```
loadtest/
├── docker-compose.yml        # Postgres 17.6 + Redis + Prometheus(설정 포함) + Grafana (프로젝트 이름 기본 tikitak-loadtest, 10번)
├── initdb/                   # 볼륨이 비어 있을 때 한 번 실행 (pg_stat_statements 확장 생성)
├── .env.example              # 앱 실행용 env 템플릿 (가짜 R2·Kakao·OAuth 값, actuator 포트 8081 분리, 장소 검색은 가짜 카카오 서버로)
├── .env                      # 위 파일을 복사해 만든다. 커밋하지 않는다
├── sql/
│   ├── 00_common.sql         # 공통 시드: member, team, team_member (#217, #215 공유)
│   ├── 10_feed.sql           # 피드 시드: place, feed, feed_image, feed_tag, feed_reaction, feed_comment (#217)
│   ├── 20_notification.sql   # 알림 시드: notification (#217)
│   ├── 30_targets.sql        # k6 입력 JSON 추출 (읽기 전용, #217. growth도 변수로 공용)
│   ├── growth/               # 성장 시나리오 시드 00_common / 10_feed / 20_notification (#232, 6-4). 스트레스 시드와 같은 DB에 넣지 않는다
│   └── NN_<기능>.sql          # 기능별 시드. 00_common 다음에 번호 순서대로 실행한다
├── fake-kakao/
│   ├── server.mjs            # 가짜 카카오 장소 검색 서버 진입점 (Node 22 표준 라이브러리만, 13번)
│   └── lib/                  # 고정 응답·모드 설정·통계·API 서버·제어 서버·HTTP 유틸 모듈
├── k6/
│   ├── read-api-baseline.js  # 조회 API 측정 시나리오 (mixed / ramp / solo, #217)
│   ├── place-search-isolation.js  # 고정 조회 부하 + 장소 검색 단계 부하 (#250, 13번)
│   ├── place-search-probe.js # 장소 검색 1건 (실제 카카오 보호 확인, 13번)
│   ├── lib/                  # 시나리오가 import하는 모듈 (#250). 진입 스크립트는 위 k6/ 바로 아래에 둔다
│   │   ├── common/           #   어느 시나리오에서나 쓰는 것: env 파싱, 토큰 서명, 단계 계획, 요약 유틸
│   │   ├── read/             #   조회 API 부하: 요청 유형(APIS 표)·요청 1건, 입력 데이터 로드, 대상 고르기
│   │   └── place/            #   장소 검색: 요청 만들기, 응답 판정, 판정용 하위 지표·요약
│   └── data/                 # 시드에서 뽑은 k6 입력(targets.json, comment-feeds.json). 커밋하지 않는다
├── scripts/
│   ├── extract-comment-feeds.sh  # 댓글 요청 대상(팀별 최신 피드 20개) 추출
│   ├── pgss.sh               # pg_stat_statements 초기화·덤프
│   ├── hikari-sampler.sh     # /actuator/prometheus의 Hikari 지표를 1초마다 CSV로
│   ├── measure-lock.sh       # PC 공용 측정 잠금. 시드·측정은 이것으로 감싼다(10-4)
│   ├── external-load-sampler.sh / .ps1  # 측정과 무관한 호스트 프로세스·컨테이너 CPU 기록과 오염 판정(10-5)
│   ├── run-measure.sh        # 잠금 + 측정 전 웜업 + 위를 묶은 측정 1회 실행 래퍼 (K6_SCRIPT·hook 확장점, 13-5)
│   ├── run-place-isolation-measure.sh  # 장소 검색 격리 측정 조건 1개 (run-measure.sh 위에 조건 설정·보호 확인, 13번)
│   └── lib/
│       └── fake-kakao.sh     # 가짜 카카오 서버 제어 함수 (source해서 쓴다, 13-2)
├── grafana/
│   ├── provisioning/         # 데이터소스(Prometheus)와 대시보드 자동 로드 설정
│   └── dashboards/           # Tikitak Backend 대시보드 JSON (운영 대시보드를 로컬용으로 고친 복사본)
└── results/                  # 결과 문서. results/raw/ 는 원시 로그로 커밋하지 않는다
```

시드는 `00_common.sql`이 회원·팀·팀원을 만들고, 그다음 기능별 파일(`10_...`, `20_...`)이 그 위에 데이터를 쌓는 구조다.
#215 등 다른 작업은 `00_common.sql`을 그대로 쓰고, 자기 기능의 시드 파일만 번호를 붙여 추가한다.
기능별 시드는 `00_common.sql`이 만든 팀 구조(아래 "공통 시드가 만드는 것")를 전제로 한다.

## 고정 환경값

측정 도중에는 아래 값을 바꾸지 않는다. 바꿔야 하면 결과 문서에 바뀐 값과 이유를 적고 처음부터 다시 측정한다.

| 항목 | 값 | 위치 |
|---|---|---|
| Postgres 이미지 | `postgres:17.6-alpine` (dev Supabase `server_version` 17.6에 맞춤) | `docker-compose.yml` |
| Postgres 리소스 제한 | CPU 2개(`cpus: 2`), 메모리 2GB(`mem_limit: 2g`), `/dev/shm` 256MB | `docker-compose.yml` |
| `shared_buffers` | 512MB (메모리 제한의 1/4) | `docker-compose.yml` command |
| `effective_cache_size` | 1536MB (메모리 제한의 3/4) | 〃 |
| `work_mem` | 4MB (Postgres 기본값을 명시) | 〃 |
| `maintenance_work_mem` | 256MB (시드 후 인덱스·ANALYZE 속도용) | 〃 |
| `max_wal_size` | 4GB (대량 시드 중 checkpoint 빈도를 줄임) | 〃 |
| `max_connections` | 100 (기본값을 명시) | 〃 |
| `shared_preload_libraries` | `pg_stat_statements` (`track=all`, `max=10000`) | 〃 |
| `track_io_timing` | on (`EXPLAIN (ANALYZE, BUFFERS)`에 I/O 시간이 나오게) | 〃 |
| 타임존 | 컨테이너 `TZ`·`PGTZ`와 서버 `timezone` 모두 `Asia/Seoul` | 〃 |
| Redis | `redis:7.4-alpine`, CPU 1개, 메모리 256MB | 〃 |
| Prometheus | `prom/prometheus:v3.5.0`, CPU 0.5개, 메모리 512MB, 수집 간격 1초(`scrape_timeout` 1초), 보존 30일 | `docker-compose.yml` (수집 설정은 `configs.prometheus`) |
| Grafana | `grafana/grafana:12.1.1`, CPU 0.5개, 메모리 512MB | `docker-compose.yml` |
| 호스트 포트 | Postgres **55432**, Redis **56379** (로컬의 5432/6379와 겹치지 않게), Prometheus **59090**, Grafana **53000** (둘은 `127.0.0.1`에만 열림). 기본값이고, 같은 PC의 다른 작업 폴더는 10번대로 바꾼다 | 〃, `.env` |
| 컨테이너·볼륨 | `tikitak-loadtest-{postgres,redis,prometheus,grafana}`, 볼륨 `tikitak-loadtest-pgdata`, `tikitak-loadtest-prometheus`, `tikitak-loadtest-grafana`. 앞부분은 `LOADTEST_PROJECT`(기본 `tikitak-loadtest`) | 〃 |
| 앱 | `./gradlew bootJar` 결과 jar를 `java -Duser.timezone=Asia/Seoul -jar`로 실행. 프로필 `dev`. devtools 안 씀 | 아래 절차 |
| 앱 포트 | API **8080**, actuator **8081**(`MANAGEMENT_SERVER_PORT=8081`) | `.env.example` |
| Hikari 풀 | `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=10` | `.env.example` |
| Tomcat MBean 등록 | `SERVER_TOMCAT_MBEANREGISTRY_ENABLED=true` (#250부터. `tomcat_threads_*` 지표를 노출해 `hikari-sampler.sh`가 읽는다). 켜서 생기는 오버헤드는 확인하지 않았다 | `.env.example` |
| 측정 전 웜업 | 앱 기동 후 매 측정 전 mixed 비중 100 RPS로 2분 (8-0 참고) | `scripts/run-measure.sh` |

Prometheus·Grafana의 CPU 제한(합계 1개)은 Postgres 제한(2개)과 별개로 호스트 CPU에서 나온다. 앱·k6도 같은 호스트 CPU를 쓰므로 측정 도중에는 두 컨테이너의 제한도 바꾸지 않는다.

실제로 적용된 값은 아래로 확인한다(결과 문서에는 이 출력을 옮긴다).

```bash
docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -c "
  SELECT version();
  SELECT name, setting, unit FROM pg_settings
  WHERE name IN ('shared_buffers','effective_cache_size','work_mem','maintenance_work_mem',
                 'max_connections','max_wal_size','shared_preload_libraries','timezone','track_io_timing');"
docker inspect "$(docker compose -f loadtest/docker-compose.yml ps -q postgres)" --format 'NanoCpus={{.HostConfig.NanoCpus}} Memory={{.HostConfig.Memory}}'
```

## 절차

명령은 모두 저장소 루트에서 실행한다. Docker Desktop이 켜져 있어야 한다.

### 1. DB·Redis·모니터링 기동

```bash
docker compose -f loadtest/docker-compose.yml up -d --wait
```

`--wait`는 네 컨테이너(postgres, redis, prometheus, grafana)가 healthy가 될 때까지 기다린다. 모니터링은 9번을 본다. 볼륨이 비어 있으면 `initdb/01_pg_stat_statements.sql`이 실행돼 `pg_stat_statements` 확장이 만들어진다.

```bash
docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -Atc "SELECT extname FROM pg_extension"
# plpgsql, pg_stat_statements 가 보여야 한다
```

### 2. 앱 jar 빌드

```bash
./gradlew bootJar
ls build/libs/   # tikitak-0.0.1-SNAPSHOT.jar (이름의 버전은 build.gradle의 version을 따른다)
```

### 3. env 준비

```bash
cp loadtest/.env.example loadtest/.env
```

`.env.example`의 값은 모두 가짜이고, 그대로 두면 로컬 compose에 맞는다. 값에 공백이나 따옴표를 넣지 않는다.
모니터링 추가(커밋 4) 전에 복사한 `.env`에는 `MANAGEMENT_SERVER_PORT=8081`이 없다. 다시 복사하거나 그 줄을 추가한다. 없으면 actuator가 8080에 그대로 있어 스크립트·Prometheus가 앱을 찾지 못한다.
Windows에서 `.env`를 편집기로 열어 저장했다면 줄 끝이 CRLF가 되지 않았는지 확인한다(Git Bash의 `source`는 값 끝에 `\r`을 붙인다).

### 4. 앱 실행 (Flyway가 V1~V27을 적용한다)

JDK 21 이상이 필요하다. 앱은 API에 포트 8080, actuator(`/actuator/health`, `/actuator/prometheus`)에 포트 8081을 쓴다.
actuator를 분리하는 이유: management 포트는 별도 Tomcat(스레드 이름 `http-nio-8081-exec-*`)이라, API 요청이 몰려 8080 스레드가 밀려도 Prometheus 수집과 Hikari 샘플러가 응답을 받는다.
앱의 `SecurityFilterChain`은 8081에도 걸리지만 `/actuator/**`가 화이트리스트라 토큰 없이 열린다(2026-11-24 확인: 8081 `/actuator/prometheus` 200, 8081 `/foo` 401, 8080 `/actuator/health` 404).

**Git Bash**

```bash
set -a; source loadtest/.env; set +a
java -Duser.timezone=Asia/Seoul -jar build/libs/tikitak-0.0.1-SNAPSHOT.jar
```

백그라운드로 돌리고 로그를 파일로 남기려면:

```bash
mkdir -p loadtest/results/raw
( set -a; source loadtest/.env; set +a
  nohup java -Duser.timezone=Asia/Seoul -jar build/libs/tikitak-0.0.1-SNAPSHOT.jar \
    > loadtest/results/raw/app.log 2>&1 & echo $! > loadtest/results/raw/app.pid )
# 종료: kill "$(cat loadtest/results/raw/app.pid)"
```

**PowerShell**

```powershell
Get-Content loadtest/.env | Where-Object { $_ -match '^\s*[A-Za-z_][A-Za-z0-9_]*=' } | ForEach-Object {
  $name, $value = $_ -split '=', 2
  [Environment]::SetEnvironmentVariable($name.Trim(), $value, 'Process')
}
java "-Duser.timezone=Asia/Seoul" -jar build/libs/tikitak-0.0.1-SNAPSHOT.jar
```

PowerShell은 env를 현재 세션에만 넣는다. 값이 빈 항목(`REDIS_PASSWORD`, `FIREBASE_CREDENTIALS_BASE64`)은 설정되지 않은 것으로 처리되고, 앱 기본값(빈 문자열)이 쓰인다.

### 5. 기동·Flyway 확인

로그에 `Successfully applied 27 migrations`(빈 DB일 때. #241부터 27, 그 전 26)와 `Started TikitakApplication`이 나와야 한다.

```bash
curl -s localhost:8081/actuator/health
# {"groups":["liveness","readiness"],"status":"UP"}

docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -Atc \
  "SELECT count(*) FILTER (WHERE success), max(version::int) FROM flyway_schema_history"
# 27|27   (2026-12-01 #241 V27 적용 뒤 실측)

curl -s localhost:8081/actuator/prometheus | grep -E '^hikaricp_connections_(max|active|pending)'
# hikaricp_connections_max{...} 10.0

curl -s localhost:59090/api/v1/targets | grep -o '"health":"[a-z]*"'
# "health":"up"   (Prometheus가 앱을 수집하고 있다)
```

### 6. 공통 시드

앱이 Flyway를 적용한 **빈 DB**에서 한 번만 실행한다. 호스트에 psql이 없어도 되도록 컨테이너 안의 psql을 쓴다.
시드는 Postgres CPU 2개를 몇 분간 다 쓰므로, 다른 작업 폴더의 측정과 겹치지 않게 `measure-lock.sh`로 감싼다(10-4). 6-1, 6-2도 같다.

```bash
time bash loadtest/scripts/measure-lock.sh bash -c 'docker compose -f loadtest/docker-compose.yml exec -T postgres \
  psql -U tikitak -d tikitak -v normal_teams=2000 -f - < loadtest/sql/00_common.sql'
```

- `-v normal_teams=N`: 일반 팀 수(기본 2000). 큰 팀 3개는 항상 만든다.
- `-v seed=X`: `setseed` 값(-1.0~1.0, 기본 0.217). 같은 값이면 같은 데이터가 나온다.
- 이미 데이터가 있으면 아무것도 넣지 않고 에러로 끝난다(psql 종료 코드 3). 다시 넣으려면 7번으로 초기화한다.
- 실행이 끝나면 확인 쿼리 결과(건수, 팀별 멤버 수 분포, 소속 팀 수 분포, 큰 팀 멤버, 무결성 검사, 프로필 이미지 비율)가 출력된다.

기능별 시드(`10_...` 이후)는 같은 방식으로 번호 순서대로 실행한다.

#### 공통 시드가 만드는 것

| 대상 | 내용 |
|---|---|
| 큰 팀 | `team.id` 1~3, 이름 `loadtest-big-1..3`, `description = 'loadtest:big'`, 멤버 6명 |
| 일반 팀 | `team.id` 4~, 이름 `loadtest-team-NNNNN`, `description = 'loadtest:normal'`, 멤버 3~6명 |
| team_member | 팀마다 slot 1이 OWNER(팀당 1명), 나머지 MEMBER, 모두 ACTIVE. `last_activity_checked_at` 채움. `profile_img_url` 약 50% |
| member | ACTIVE, `onboarding_completed=true`, `profile_character_type` 채움, 약관·개인정보 동의, `active_team_id`는 주 소속 팀 |
| 여러 팀 소속 | 큰 팀 전부와 일반 팀 약 20%의 마지막 멤버는 다른 팀 회원이 겸한다. 이 회원들은 2개 팀에 속한다 |

ID는 명시적으로 넣고 identity 시퀀스를 마지막 값으로 맞춘다. 시각 컬럼은 `Asia/Seoul` 기준 로컬 시각이다(앱이 `-Duser.timezone=Asia/Seoul`로 저장하는 값과 같은 기준).

#### 실행 기록 (2026-11-24, `normal_teams=2000`, `seed=0.217`)

| 항목 | 값 |
|---|---|
| 시간 | 약 2초 (`time` real 1.99s / 2.08s) |
| team | 2,003 (큰 팀 3) |
| member | 8,557 |
| team_member | 8,956 |
| 일반 팀 멤버 수 분포 | 3명 527팀, 4명 500팀, 5명 481팀, 6명 492팀 |
| 소속 팀 수 | 1개 팀 8,158명, 2개 팀 399명 |
| 무결성 검사 | OWNER≠1 팀 0, 중복 팀원 0, 잘못된 active_team 0, 잘못된 회원 상태 0 |
| `profile_img_url` 채움 비율 | 0.506 |

### 6-1. 피드·알림 시드 (#217)

`00_common.sql` 다음에 `10_feed.sql` → `20_notification.sql` 순서로 실행한다. 두 파일 모두 한 트랜잭션으로 넣고, 커밋 뒤 `VACUUM (ANALYZE)`와 확인 쿼리를 실행한다.
시드가 도는 동안(약 7~8분)은 앱을 끄는 것을 권장한다. 앱의 배치가 같은 테이블을 건드리지 않게 하고, 시드가 CPU 2개를 다 쓰기 때문이다.

```bash
time bash loadtest/scripts/measure-lock.sh bash -c '
  set -e
  docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -f - < loadtest/sql/10_feed.sql
  docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -f - < loadtest/sql/20_notification.sql'
```

두 파일을 따로 재려면 각각 `time bash loadtest/scripts/measure-lock.sh bash -c '...'`로 감싼다. 잠금을 기다린 시간도 `time`에 들어가므로, 시드 시간은 잠금 획득 줄(`[measure-lock HH:MM:SS] 잠금 획득`)과 해제 줄의 시각 차이로 본다.

- 대상 테이블(`10_feed`: place, feed, feed_image, feed_tag, feed_reaction, feed_comment / `20_notification`: notification)에 행이 있으면 아무것도 넣지 않고 에러로 끝난다. 다시 넣으려면 7번으로 초기화한다.
- `-v salt=N`: 난수 salt(정수, 기본 217). 난수는 `random()`이 아니라 `hashint8extended(key, salt)`로 만들어 실행 계획과 관계없이 같은 값이 나온다. 다만 시각은 실행 시점의 `LOCALTIMESTAMP` 기준이라, 날짜 경계에 걸리는 데일리 답변 수는 실행일마다 조금 달라질 수 있다.
- `10_feed.sql` 변수: `places`(기본 5000), `normal_avg`(일반 팀 팀당 평균 피드, 기본 350), `big_feeds`(큰 팀 팀당 피드, 기본 100000).
- `20_notification.sql` 변수: `min_per`(기본 200), `max_per`(기본 2000), `days`(기본 90).
- 두 파일은 트랜잭션 안에서만 `work_mem=128MB`, `session_replication_role=replica`(FK 트리거 끔)를 쓴다. FK 트리거를 켜 두면 INSERT가 크게 느려져서(소규모 실측: 반응 7.2초→0.8초, 댓글 15초→1.9초) 끄고, 대신 확인 쿼리의 "FK 고아 검사"로 FK가 실제 행을 가리키는지 확인한다(`feed_image.media_id`는 전부 NULL이라 제외). 서버 설정은 바꾸지 않는다.

#### 피드·알림 시드가 만드는 것

| 대상 | 내용 |
|---|---|
| place | 5,000개. `external_place_id` = `10000000 + id`(유니크). 주소는 카카오 지번 형식(`서울 강남구 대학로 12`), `region`은 `FeedService.extractRegion(address)` 결과와 같은 값(`서울 강남구`, `경기 성남시 분당구`, `세종특별자치시`, `대구` 등 36개 지역, 서울에 쏠림) |
| feed | 큰 팀 팀당 100,000건, 일반 팀 팀당 평균 350건(지수분포, 최소 10건). 최근 730일. 팀마다 5%(최소 1건)는 이번 달(KST). ID는 created_at 순. soft delete 없음 |
| 데일리 답변 | 피드 21%를 후보로 뽑고 (팀, 작성자, 날짜)마다 1건만 답변으로 만든다. 질문은 `DailyQuestionService.resolveTodayQuestion`과 같은 규칙, `daily_answer_active_key` = `teamId:teamMemberId:questionId:yyyy-MM-dd`. 이미지 1장, 작성자 태그만, place 없음(실제 생성 경로와 같음). 큰 팀은 작성자 6명 × 날짜 수가 상한이라 약 4%다 |
| place 지정 | 전체 피드의 약 60%. 팀마다 후보 장소(큰 팀 300개, 일반 팀 5~30개) 중 `floor(K * u^3)` 순위로 골라 인기 장소에 몰린다. 큰 팀은 최다 장소에 약 9,000건 |
| feed_image | 일반 피드 1~3장(50/30/20%), `order_index` 0부터. `media_id`·`width`·`height`는 NULL. `img_url` = `https://loadtest-media.invalid/media/feed-image/<uuid>.jpg`(데일리 피드는 `media/daily-question-image/`)(`.env.example`의 `R2_PUBLIC_BASE_URL` 아래라 `ImageUrlResolver`가 preset을 붙인다) |
| feed_tag | 작성자 + 같은 팀 다른 멤버 0~2명 |
| feed_reaction | 0~4개, (피드, 멤버) 유니크, `reaction_type` 6종 |
| feed_comment | 피드 80%에 0~3개, 피드 0.1%(약 1,000건, 약 30%는 큰 팀)는 500~2,000개. 작성자는 같은 팀 멤버, `feed_image_id`는 그 피드의 이미지, position 0~1. 대댓글 컬럼은 스키마에 없다 |
| notification | 회원당 200~2,000건(합계 약 1,000만). 회원이 속한 팀의 최근 90일 피드를 가리키고, `created_at`은 그 피드 뒤 0~6시간. type·title·body는 `NotificationEventListener`와 같은 문구, actor는 같은 팀의 다른 멤버. 읽음 약 70% |

### 6-2. k6 대상 추출

`30_targets.sql`은 DB를 바꾸지 않고 k6 입력 JSON 하나를 stdout으로 낸다. `-At`로 실행한다.

```bash
mkdir -p loadtest/k6/data
bash loadtest/scripts/measure-lock.sh bash -c 'docker compose -f loadtest/docker-compose.yml exec -T postgres \
  psql -U tikitak -d tikitak -At -f - < loadtest/sql/30_targets.sql > loadtest/k6/data/targets.json'
```

잠금 메시지는 stderr로 나가므로 `targets.json`에 섞이지 않는다.

| 키 | 내용 |
|---|---|
| `teams[]` | 모든 팀. `teamId`, `isBig`, `members[{memberId, teamMemberId}]`, `places[{externalPlaceId, feedCount}]`(피드 수 내림차순. 큰 팀은 상위 `big_top_places`개) |
| `commentHeavyFeeds[]` | 댓글 `heavy_min`개 이상인 피드. `teamId`, `feedId`, `commentCount`, `memberId`(작성자) |
| `deepCursors[]` | 대상 팀(`deep_teams`)별 피드 목록의 `deep_positions`번째 피드. `teamId`, `position`, `cursor`(`FeedService.encodeCursor`와 같은 `LocalDateTime.toString() + "_" + id`. 초·소수점이 0이면 생략하는 Java 규칙을 따른다) |

psql 변수(`psql ... -v 이름=값 -f -`). 기본값은 이 스트레스 시드용이고, 기본값으로 실행한 출력은 변수를 넣기 전 버전(develop d82b2f1)과 `generatedAt`만 다르다(2026-11-27, #220 시점 220 DB에서 `generatedAt`을 뺀 바이트 비교와 키 정렬 JSON diff 0줄).

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `big_top_places` | `100` | 큰 팀(`isBig`)에서 내보낼 장소 수(피드 수 상위). `0`이면 자르지 않는다. 일반 팀은 항상 전부 |
| `heavy_min` | `500` | `commentHeavyFeeds`에 넣을 활성 댓글 수 하한 |
| `deep_positions` | `10000,50000,90000` | `deepCursors` 위치 목록(쉼표 구분) |
| `deep_teams` | `0` | `0`이면 큰 팀 전부, `N > 0`이면 활성 피드 수 상위 N개 팀(같으면 team id 오름차순). 그 위치까지 피드가 없는 팀·위치는 빠진다 |

growth 시드에서 쓸 값의 예(절차는 growth 시드 절에서): `-v deep_positions=100,400,700 -v deep_teams=<N> -v heavy_min=<시드 댓글 최대보다 큰 값> -v big_top_places=0`. growth에는 큰 팀(`isBig`)과 댓글 많은 피드가 없으므로 k6는 `BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0`으로 돌린다(8-3 k6 env).

파일 크기는 약 2MB다. `loadtest/k6/data/`는 커밋하지 않는다.

### 6-3. 시드 확인 쿼리

계약 완료 조건을 한 번에 확인한다. 각 시드 파일도 끝에서 더 자세한 확인 쿼리를 출력한다.

```bash
docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -x -c "
SELECT
  (SELECT count(*) FROM feed) AS feeds,                                               -- 900,000 ~ 1,100,000
  (SELECT string_agg(team_id || ':' || c, ', ' ORDER BY team_id) FROM (
     SELECT team_id, count(*) AS c FROM feed WHERE team_id IN (SELECT id FROM team WHERE description = 'loadtest:big')
     GROUP BY team_id) x) AS big_team_feeds,                                            -- 각 99,000 ~ 101,000
  (SELECT count(*) FROM feed WHERE created_at >= date_trunc('month', LOCALTIMESTAMP)) AS this_month_feeds,  -- > 0
  (SELECT round(avg((created_at >= date_trunc('month', LOCALTIMESTAMP))::int), 3) FROM feed) AS this_month_ratio,  -- 약 0.05
  (SELECT round(avg((question_id IS NOT NULL)::int), 3) FROM feed) AS daily_ratio,
  (SELECT count(*) FROM feed f WHERE NOT EXISTS (
     SELECT 1 FROM feed_tag t WHERE t.feed_id = f.id AND t.team_member_id = f.team_member_id)) AS feeds_without_author_tag,  -- 0
  (SELECT count(*) FROM (SELECT 1 FROM feed_image GROUP BY feed_id, order_index HAVING count(*) > 1) x) AS dup_image_order,  -- 0
  (SELECT count(*) FROM (SELECT 1 FROM feed_comment GROUP BY feed_id HAVING count(*) >= 500) x) AS feeds_with_500_comments,  -- > 0
  (SELECT round(avg((place_id IS NOT NULL)::int), 3) FROM feed) AS place_ratio,     -- 약 0.6
  (SELECT max(c) FROM (SELECT count(*) AS c FROM feed WHERE place_id IS NOT NULL GROUP BY team_id, place_id) x) AS max_feeds_per_place,
  (SELECT count(*) FROM notification) AS notifications,
  (SELECT min(c) || ' ~ ' || max(c) FROM (SELECT count(*) AS c FROM notification GROUP BY member_id) x) AS notifications_per_member,  -- 200 ~ 2000
  (SELECT count(*) FROM member m WHERE NOT EXISTS (SELECT 1 FROM notification n WHERE n.member_id = m.id)) AS members_without_notification,  -- 0
  (SELECT round(avg(is_read::int), 3) FROM notification) AS read_ratio,             -- 0.6 ~ 0.8
  (SELECT round(min(r), 3) || ' ~ ' || round(max(r), 3) FROM (
     SELECT avg(is_read::int) AS r FROM notification GROUP BY member_id) x) AS read_ratio_per_member,
  pg_size_pretty(pg_database_size(current_database())) AS db_size;"
```

이 확인 쿼리는 알림 1,000만 건을 집계하므로 1~2분 걸릴 수 있다(2026-11-24 3회차는 시드 직후 15초. 실행 중 콘솔 출력이고 원시 파일은 없다).

#### 실행 기록 (2026-11-24, 기본 변수, `salt=217`)

세 번 실행했다. 1회차는 00_common이 들어 있던 DB에 10→20→30을 실행했다. 2회차와 3회차는 `down -v` → `up -d --wait` → 앱 기동(Flyway 25건) → 앱 종료 → 00→10→20→30 순서로 실행했다. 3회차는 베이스라인 측정([results/2026-11-24-baseline.md](results/2026-11-24-baseline.md))에 쓴 시드이고, `extract-comment-feeds.sh`까지 이어서 실행했다. 시간은 확인 쿼리와 `VACUUM (ANALYZE)`까지 포함한 psql 실행 시간이다.

| 항목 | 1회차 | 2회차 | 3회차 (베이스라인) |
|---|---|---|---|
| `down -v` / `up -d --wait` | - | 따로 재지 않음 | 3.1초 / 18.5초 (실행 중 콘솔 출력, 원시 파일 없음) |
| 앱 기동~health UP (Flyway 25건) | - | 따로 재지 않음 | 34초 (실행 중 콘솔 출력, 원시 파일 없음. 앱 로그에는 `Started TikitakApplication in 29.158 seconds`) |
| `00_common.sql` | - | 1초 | 2초 |
| `10_feed.sql` | 2분 59초 | 3분 27초 | 3분 4초 |
| `20_notification.sql` | 3분 57초 | 4분 56초 | 4분 24초 |
| `30_targets.sql` | 6초 | 5초 | 5초 |
| 00~30 합계 | - | 8분 30초 (00_common 1초 포함) | 7분 35초 |
| 처음부터 전체 재현(초기화 → 앱 기동 → 시드 → 대상 추출) | - | 따로 재지 않음 | **9분 8초** (548초. 명령 사이 대기, 앱 종료 확인, `extract-comment-feeds.sh` 1초 포함) |
| 6-3 확인 쿼리 | - | - | 15초 (실행 중 콘솔 출력, 원시 파일 없음) |

2회차 결과(1회차와 피드·알림 건수는 같고, 데일리 답변 수만 148,958 → 148,967로 다르다. 실행 시각이 달라 날짜 경계에 걸리는 피드가 바뀌기 때문이다. 3회차는 데일리 답변 148,993건이고, 6-3 확인 쿼리의 `max_feeds_per_place`가 8,977이다(아래 2회차 큰 팀 최다 장소 범위 안). 6-3의 나머지 값은 아래 표와 같다. 데일리가 된 피드는 place가 없어서 장소별 피드 수도 조금 달라지는 것으로 추정한다):

| 항목 | 값 |
|---|---|
| place | 5,000 |
| feed | 1,000,287 (큰 팀 각 100,000, 일반 팀 700,287: 팀당 최소 10, 평균 350, 최대 2,961) |
| 이번 달 피드 | 50,104 (비율 0.050, 큰 팀 각 5,000. 이번 달 피드가 없는 팀 0) |
| 데일리 답변 비율 | 전체 0.149, 일반 팀 0.195, 큰 팀 0.041 (팀당 약 4,095건. 작성자 6명 × 2025-01-01 이후 날짜 수가 상한) |
| place 있는 피드 비율 | 0.600 (큰 팀 장소 277~287개, 최다 장소 피드 8,879~8,988건) |
| feed_image | 1,595,242 (1장 약 57%, 2장 약 26%, 3장 약 17%) |
| feed_tag | 1,596,473 |
| feed_reaction | 1,962,919 |
| feed_comment | 2,434,007 (댓글 500개 이상 피드 995건, 그중 큰 팀 306건) |
| notification | 10,003,910 (회원당 200~2,000, 평균 1,169. 알림 없는 회원 0) |
| 읽음 비율 | 전체 0.700, 회원별 0.640~0.774 |
| type 비율 | FEED_COMMENT 0.409, FEED_UPLOADED 0.217, DAILY_QUESTION_UPLOADED 0.158, FEED_TAGGED 0.124, FEED_COMMENT_REPLIED 0.093 |
| 검사 | 작성자 태그 없는 피드 0, `(feed_id, order_index)` 중복 0, FK 고아 0, 팀 밖 태그·반응·댓글 0, 데일리 key 형식 오류 0, 알림 팀·피드·actor 불일치 0 |
| `targets.json` | 약 2.1MB (팀 2,003개, 장소 항목 약 30,000개, 댓글 많은 피드 995건, 깊은 커서 9개) |
| DB 크기 | 4,784MB (`pg_database_size`. notification 약 2.8GB, feed_comment 약 0.7GB, feed 약 0.4GB) |

FEED_COMMENT가 많은 이유: 고른 피드의 작성자가 알림을 받는 회원 자신이면 FEED_COMMENT로 바꾸기 때문이다. 팀이 작아 이런 경우가 약 1/4이다.

### 6-4. 성장 시드 (#232)

"회원 약 10만 명까지 성장했다면" 데이터가 이렇게 쌓인다는 시드다. 수치는 [계약](../docs/contracts/2026-11-27-growth-seed-baseline.md) "결정 사항"을 따른다. 6~6-3의 스트레스 시드 대신 쓴다. **두 시드를 같은 DB에 넣지 않는다**(growth 10·20은 growth가 아닌 팀이 있으면 멈춘다). 스트레스 시드로 돌아가려면 7번으로 초기화하고 6번부터 한다.

| 파일 | 만드는 것 |
|---|---|
| `growth/00_common.sql` | 팀 `teams`개(기본 15,000, `description = 'loadtest:growth'` → `30_targets.sql`의 `isBig`은 false). 팀원 2~3명 10%, 4~5명 20%, 6~8명 45%, 9~12명 25%. 팀 생성은 `base_ts`에서 0~1,095일 전 균등. slot 0이 OWNER(주 소속 회원). slot 1 이후는 확률 `guest_p`(기본 0.058, 전체 slot의 약 5%)로 다른 팀이 주 소속인 회원(게스트, 한 회원은 최대 한 번)이 채운다 |
| `growth/10_feed.sql` | place `places`개(기본 50,000). 팀마다 월간 비율 `rate` = min(23, 로그정규(중앙값 5, σ 0.9076) × (팀원 수/7)^0.4), 피드 수 = max(1, round(rate × 나이(월)))(23 × 나이(월)을 넘지 않게 자름). 시각은 팀 생성~`base_ts` 균등. 2025-01-01 이후 피드의 약 20.5%를 데일리 후보로 (팀, 작성자, 날짜)마다 1건(이미지 1장, 작성자 태그만, 장소 없음, key 형식은 6-1과 같음). 장소 약 50%(데일리가 아닌 피드에서 맞춤), 팀 장소 풀 max(1, ceil(장소 피드 수 × 0.4))개 중 `u^2` 순위. 이미지 1~3장, 태그 작성자 + 0~2명, 반응 0~4개(팀원 수 이하), 댓글 `floor(18 × u^4)`개(0~17). soft delete 없음 |
| `growth/20_notification.sql` | 회원 30%는 0건, 나머지는 min(1300, 로그정규(평균 약 143, σ 1.0))건. 회원의 팀(두 팀이면 균등) → 그 팀 피드(균등), `created_at` = max(피드 시각, 그 팀 가입 시각) + 0~6시간. type 5종(`DAILY_QUESTION_OPENED` 없음, 문구·actor 규칙은 6-1과 같음). 읽는 성향 `p = u^(2/3)`, 30일 이내는 확률 `p`, 그보다 오래되면 `1 - (1 - p) × 0.2`로 읽음 |

난수는 6-1과 같은 `pg_temp.lt_r`(salt 해시)이고 시각은 모두 `base_ts` 기준이다. 그래서 **같은 `salt`·`base_ts`면 결과가 같다**. 분포 상수는 각 파일 머리말의 psql 변수로 바꿀 수 있다.

#### 6-4-1. base_ts 정하기

`base_ts`는 세 파일에 같은 값을 넘긴다. 주지 않으면 파일마다 실행 시각을 써서 파일 사이 기준이 어긋나고, 다시 넣었을 때 결과가 달라진다. 지금보다 미래 값은 00이 거부한다. 결과 문서에는 쓴 `base_ts`와 `salt`를 적는다.

```bash
BASE_TS="$(date '+%Y-%m-%dT%H:00:00')"   # 예: 정각으로 내린 지금. 재현할 때는 결과 문서의 값을 그대로 쓴다
echo "$BASE_TS"
```

#### 6-4-2. 실행

빈 DB(7번 초기화 → 4번 앱 기동으로 Flyway V1~V27 적용 → 앱 종료)에서 00 → 10 → 20 순서로 실행한다. 앱은 꺼 둔다(6-1과 같은 이유).

```bash
export BASE_TS   # 6-4-1
time bash loadtest/scripts/measure-lock.sh bash -c '
  set -e
  for f in 00_common 10_feed 20_notification; do
    echo "[$(date +%T)] $f"
    docker compose -f loadtest/docker-compose.yml exec -T postgres \
      psql -U tikitak -d tikitak -v salt=232 -v base_ts="$BASE_TS" -f - < loadtest/sql/growth/$f.sql
  done
  echo "[$(date +%T)] done"'
```

- `-v teams=N`(00만): 팀 수(기본 15000). `-v salt=N`: 세 파일 같은 값(기본 232).
- 각 파일은 대상 테이블에 행이 있으면 아무것도 넣지 않고 멈춘다. 한 트랜잭션 안에서만 `work_mem=128MB`, `session_replication_role=replica`(FK 트리거 끔)를 쓰고, 커밋 뒤 `VACUUM (ANALYZE)`와 FK 고아·무결성 검사를 출력한다(6-1과 같은 방식).
- 00은 한 팀에 같은 회원이 두 번 들어가면(게스트 대체 회원도 같은 팀인 경우, 확률이 아주 낮다) 멈춘다. 그때는 salt를 바꾼다.

#### 6-4-3. 확인 쿼리

계약 완료 조건을 한 번에 확인한다. 각 줄의 `\echo`에 기준을 적었다. 마지막 "지문"은 테이블별 행 수와 행 해시 합이고, 같은 salt·base_ts로 두 번 넣은 결과를 비교할 때 쓴다(행 해시 합이 같으면 모든 컬럼 값이 같다고 본다).

```bash
docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -v base_ts="$BASE_TS" -f - <<'SQL' \
  | tee loadtest/results/raw/growth-check-$(date +%Y%m%d-%H%M%S).txt
\set ON_ERROR_STOP on
SET TIME ZONE 'Asia/Seoul';
\echo '== 팀·회원 (teams = 15000, one_member_teams = 0, two_team_member_ratio 0.03~0.07)'
SELECT
  (SELECT count(*) FROM team) AS teams,
  (SELECT count(*) FROM member) AS members,
  (SELECT count(*) FROM team_member) AS team_members,
  (SELECT count(*) FROM (SELECT team_id FROM team_member GROUP BY team_id HAVING count(*) = 1) x) AS one_member_teams,
  (SELECT round(avg((c = 2)::int), 4) FROM (SELECT count(*) AS c FROM team_member GROUP BY member_id) x) AS two_team_member_ratio;
\echo '== 팀원 수 구간 비율 (목표 ±0.02)'
SELECT bucket, count(*) AS teams, round(count(*)::numeric / sum(count(*)) OVER (), 4) AS ratio,
  CASE bucket WHEN '2-3' THEN 0.10 WHEN '4-5' THEN 0.20 WHEN '6-8' THEN 0.45 WHEN '9-12' THEN 0.25 ELSE 0 END AS target
FROM (SELECT CASE WHEN c = 1 THEN '1' WHEN c <= 3 THEN '2-3' WHEN c <= 5 THEN '4-5' WHEN c <= 8 THEN '6-8' ELSE '9-12' END AS bucket
      FROM (SELECT team_id, count(*) AS c FROM team_member GROUP BY team_id) x) y
GROUP BY bucket ORDER BY bucket;
\echo '== 피드 (zero_feed_teams = 0, 나이 6개월 이상 팀 피드 수/나이(월): p50 4~6, p90 13~19, max <= 23)'
WITH c AS (
  SELECT t.id, count(f.id) AS n,
    extract(epoch FROM ((:'base_ts')::timestamp - t.created_at)) / 86400.0 / 30.4375 AS age_months
  FROM team t LEFT JOIN feed f ON f.team_id = t.id GROUP BY t.id)
SELECT
  (SELECT count(*) FROM feed) AS feeds,
  count(*) FILTER (WHERE n = 0) AS zero_feed_teams,
  count(*) FILTER (WHERE age_months >= 6) AS teams_6m,
  round((percentile_cont(0.5) WITHIN GROUP (ORDER BY n / age_months) FILTER (WHERE age_months >= 6))::numeric, 2) AS p50_rate_6m,
  round((percentile_cont(0.9) WITHIN GROUP (ORDER BY n / age_months) FILTER (WHERE age_months >= 6))::numeric, 2) AS p90_rate_6m,
  round((max(n / age_months) FILTER (WHERE age_months >= 6))::numeric, 3) AS max_rate_6m,
  max(n) AS max_feeds_per_team
FROM c;
\echo '== 피드 내용 (place_ratio 0.45~0.55, daily_ratio_since_2025 0.15~0.25, 나머지 0, max_comments <= 17)'
SELECT
  (SELECT round(avg((place_id IS NOT NULL)::int), 4) FROM feed) AS place_ratio,
  (SELECT round(avg((question_id IS NOT NULL)::int), 4) FROM feed WHERE created_at >= DATE '2025-01-01') AS daily_ratio_since_2025,
  (SELECT coalesce(max(c), 0) FROM (SELECT count(*) AS c FROM feed_comment GROUP BY feed_id) x) AS max_comments,
  (SELECT count(*) FROM feed f WHERE NOT EXISTS (
     SELECT 1 FROM feed_tag t WHERE t.feed_id = f.id AND t.team_member_id = f.team_member_id)) AS feeds_without_author_tag,
  (SELECT count(*) FROM (SELECT 1 FROM feed_image GROUP BY feed_id, order_index HAVING count(*) > 1) x) AS dup_image_order,
  (SELECT count(*) FROM feed WHERE question_id IS NOT NULL AND daily_answer_active_key IS DISTINCT FROM
     team_id || ':' || team_member_id || ':' || question_id || ':' || to_char(question_answer_date, 'YYYY-MM-DD')) AS bad_daily_key,
  (SELECT count(*) FROM feed WHERE deleted_at IS NOT NULL) AS soft_deleted;
\echo '== 알림 (zero_member_ratio 0.27~0.33, avg_per_member 85~115, max <= 1300, daily_opened = 0)'
SELECT
  (SELECT count(*) FROM notification) AS notifications,
  round((SELECT count(*) FROM member m WHERE NOT EXISTS (SELECT 1 FROM notification n WHERE n.member_id = m.id))::numeric
    / (SELECT count(*) FROM member), 4) AS zero_member_ratio,
  round((SELECT count(*) FROM notification)::numeric / (SELECT count(*) FROM member), 2) AS avg_per_member,
  (SELECT max(c) FROM (SELECT count(*) AS c FROM notification GROUP BY member_id) x) AS max_per_member,
  (SELECT count(*) FROM notification WHERE type = 'DAILY_QUESTION_OPENED') AS daily_opened;
\echo '== 알림 읽음 (unread_recent30_lift >= 2, recent30_read_ratio_stddev >= 0.15)'
-- unread_recent30_lift = (안 읽은 알림 중 30일 이내 비중) / (전체 알림 중 30일 이내 비중)
-- recent30_read_ratio_stddev = 30일 이내 알림이 10건 이상인 회원(recent30_members명)의 30일 이내 읽음 비율 표준편차
WITH s AS (
  SELECT
    count(*) FILTER (WHERE is_read) AS read_notifications,
    avg((created_at >= (:'base_ts')::timestamp - interval '30 days')::int) FILTER (WHERE NOT is_read) AS unread_recent30_share,
    avg((created_at >= (:'base_ts')::timestamp - interval '30 days')::int) AS all_recent30_share
  FROM notification),
r AS (
  SELECT member_id, avg(is_read::int) AS ratio
  FROM notification
  WHERE created_at >= (:'base_ts')::timestamp - interval '30 days'
  GROUP BY member_id HAVING count(*) >= 10)
SELECT
  s.read_notifications,
  round(s.unread_recent30_share, 4) AS unread_recent30_share,
  round(s.all_recent30_share, 4) AS all_recent30_share,
  round(s.unread_recent30_share / nullif(s.all_recent30_share, 0), 3) AS unread_recent30_lift,
  (SELECT count(*) FROM r) AS recent30_members,
  (SELECT round(stddev_pop(ratio)::numeric, 4) FROM r) AS recent30_read_ratio_stddev
FROM s;
\echo '== FK 고아 (모두 0)'
SELECT
  (SELECT count(*) FROM team_member tm WHERE NOT EXISTS (SELECT 1 FROM team t WHERE t.id = tm.team_id)
     OR NOT EXISTS (SELECT 1 FROM member m WHERE m.id = tm.member_id)) AS team_member_fk,
  (SELECT count(*) FROM member m WHERE NOT EXISTS (SELECT 1 FROM team t WHERE t.id = m.active_team_id)) AS member_active_team_fk,
  (SELECT count(*) FROM feed f WHERE NOT EXISTS (SELECT 1 FROM team t WHERE t.id = f.team_id)
     OR NOT EXISTS (SELECT 1 FROM team_member tm WHERE tm.id = f.team_member_id)
     OR (f.place_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM place p WHERE p.id = f.place_id))
     OR (f.question_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM question q WHERE q.id = f.question_id))) AS feed_fk,
  (SELECT count(*) FROM feed_image i WHERE NOT EXISTS (SELECT 1 FROM feed f WHERE f.id = i.feed_id)) AS image_fk,
  (SELECT count(*) FROM feed_tag t WHERE NOT EXISTS (SELECT 1 FROM feed f WHERE f.id = t.feed_id)
     OR NOT EXISTS (SELECT 1 FROM team_member tm WHERE tm.id = t.team_member_id)) AS tag_fk,
  (SELECT count(*) FROM feed_reaction r WHERE NOT EXISTS (SELECT 1 FROM feed f WHERE f.id = r.feed_id)
     OR NOT EXISTS (SELECT 1 FROM team_member tm WHERE tm.id = r.team_member_id)) AS reaction_fk,
  (SELECT count(*) FROM feed_comment c WHERE NOT EXISTS (SELECT 1 FROM feed f WHERE f.id = c.feed_id)
     OR NOT EXISTS (SELECT 1 FROM team_member tm WHERE tm.id = c.team_member_id)
     OR NOT EXISTS (SELECT 1 FROM feed_image i WHERE i.id = c.feed_image_id)) AS comment_fk,
  (SELECT count(*) FROM notification n WHERE NOT EXISTS (SELECT 1 FROM member m WHERE m.id = n.member_id)
     OR NOT EXISTS (SELECT 1 FROM team t WHERE t.id = n.team_id)
     OR NOT EXISTS (SELECT 1 FROM feed f WHERE f.id = n.feed_id)
     OR NOT EXISTS (SELECT 1 FROM team_member tm WHERE tm.id = n.actor_team_member_id)) AS notification_fk;
\echo '== 결정성 비교용 지문 (두 번 넣은 결과가 같아야 한다)'
SELECT * FROM (
SELECT 'team' AS t, count(*) AS rows, sum(hashtextextended(x::text, 0)) AS fp FROM team x
UNION ALL SELECT 'member', count(*), sum(hashtextextended(x::text, 0)) FROM member x
UNION ALL SELECT 'team_member', count(*), sum(hashtextextended(x::text, 0)) FROM team_member x
UNION ALL SELECT 'place', count(*), sum(hashtextextended(x::text, 0)) FROM place x
UNION ALL SELECT 'feed', count(*), sum(hashtextextended(x::text, 0)) FROM feed x
UNION ALL SELECT 'feed_image', count(*), sum(hashtextextended(x::text, 0)) FROM feed_image x
UNION ALL SELECT 'feed_tag', count(*), sum(hashtextextended(x::text, 0)) FROM feed_tag x
UNION ALL SELECT 'feed_reaction', count(*), sum(hashtextextended(x::text, 0)) FROM feed_reaction x
UNION ALL SELECT 'feed_comment', count(*), sum(hashtextextended(x::text, 0)) FROM feed_comment x
UNION ALL SELECT 'notification', count(*), sum(hashtextextended(x::text, 0)) FROM notification x
UNION ALL SELECT 'notification_read', count(*), NULL FROM notification WHERE is_read
) x ORDER BY t;
SQL
```

#### 6-4-4. 결정성 확인 (소규모 2회)

전체 규모를 두 번 넣는 대신 `teams=1000`으로 같은 salt·base_ts를 두 번 넣어 6-4-3 출력을 비교한다. 두 번째 전에는 시드 테이블만 비운다(question·flyway_schema_history는 남는다. `refresh_token` 등 member를 참조하는 빈 테이블 때문에 `CASCADE`가 필요하다).

비우기 전에 이 폴더의 DB인지 확인하고, 다르면 아무것도 지우지 않고 멈춘다(`scripts/run-batch-measure.sh`의 확인과 같은 방식). `.env`에서 `LOADTEST_PROJECT`가 빠지면 `.env` 값과 compose 이름이 둘 다 기본값 `tikitak-loadtest`로 풀려 이름 비교만으로는 다른 폴더(#217) DB를 비울 수 있으므로, 기본값을 거부하고 postgres 컨테이너의 `working_dir` 라벨도 본다. 저장소 루트에서 Git Bash로 실행한다.

```bash
bash loadtest/scripts/measure-lock.sh bash -c '
  set -euo pipefail
  norm() { tr -d "\r" | tr "\\\\" "/" | sed "s#/*\$##" | tr "[:upper:]" "[:lower:]"; }
  env_project="$(sed -n "s/^LOADTEST_PROJECT=//p" loadtest/.env | tr -d "\r" | tail -n 1)"
  config_name="$(docker compose -f loadtest/docker-compose.yml config | tr -d "\r" | sed -n "s/^name: //p" | head -n 1)"
  if [ -z "$env_project" ] || [ "$env_project" = tikitak-loadtest ] || [ "$config_name" != "$env_project" ]; then
    echo "멈춤: compose name($config_name)과 .env LOADTEST_PROJECT($env_project)가 다르거나 기본값이다(10-1, 10-3)" >&2; exit 2
  fi
  pg_workdir="$(docker inspect -f "{{index .Config.Labels \"com.docker.compose.project.working_dir\"}}" "$env_project-postgres" | norm)"
  this_dir="$( (pwd -W 2>/dev/null || pwd) | norm)/loadtest"
  if [ -z "$pg_workdir" ] || [ "$pg_workdir" != "$this_dir" ]; then
    echo "멈춤: $env_project-postgres 는 다른 폴더의 compose로 만든 컨테이너다(working_dir=$pg_workdir, 이 폴더=$this_dir)" >&2; exit 2
  fi
  docker compose -f loadtest/docker-compose.yml exec -T postgres psql -U tikitak -d tikitak -v ON_ERROR_STOP=1 -c \
    "TRUNCATE notification, feed_comment, feed_reaction, feed_tag, feed_image, feed, place, team_member, member, team RESTART IDENTITY CASCADE"'
```

비교가 끝나면 같은 방법으로 비우고 전체 규모(`teams=15000`)를 한 번 넣는다.

#### 6-4-5. k6 대상 추출 (growth)

```bash
bash loadtest/scripts/measure-lock.sh bash -c 'docker compose -f loadtest/docker-compose.yml exec -T postgres \
  psql -U tikitak -d tikitak -At -v deep_teams=30 -v deep_positions=100,400,700 -v heavy_min=1000000 -v big_top_places=0 \
  -f - < loadtest/sql/30_targets.sql > loadtest/k6/data/targets.json'
bash loadtest/scripts/extract-comment-feeds.sh
```

growth에는 큰 팀과 댓글 많은 피드가 없으므로 k6는 `PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0`으로 돌린다(8-3 k6 env). 예: `PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0 bash loadtest/scripts/run-measure.sh mixed`.

#### 6-4-6. 실행 기록

소규모 결정성 확인(2026-11-27, `teams=1000`, `salt=232`, `base_ts=2026-11-27T17:00:00`). 두 번 모두 빈 시드 테이블에서 실행했다(1회차: pgdata 재생성 + Flyway 26건 직후, 2회차: 위 TRUNCATE 직후). 시간은 원시 파일 `results/raw/growth-small{1,2}-timing.txt`(파일별 시작·끝 시각, `date +%s` 차이)다.

| 항목 | 1회차 | 2회차 |
|---|---|---|
| 00 / 10 / 20 / 확인 쿼리 | 2초 / 31초 / 18초 / 8초 | 3초 / 25초 / 17초 / 8초 |
| 6-4-3 출력 | `growth-small1-check.txt` | `growth-small2-check.txt` (1회차와 줄 정렬 후 같음. 지문 표만 줄 순서가 달랐고 이후 `ORDER BY t`를 붙였다) |

1회차 6-4-3 값(`growth-small1-check.txt`): 팀 1,000, 회원 6,464, team_member 6,834, 두 팀 소속 회원 0.0572, 1명 팀 0. 팀원 수 구간 2-3 0.100 / 4-5 0.200 / 6-8 0.468 / 9-12 0.232. 피드 119,034, 피드 0건 팀 0, 나이 6개월 이상 팀 845개의 피드 수/나이(월) p50 4.65 / p90 14.93 / 최대 23.000. 장소 0.5004, 2025-01-01 이후 데일리 0.2051, 댓글 최대 17, 작성자 태그 없음·이미지 순서 중복·데일리 key 오류·soft delete 0. 알림 634,678, 0건 회원 0.2994, 회원당 평균 98.19, 최대 1,300, `DAILY_QUESTION_OPENED` 0. 읽음: 안 읽은 알림 중 30일 이내 0.4170 ÷ 전체 알림 중 30일 이내 0.1229 = 3.393(기준 2 이상), 30일 이내 알림 10건 이상 회원 1,586명의 30일 이내 읽음 비율 표준편차 0.2814(기준 0.15 이상). 두 값은 확인 쿼리를 지금 형태로 바꾼 뒤 2회차 DB에서 다시 뽑았다(`growth-check-20261127-171952.txt`). FK 고아 0.

처음 확인 쿼리의 두 읽음 기준(회원별 전체 읽음 비율 표준편차 ≥ 0.15: 0.1132, 안 읽은 알림 중 30일 이내 > 0.5: 0.4170)은 알림 시각이 3년에 균등한 이 분포에서 읽음 규칙 수치를 어떻게 잡아도 동시에 맞출 수 없어서, 2026-11-27 사람 결정으로 위 두 기준으로 바꿨다(분포·규칙은 그대로, 계약 완료 조건 참고).

**전체 규모** (2026-11-27, `teams=15000`, `salt=232`, **`base_ts=2026-11-27T17:00:00`**). 소규모 2회차 DB를 6-4-4의 TRUNCATE로 비운 뒤 한 번 넣었다(Flyway 26건은 같은 날 17:11 pgdata 재생성 직후 적용). 이 측정 DB의 시드다.

| 항목 | 값 | 출처 |
|---|---|---|
| 00 / 10 / 20 | 21초 / 7분 26초(446초) / 5분 36초(336초). 세 파일 elapsed 합 803초(13분 23초). 벽시계 구간은 00 시작 17:20:14 ~ 20 끝 17:33:38 = 13분 24초(파일 사이 대기 포함) | `results/raw/growth-full-timing.txt` |
| 6-4-3 확인 쿼리 | 2분 58초(178초) | 〃 (17:33:38 ~ 17:36:36) |
| 30_targets(growth 변수) / `extract-comment-feeds.sh` | 8초 / 5초 | `results/raw/growth-full-targets.txt` |
| DB 크기 | 6,565MB (`pg_database_size`) | `results/raw/growth-full-dbsize.txt` |

6-4-3 값(`results/raw/growth-full-check.txt`, 각 시드 파일 출력은 `growth-full-{00_common,10_feed,20_notification}.txt`):

| 조건 | 기준 | 값 |
|---|---|---|
| 팀 / 1명 팀 | 15,000 / 0 | 15,000 / 0 |
| 팀원 수 구간 2-3 / 4-5 / 6-8 / 9-12 | 0.10 / 0.20 / 0.45 / 0.25 ±0.02 | 0.0987 / 0.1991 / 0.4523 / 0.2499 |
| 회원 / team_member / 두 팀 소속 회원 | 3~7% | 98,850 / 104,032 / 0.0524 |
| 피드 / 피드 0건 팀 | 0 | 1,824,108 / 0 (팀당 최대 826) |
| 나이 6개월 이상 팀(12,476개) 피드 수/나이(월) p50 / p90 / 최대 | 4~6 / 13~19 / ≤23 | 4.78 / 15.71 / 23.000 |
| 장소 있는 피드 / 2025-01-01 이후 데일리 | 0.45~0.55 / 0.15~0.25 | 0.5001 / 0.2040 (데일리 322,961건) |
| 댓글 최대 / 작성자 태그 없음 / 이미지 순서 중복 / 데일리 key 오류 / soft delete | ≤17 / 0 / 0 / 0 / 0 | 17 / 0 / 0 / 0 / 0 |
| place / 쓰인 place / feed_image / feed_tag / feed_reaction / feed_comment | — | 50,000 / 49,913 / 2,873,923 / 2,863,678 / 3,599,221 / 5,926,655 |
| 알림 / 0건 회원 / 회원당 평균 / 최대 / `DAILY_QUESTION_OPENED` | 27~33% / 85~115 / ≤1,300 / 0 | 9,781,873 / 0.2993 / 98.96 / 1,300 / 0 |
| 읽음 알림 | — | 8,606,252 |
| 안 읽은 알림 30일 이내 비중 ÷ 전체 30일 이내 비중 | ≥ 2 | 0.4241 ÷ 0.1277 = 3.321 |
| 30일 이내 알림 10건 이상 회원(24,305명)의 30일 이내 읽음 비율 표준편차 | ≥ 0.15 | 0.2773 |
| FK 고아(team_member, member.active_team, feed, image, tag, reaction, comment, notification) | 0 | 모두 0 |
| type 비율 | — | FEED_COMMENT 0.354, FEED_UPLOADED 0.243, DAILY_QUESTION_UPLOADED 0.161, FEED_TAGGED 0.139, FEED_COMMENT_REPLIED 0.104 (`growth-full-20_notification.txt`) |

`targets.json`(6-4-5 변수, `deep_teams=30`): 21,796,218바이트(약 21MB. 콘솔 확인(`ls -l`), 원시 파일 없음), 팀 15,000(isBig 0), 장소 항목 314,965개(장소 없는 팀 168), 회원 98,850, `commentHeavyFeeds` 0, `deepCursors` 90(위치 100·400·700 각 30). `comment-feeds.json`: 2,950,875바이트, 팀 15,000. 출처 `results/raw/growth-full-targets.txt`(`comment-feeds.json` 크기는 `extract-comment-feeds.sh` 출력 줄, 항목 수는 node로 센 값).

**스모크** (2026-11-27 17:38~17:41, 앱 1대, `PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0 PREWARM_DURATION=30s WARMUP=10s DURATION=1m`, `run-measure.sh mixed`, RUN_ID `20261127-173815`). 동작 확인용이라 판정에 쓰지 않는다.

| 항목 | 값 | 출처 |
|---|---|---|
| 요청 / 4xx·5xx(`http_req_failed`) / checks | 4,172건 / 0건 / 9,180 통과·0 실패 (셋 다 mixed 안 10초 웜업 시나리오 포함 전체) | `20261127-173815-mixed-k6-summary.json` |
| `pick_failures` | 0 (측정 전 웜업도 0) | 〃 `meta.pickFailures`, `-prewarm-k6.log` |
| 토큰 서명 | 4,171회(VU별 캐시 합) | 〃 `meta.tokensSigned` |
| k6 메모리(작업 집합) | 측정 전 웜업 k6 최대 770,848KB, 본 k6 최대 748,380KB(각각 약 750MB) | `growth-smoke-k6mem.csv` (`tasklist`를 1초 쉬고 다시 부르는 루프라 실제 기록 간격은 같은 k6 프로세스 안 2~6초, 두 k6 프로세스 사이 13초. 31샘플) |
| 지연 | 모든 API P95 6.7~7.3초, `dropped_iterations` 2,029, Hikari active 최대 10·pending 최대 190 | `-k6.log`, `-hikari.csv`(48샘플, pending>0 29샘플) |
| 외부 부하 | `CONTAMINATION: POSSIBLE`(외부 프로세스 평균 2.83 CPU), 호스트 여유 메모리 시작 1,059MB / 끝 1,299MB | `-contamination.txt` |

스모크의 지연은 버퍼 캐시가 거의 빈 상태(웜업 30초, DB 6.5GB)에서 100 RPS를 건 결과라 측정값으로 쓰지 않는다. 같은 구간 `pg_stat_statements` 실행 시간 합은 117초(`-pgss.txt`, reset 뒤 전체)로, Hikari 샘플 구간(17:39:19 ~ 17:40:47 k6 끝, 약 88초) 평균 커넥션 약 1.3개분이다. pending이 쌓인 구간(29샘플)에 active 10이 찬 것보다 훨씬 작다. 앱 쪽 대기인지(호스트 여유 메모리 약 1GB, k6 약 750MB) 결과 문서 측정에서 2분 웜업 뒤 다시 본다(원인 미확인).
`CONTAMINATION: POSSIBLE`에는 이전 측정(#220 5쌍, 이 스모크 1쌍)의 외부 부하 샘플러가 남긴 `docker stats`/awk 프로세스가 섞였을 수 있다(스모크 뒤 오케스트레이터가 모두 종료했다. 스크립트는 이번 범위 밖이라 고치지 않았다).
2026-11-28 결과 문서 측정(2분 웜업 뒤)에서는 이 7초가 재현되지 않았다. 측정 결과와 남은 `docker stats` 누수는 [results/2026-11-28-growth-baseline.md](results/2026-11-28-growth-baseline.md) 1절에 있다.


### 7. 초기화

```bash
# 앱을 먼저 끈다 (Ctrl+C 또는 kill)
dc="docker compose -f loadtest/docker-compose.yml"
project="$($dc config | sed -n 's/^name: //p')"   # 10-3: 이 폴더의 LOADTEST_PROJECT인지 확인한다
$dc down                                          # 컨테이너만 지운다. 볼륨은 남는다
docker volume rm "$project-pgdata"               # DB만 비운다. Prometheus·Grafana 볼륨은 남는다
$dc up -d --wait
```

DB를 다시 시드할 때는 `pgdata` 볼륨만 지운다. `down -v`는 Prometheus·Grafana 볼륨(`<프로젝트>-prometheus`, `<프로젝트>-grafana`)까지 지워 지난 측정의 시계열이 사라지므로(#217, #215에서 두 번 겪음), 측정 환경 전체를 버릴 때만 쓴다. 그때도 비교에 쓸 그래프는 먼저 9-3대로 스크린샷을 남긴다.
같은 PC의 다른 작업 폴더도 이 환경을 쓰면 볼륨을 지우기 전에 10-3대로 프로젝트 이름을 확인한다.
다시 `up -d` 하면 빈 DB가 뜨고, 앱을 기동하면 Flyway가 V1~V27을 처음부터 적용한다(4번부터 다시).

### 8. 측정 (#217)

개선 전후 측정 결과: 지도 핀 인덱스(#220) [results/2026-11-26-map-pins-index.md](results/2026-11-26-map-pins-index.md). 성장 시드 베이스라인(#232): [results/2026-11-28-growth-baseline.md](results/2026-11-28-growth-baseline.md).

명령은 저장소 루트에서 Git Bash로 실행한다. 앱이 떠 있어야 한다(4·5번). k6는 v2.2.0에서 확인했다.

#### 8-0. 규칙: 앱 기동 후 매 측정 전 2분 웜업

**측정할 때마다 그 직전에 mixed 비중으로 2분 웜업을 한다.** `run-measure.sh`가 기본으로 한다.

- 이유: 앱 기동이나 시드 직후 첫 측정은 Postgres 버퍼 캐시와 JVM(JIT, 커넥션, Hibernate 메타데이터)이 비어 있어, 같은 API가 이후보다 수십 배 느렸다. 2026-11-24 스모크에서 solo `map_pins`가 첫 실행 P95 12,489ms, 캐시가 찬 뒤 960ms였고, solo `feed_by_place`는 1,933ms → 156ms, `best_attendance`는 4,539ms → 70ms였다. 웜업 없이 재면 실행 순서가 결과를 정한다.
- 무엇을: mixed와 같은 요청 비중으로 100 RPS × 2분(`PREWARM_RATE`, `PREWARM_DURATION`). solo·ramp 측정 전에도 mixed 비중으로 한다(한 API만 데우면 다른 API의 캐시 상태가 측정마다 달라진다).
- 언제 끝나나: 웜업 k6가 끝난 뒤, 앱에 남은 요청(처리 중 HTTP 요청, Hikari active·pending)이 3초 연속 0이 될 때까지 기다린 다음 `pg_stat_statements` reset과 Hikari 샘플러를 시작한다. 그래서 웜업 요청은 `-pgss.*`, `-hikari.csv`, 본 측정 지연에 섞이지 않는다. `PREWARM_DRAIN_TIMEOUT`(기본 180초) 안에 비지 않으면 측정을 중단한다.
- 콜드 상태에서 100 RPS 웜업은 앱이 감당하지 못해 지연이 10초를 넘고 `dropped_iterations`가 생긴다(20초 웜업 스모크에서 약 1,200~1,500건). 데우는 것이 목적이라 정상이다. 웜업 결과(`<RUN_ID>-prewarm-k6.log`, `-prewarm-k6-summary.json`)는 판정에 쓰지 않는다.
- 끄기: `PREWARM_DURATION=0`(또는 `off`). 같은 앱 기동에서 방금 웜업과 측정을 했고 바로 이어 재는 경우에만 끈다. 끄면 결과 문서에 적는다.
- mixed 모드 안의 1분 웜업(20 RPS, `scenario:warmup`)은 이 규칙과 별개로 그대로 있다. mixed의 `pg_stat_statements`에는 이 1분이 들어간다(8-5).

#### 8-1. 준비

```bash
# 6-2의 targets.json이 있어야 한다. 그다음 댓글 요청 대상을 뽑는다(약 1초, 약 380KB)
bash loadtest/scripts/extract-comment-feeds.sh
```

`comment-feeds.json`은 팀마다 피드 목록 첫 페이지에 보이는 최신 피드 20개의 ID다. `targets.json`에는 댓글 많은 피드만 있어서 따로 뽑는다.
k6 `setup()`에서 API로 가져오지 않는 이유는, solo 측정의 `pg_stat_statements`에 피드 목록 쿼리가 섞이지 않게 하려는 것이다.

#### 8-2. 요청 구성 (`k6/read-api-baseline.js`)

| `api` 태그 | 요청 | 비중 | 대상 고르기 |
|---|---|---|---|
| `map_pins` | `GET /api/v1/teams/{teamId}/map/pins` | 20% | 팀 |
| `feed_by_place` | `GET /api/v1/teams/{teamId}/feeds?placeId=<externalPlaceId>` | 20% | 팀 → 그 팀 장소 중 피드 수에 비례해 하나(큰 팀은 상위 100개 장소 안에서) |
| `feed_first` | `GET /api/v1/teams/{teamId}/feeds` | 15% | 팀 |
| `feed_deep` | `GET /api/v1/teams/{teamId}/feeds?cursor=<deepCursor>` | 5% | `deepCursors` 9개 중 하나(큰 팀만 있다) |
| `best_attendance` | `GET /api/v1/teams/{teamId}/home/best-attendance` | 5% | 팀 |
| `comments` | `GET /api/v1/teams/{teamId}/feeds/{feedId}/comments` | 10% | 20%는 댓글 많은 피드(500~2,000개, `commentHeavyFeeds`), 80%는 팀 → 그 팀 최신 피드 20개 중 하나 |
| `notifications` | `GET /api/v1/me/notifications` | 10% | 팀 → 회원. `teamId` 없이 회원 전체 알림 |
| `unread_count` | `GET /api/v1/me/notifications/unread-count` | 15% | 팀 → 회원. `teamId` 없이 |

- 위 표는 기본값(`PICK=team`, `BIG_TEAM_RATIO=0.3`, `HEAVY_COMMENT_RATIO=0.2`, 8-3 k6 env)일 때다. "팀"은 30% 확률로 큰 팀 3개 중 하나, 70%는 일반 팀 2,000개 중 하나다. 회원은 고른 팀의 멤버 중 무작위다. 댓글 많은 피드와 깊은 커서는 그 피드의 팀 멤버 중에서 고른다(댓글 많은 피드는 약 30%가 큰 팀이다).
- `size`, `type` 등 나머지 쿼리 파라미터는 보내지 않는다(서버 기본값: 페이지 20건).
- 댓글 많은 피드를 20%로 둔 이유: 실제 비율(피드의 0.1%)로 두면 측정 5분 동안 몇 건만 나와 그 경로의 지연이 보이지 않는다. 반대로 절반 이상이면 댓글 API 지연이 이 피드들로만 정해진다. 두 경우가 모두 P95에 드러나도록 고른 값이다.
- 요청마다 `tags: {api, name}`을 붙인다(`name`은 경로 템플릿이라 URL별 시계열이 늘지 않는다). ramp에서는 `stage` 태그도 붙는다.
- check: 상태 200, 응답 `success == true`, `feed_by_place`는 `data.items`가 1건 이상. 200이 아니면 응답 앞부분을 경고 로그로 남긴다(`LOG_ERRORS=0`이면 끈다).

**토큰**: 각 VU가 회원의 첫 요청 때 `JWT_SECRET`으로 HS256 access token을 서명하고 VU 안에 캐시한다(모든 `PICK`. #232 전에는 `setup()`이 `targets.json`의 모든 회원에게 서명했다). 서명은 `http.get` 전에 하므로 `http_req_duration`에 들어가지 않는다. 서명 횟수는 요약의 `tokens_signed`·`meta.tokensSigned`(VU마다 따로 센 합)다. 형식은 `TokenService.createToken`과 같다.
header `{"alg":"HS256","typ":"JWT"}`, payload `{"sub":"<memberId>","type":"access","iat":..,"exp":..,"jti":"<uuid>"}`(만료 24시간), base64url 패딩 없음, 서명은 `crypto.hmac('sha256', secret, data, 'base64rawurl')`이다(k6 v2.2.0에서 `base64rawurl` 출력이 Java `Base64.getUrlEncoder().withoutPadding()`과 같은 것을 확인했다).
앱은 서명을 문자열로 비교하므로 인코딩이 다르면 401(AUTH009)이 난다. k6 시작부터 첫 요청까지(init과 setup 전원 서명 포함) 약 1.5초 걸렸다(2026-11-24, setup에서 서명하던 때).

#### 8-3. 모드

| 모드 | 실행기 | 기본값 | threshold |
|---|---|---|---|
| `mixed`(기본) | `warmup`: `constant-arrival-rate` 20 RPS 1분 → `measure`: `constant-arrival-rate` 100 RPS 5분(`startTime` = 웜업 시간). `preAllocatedVUs` 50, `maxVUs` 300 | `WARMUP=1m`, `DURATION=5m`, `RATE=100` | API별 `http_req_duration{scenario:measure,api:x}` `p(95)<300`, `http_req_failed{...}` `rate<0.01`, `checks{...}` `rate>0.99`, `dropped_iterations{scenario:measure}` `count==0`. 웜업은 `scenario:warmup`이라 판정에 섞이지 않는다 |
| `ramp` | `ramping-arrival-rate`. 단계마다 2분 유지, 단계 사이 10초는 선형 전환 | `RAMP_RATES=25,50,100,200,400`, `STAGE_DURATION=2m`, `TRANSITION=10s` | 단계별 `http_req_duration{stage:r025}` 등. 판정용이 아니라 요약에 단계별 P95를 남기려고 건다 |
| `solo` | `constant-arrival-rate` 한 API만 | `API=<태그>`, `RATE=20`, `DURATION=1m` | 그 API의 P95·실패율·check, `dropped_iterations` |

- ramp의 `stage` 태그는 시나리오 시작 기준 경과 시간으로 정한다. 유지 구간은 `r025`, `r050`, `r100`, `r200`, `r400`, 전환 구간은 `transition`이다. 전환 구간 요청은 단계별 지표에서 빠진다.
- ramp 전체 길이는 2분 × 5 + 10초 × 4 = 10분 40초다(그 뒤 gracefulStop 최대 30초).
- 공통 env: `BASE_URL`(API, 기본 `http://localhost:8080`), `MANAGEMENT_URL`(actuator, 기본 `http://localhost:8081`. setup의 health 확인), `MAX_VUS`(기본 300), `JWT_SECRET`(필수), `RUN_ID`, `SUMMARY_DIR`(기본 `loadtest/results/raw`).
- mixed 웜업 시나리오 env: `WARMUP`(기본 1m), `WARMUP_RATE`(기본 20), `WARMUP_ONLY=1`(웜업 시나리오만 돌리고 판정하지 않는다. `run-measure.sh`의 측정 전 웜업이 쓴다).
- 짧게 확인할 때는 `WARMUP=10s DURATION=30s`, `DURATION=10s`, `RAMP_RATES=5,10 STAGE_DURATION=10s TRANSITION=5s`처럼 줄이고, 측정 전 웜업도 `PREWARM_DURATION=20s`처럼 줄인다.

**k6 env: 대상 고르기** (#232). 기본값은 이 스트레스 시드용이고, 기본값일 때 요청 비중·threshold·시나리오와 대상 고르는 방식은 #217과 같다. `run-measure.sh`는 env를 그대로 넘기므로(k6는 시스템 env를 `__ENV`로 읽는다) 앞에 붙여 실행한다. 예: `PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0 bash loadtest/scripts/run-measure.sh mixed`.

| env | 기본값 | 뜻 |
|---|---|---|
| `PICK` | `team` | `team`: 팀을 먼저 고르고(`BIG_TEAM_RATIO` 확률로 큰 팀) 그 팀 회원 중 하나(8-2 표). `member`(growth 시드용): 회원 전체에서 균등하게 하나, 두 팀 소속이면 그중 한 팀. 회원→팀은 `targets.json`의 `teams[].members`로 만든다 |
| `BIG_TEAM_RATIO` | `0.3` | `PICK=team`에서 큰 팀을 고를 확률(0~1). `PICK=member`는 쓰지 않으므로 `0`이어야 한다(아니면 init에서 실패) |
| `HEAVY_COMMENT_RATIO` | `0.2` | `comments` 요청 중 `commentHeavyFeeds`를 고를 확률(0~1). 나머지는 팀 최신 피드 20개(`comment-feeds.json`) 중 하나 |

- `PICK=member`에서 고른 팀에 그 API의 대상이 없으면(`feed_by_place`: 장소 없는 팀, `comments`: 최신 피드 없는 팀) 회원부터 다시 고른다. 20번 안에 못 찾으면 요청하지 않고 에러로 센다: `pick_failures` 카운터(api 태그)를 올리고 `checks`에 `target picked` 실패를 하나 넣는다. 요약 stdout의 `pick_failures: N` 줄과 `meta.pickFailures`에 항상 나온다(`PICK=team`은 항상 0).
- 두 `PICK` 모두 `feed_deep`은 커서를 먼저 고르고, 댓글 많은 피드는 피드를 먼저 고른 뒤 그 팀 회원으로 요청한다.
- 비율이 0보다 큰데 대상 배열이 비어 있으면 `setup()`이 원인을 모두 출력하고 실패한다(종료 코드 107). 검사하는 것: `PICK=team`의 큰 팀(`BIG_TEAM_RATIO > 0`)·일반 팀(`< 1`), `PICK=member`의 회원, `comments`를 요청할 때 `commentHeavyFeeds`(`HEAVY_COMMENT_RATIO > 0`), `feed_deep`을 요청할 때 `deepCursors`. solo는 그 API에 필요한 것만 본다. 실패해도 `handleSummary`는 돌아 요약 표(요청 0건)와 `thresholds: all passed`가 찍히므로 종료 코드와 `level=error` 줄로 판단한다.
- `meta`에 실제로 쓴 `pick`, `bigTeamRatio`, `heavyCommentRatio`, `maxPickAttempts`, `pickFailures`, `targets`(배열별 개수)를 기록한다.
- `targets.json`을 만드는 `30_targets.sql`의 변수는 6-2 표에 있다.

#### 8-4. 실행

```bash
bash loadtest/scripts/run-measure.sh mixed
bash loadtest/scripts/run-measure.sh ramp
bash loadtest/scripts/run-measure.sh solo map_pins     # API 태그 하나
PREWARM_DURATION=20s DURATION=10s bash loadtest/scripts/run-measure.sh solo comments   # 짧은 동작 확인용
```

`run-measure.sh`는 다음을 차례로 한다. `JWT_SECRET`이 env에 없으면 `loadtest/.env`에서 읽는다.

0. PC 공용 잠금(10-4)을 잡는다. 다른 작업 폴더가 측정·시드 중이면 끝날 때까지 기다린다. 이미 `measure-lock.sh` 안에서 불렸으면 다시 잡지 않는다
1. 앱 `$MANAGEMENT_URL/actuator/health`(기본 8081)와 입력 JSON 확인
2. 외부 부하 샘플러(10-5)를 시작한다. 호스트 샘플러가 준비될 때까지(10초 안팎) 기다린다
3. 측정 전 웜업(8-0): mixed 비중 k6(`WARMUP_ONLY=1`)를 돌리고, 앱에 남은 요청이 끝날 때까지 기다린다
4. `pg_stat_statements_reset()`
5. Hikari 샘플러를 백그라운드로 시작(`$MANAGEMENT_URL/actuator/prometheus`)
6. `k6 run --quiet loadtest/k6/read-api-baseline.js` (ramp는 `--out csv=...-k6-metrics.csv.gz`를 더한다)
7. Hikari 샘플러와 외부 부하 샘플러 종료(외부 부하 요약 출력), `pg_stat_statements` 덤프
8. Hikari active/pending 최대값(ramp는 단계별로도) 출력, 마지막에 `CONTAMINATION: NONE | POSSIBLE | UNKNOWN`을 다시 출력하고 잠금 해제

2026-11-24 짧은 확인(`PREWARM_DURATION=20s DURATION=10s ... solo map_pins`)의 실제 순서(파일 시각과 샘플 시각): 웜업 k6 종료 20:09:19 → 남은 요청 대기 → reset·샘플러 첫 샘플 20:09:35(active 0, pending 0) → k6 setup 끝 20:09:36 → k6 종료 20:09:49 → 덤프 20:09:51.
대기를 넣기 전에는 웜업 k6가 끝난 뒤에도 앱에 웜업 요청이 남아, 샘플러 첫 샘플이 active 10·pending 190이었다.

종료 코드는 k6의 것이다(threshold를 넘으면 99). threshold를 넘어도 덤프까지 한다.

결과 파일은 `loadtest/results/raw/<RUN_ID>-<mode>[-api]-*`로 남는다(`RUN_ID` = 호스트 로컬 시각 `yyyyMMdd-HHmmss`).

| 파일 | 내용 |
|---|---|
| `-prewarm-k6.log` / `-prewarm-k6-summary.json` | 측정 전 웜업 결과(`<RUN_ID>-prewarm-*`). 판정에 쓰지 않는다 |
| `-k6-summary.json` | k6 `handleSummary` 결과. `meta`(모드, 시나리오, 비중, setup 끝 시각, ramp 일정)와 모든 지표(P95·P99 포함) |
| `-k6.log` | k6 stdout. 끝에 API별(ramp는 단계별도) count·avg·P95·P99·max·실패율·check 표 |
| `-hikari.csv` | `epoch_ms,time,active,pending,idle,max,acquire_count,acquire_sum_s,acquire_max_s,tomcat_busy,tomcat_current,tomcat_max`. 1초 간격. 앞 6열은 #217부터 같다. 뒤 6열은 #250에서 더했다: `acquire_count`·`acquire_sum_s`는 Hikari 커넥션 획득 대기의 앱 기동 뒤 누적값(구간 값은 두 샘플의 차이), `acquire_max_s`는 Micrometer 최근 구간(기본 2분, 감쇠)의 최대 대기 초, `tomcat_*`는 API 포트 커넥터(`http-nio-<API 포트>`)의 busy·current·max 스레드 수(`SERVER_TOMCAT_MBEANREGISTRY_ENABLED=true`가 아니면 비어 있다). 자세한 뜻은 `hikari-sampler.sh` 머리 주석 |
| `-pgss.csv` / `-pgss.txt` | `total_exec_time` 상위 50개 쿼리의 calls·rows·총/평균/최대 시간·공유 버퍼 hit/read·쿼리 전문(csv) / 합계와 표(txt) |
| `-stages.csv` | ramp만. 단계별 구간의 절대 시각(epoch ms) |
| `-k6-metrics.csv.gz` | ramp만. 요청 단위 원시 지표(단계별 `dropped_iterations` 시점 확인용) |
| `-contamination.txt` | 외부 부하 요약과 판정(10-5). 결과 문서에 판정 줄을 옮긴다 |
| `-load-host.csv` / `-load-docker.csv` / `-load-meta.txt` | 외부 부하 원시 기록(10-5) |

스크립트를 따로 쓸 수도 있다.

```bash
bash loadtest/scripts/pgss.sh reset
bash loadtest/scripts/pgss.sh dump loadtest/results/raw/<접두사> [N]       # 상위 N개(기본 50)
bash loadtest/scripts/hikari-sampler.sh loadtest/results/raw/<파일>.csv &  # 종료: kill <pid>
JWT_SECRET=... MODE=solo API=unread_count k6 run loadtest/k6/read-api-baseline.js
```

#### 8-5. 결과를 읽을 때

- **요청당 쿼리 수**(solo): `-pgss.csv`의 각 쿼리 `calls` ÷ k6 요청 수(`-k6.log` 표의 count). setup은 `/actuator/health`만 부르고 DB를 쓰는 API를 부르지 않는다. 앱 기동 직후에는 JDBC 메타데이터 조회(`SELECT c.oid, a.attnum, ...`)가 몇 번 섞일 수 있다.
- **mixed의 `pg_stat_statements`**는 웜업 시작 전에 초기화하므로 웜업 1분의 쿼리도 포함한다. P95 같은 지연 판정은 k6의 `scenario:measure` 값으로 한다.
- **캐시 상태**: 앱 기동이나 시드 직후 첫 실행은 Postgres 버퍼 캐시가 비어 있어, 같은 API가 이후 실행보다 몇 배~수십 배 느렸다(2026-11-24 스모크). 그래서 8-0의 측정 전 웜업을 한다. solo를 여러 개 이어서 돌릴 때도 실행 순서를 결과 문서에 적는다.
- **샘플러 빈 줄**: actuator를 8081로 분리한 뒤로는 API(8080) 스레드가 밀려도 샘플러가 응답을 받았다(2026-11-24 짧은 확인에서 pending 190 안팎인 구간에도 빈 샘플 0). 다만 호스트 CPU가 포화되면 여전히 2초 안에 못 받을 수 있다. 래퍼가 빈 샘플 수를 출력하고, 빈 구간의 pending은 알 수 없으므로 결과 문서에 그 사실을 같이 적는다.
- **k6도 같은 호스트의 CPU를 쓴다.** 요청 하나를 만들 때 무거운 일을 하면(예: SharedArray 전체를 훑는 것) 그 시간이 `http_req_blocked`·`http_req_connecting`과 지연에 섞인다. 의심되면 요약의 `iteration_duration`과 `http_req_duration`의 평균을 비교한다(정상이면 거의 같다).

### 9. 모니터링 (Prometheus·Grafana)

compose에 같이 뜬다(1번). 이 PC에서만 열린다(`127.0.0.1`).

| 무엇 | 주소 | 비고 |
|---|---|---|
| Grafana | http://localhost:53000 | 로그인 없이 보기 가능(익명 Viewer). 편집은 `admin` / `admin`(로컬 전용) |
| 대시보드 | http://localhost:53000/d/tikitak-loadtest-backend | Grafana 첫 화면(홈)도 이 대시보드다. 폴더 `loadtest` |
| Prometheus | http://localhost:59090 | 수집 대상: http://localhost:59090/targets (job `tikitak-loadtest`가 UP이어야 한다) |

- Prometheus는 컨테이너 안에서 `host.docker.internal:8081/actuator/prometheus`를 1초마다 수집한다. 포트는 `loadtest/.env`의 `MANAGEMENT_SERVER_PORT`(없으면 8081)를 따른다. 설정은 파일이 아니라 `docker-compose.yml`의 `configs.prometheus`에 있다(Prometheus 설정 파일은 env를 풀지 않아서). `extra_hosts: host.docker.internal:host-gateway`를 명시했다(2026-11-24 Windows Docker Desktop 29.9.2에서 UP 확인, 수집 1회 약 50ms. Linux Docker Engine에서는 확인하지 않았다).
- Grafana 데이터소스(`Prometheus (loadtest)`, uid `tikitak-loadtest-prometheus`)와 대시보드는 `grafana/provisioning/`이 자동으로 만든다. 화면에서 고친 대시보드는 저장되지 않는다. 바꾸려면 `grafana/dashboards/tikitak-backend-dashboard.json`을 고친다(30초마다 다시 읽는다).
- 데이터소스의 `timeInterval`을 1초로 둬서 패널의 `$__rate_interval`은 짧은 시간 범위에서 4초다(범위를 넓히면 `max(4×1s, $__interval + 1s)`로 커진다). 짧은 구간의 변화가 보이는 대신 그래프가 출렁인다.
- 측정 전 웜업(8-0)도 그래프에 나온다. 본 측정 구간은 9-2대로 고른다.

#### 9-1. 대시보드

운영용 대시보드(Grafana Cloud)를 로컬용으로 바꾼 복사본이다. 바꾼 것은 제목·uid, `ds` 변수 기본값(로컬 데이터소스), `Environment`(`$job`) 변수 기본값(`tikitak-loadtest`, Prometheus job 이름), 기본 시간 범위(최근 30분), 새로고침(5초), 태그(`loadtest` 추가)뿐이고 패널·쿼리는 그대로다.
패널: Overview(RPS, P95, P99, 5xx 비율, DB 커넥션 사용률, 가동 시간), Traffic & Latency(RPS·지연 추이, URI별 RPS·P95, 에러), Database(HikariCP: active·idle·max, pending, 커넥션 획득·사용 시간), JVM & System(CPU, 힙, 스레드·로그 에러).
2026-11-24 짧은 확인에서 Grafana HTTP API(`/api/ds/query`)로 RPS, P95, Latency, RPS by URI, DB Connections, Connections, Pending threads 패널 쿼리를 실행해 모두 값이 나왔다.

#### 9-2. 측정 시간대 고르기

본 측정 구간만 본다(앞의 웜업은 뺀다). 구간은 `-hikari.csv`의 첫 줄과 마지막 줄 시각이 정확하다(reset 직후 ~ k6 종료).

```bash
# 측정 구간 앞뒤 30초를 붙인 대시보드 URL
awk -F, 'NR==2{f=$1} END{print "http://localhost:53000/d/tikitak-loadtest-backend?from=" f-30000 "&to=" $1+30000 "&var-job=tikitak-loadtest"}' \
  loadtest/results/raw/<RUN_ID>-<mode>[-api]-hikari.csv
```

화면에서 고를 때는 오른쪽 위 시간 선택에 절대 시간(KST, 대시보드 타임존 `Asia/Seoul`)을 넣거나, 그래프를 드래그해 구간을 좁힌다. 측정 중 실시간으로 볼 때는 "Last 15 minutes"와 5초 새로고침이면 된다.
Overview의 숫자 패널은 고른 구간의 **마지막 값**이다(평균·최대가 아니다). 구간 전체를 비교할 때는 아래 시계열 패널을 본다. 판정 수치는 대시보드가 아니라 k6 요약(P95·P99)과 `-hikari.csv`(최대값)를 쓴다.

#### 9-3. 개선 전후 비교용 스크린샷

Prometheus 데이터는 `down -v`를 하거나 30일 보존 기간이 지나면 사라진다. 비교에 쓸 그래프는 측정 직후 남긴다.

1. 9-2의 URL로 측정 구간을 연다. URL에 `from`·`to`(epoch ms)가 들어 있어 같은 구간을 다시 열 수 있다. 이 URL을 결과 문서에 같이 적는다.
2. 비교할 패널(보통 "Latency (avg / P95 / P99)", "P95 by URI", "Connections", "Pending threads")을 패널 메뉴 → View(단축키 `v`)로 크게 연다.
3. OS 화면 캡처(Windows `Win+Shift+S`)로 저장한다. 이 Grafana에는 이미지 렌더러 플러그인을 설치하지 않았으므로 Grafana의 이미지 내보내기는 쓰지 않는다.
4. 파일 이름은 `<RUN_ID>-<mode>[-api]-<패널>.png`로 하고 결과 문서와 같은 `loadtest/results/` 아래에 둔다(`results/raw/`는 커밋하지 않는다).
5. 개선 후에도 같은 모드·같은 시간 길이·같은 패널로 찍어 나란히 둔다. 세로축 범위가 자동이라 두 그림의 눈금이 다를 수 있으니 숫자를 같이 적는다.

### 10. 같은 PC에서 여러 작업 폴더가 이 환경을 쓸 때

#217 폴더와 #215 폴더처럼 같은 PC의 여러 작업 폴더(worktree)가 이 compose 파일을 쓰면, 기본값으로는 프로젝트 이름·컨테이너 이름·볼륨 이름·호스트 포트가 모두 겹친다.
그러면 한쪽의 `up -d`가 다른 쪽 컨테이너를 다시 만들고, 한쪽의 `down -v`가 다른 쪽 시드 DB와 Prometheus 데이터를 지운다(2026-11-24 실제로 볼륨이 지워졌다).

#### 10-1. 폴더마다 이름과 포트를 다르게 둔다

`docker compose -f loadtest/docker-compose.yml`은 compose 파일 옆의 `loadtest/.env`를 기본으로 읽는다(저장소 루트에서 실행해도 같다). 셸 env에 같은 이름이 있으면 셸 값이 우선한다.
그래서 앱 env와 같은 파일(`loadtest/.env`)에 아래 값을 둔다. 앱은 `LOADTEST_*`를 쓰지 않는다. 한 폴더만 쓴다면 아무것도 바꾸지 않아도 된다(줄이 없어도 기본값으로 풀린다).

| 변수 | 기본값(#217) | #215 폴더 예 | 바뀌는 것 |
|---|---|---|---|
| `LOADTEST_PROJECT` | `tikitak-loadtest` | `tikitak-loadtest-push` | compose 프로젝트 이름, 컨테이너 `<값>-{postgres,redis,prometheus,grafana}`, 볼륨 `<값>-{pgdata,prometheus,grafana}`, 네트워크 `<값>_default` |
| `LOADTEST_PG_PORT` | 55432 | 55433 | Postgres 호스트 포트. `DB_URL`도 같은 포트로 바꾼다 |
| `LOADTEST_REDIS_PORT` | 56379 | 56380 | Redis 호스트 포트. `REDIS_PORT`도 같은 값으로 바꾼다 |
| `LOADTEST_PROMETHEUS_PORT` | 59090 | 59091 | Prometheus 화면 |
| `LOADTEST_GRAFANA_PORT` | 53000 | 53001 | Grafana 화면 |
| `SERVER_PORT` | 8080 | 8082 | 앱 API |
| `MANAGEMENT_SERVER_PORT` | 8081 | 8083 | 앱 actuator. Prometheus 수집 대상도 이 값을 따른다(`configs.prometheus`) |

#215 폴더의 `loadtest/.env`에서 바꿀 줄:

```
LOADTEST_PROJECT=tikitak-loadtest-push
LOADTEST_PG_PORT=55433
LOADTEST_REDIS_PORT=56380
LOADTEST_PROMETHEUS_PORT=59091
LOADTEST_GRAFANA_PORT=53001
SERVER_PORT=8082
MANAGEMENT_SERVER_PORT=8083
DB_URL=jdbc:postgresql://localhost:55433/tikitak
REDIS_PORT=56380
```

- 띄우기 전에 이름과 포트가 바뀌었는지 본다: `docker compose -f loadtest/docker-compose.yml config | grep -E '^name|container_name|published|targets'`
- `loadtest/.env` 값에 `$`를 넣지 않는다. compose가 이 파일을 읽을 때 `$`를 변수로 풀려고 한다.
- `run-measure.sh`는 `BASE_URL`·`MANAGEMENT_URL`이 env에 없으면 `loadtest/.env`의 `SERVER_PORT`·`MANAGEMENT_SERVER_PORT`로 만든다. 시작할 때 찍는 `== app: BASE_URL=... ==` 줄로 대상을 확인한다.
- k6나 `hikari-sampler.sh`를 직접 돌릴 때는 `BASE_URL=http://localhost:8082 MANAGEMENT_URL=http://localhost:8083`처럼 넘긴다. 안 넘기면 기본값(8080·8081), 즉 다른 폴더의 앱을 잰다.
- 이 README의 `localhost:8081`, `localhost:59090`, `localhost:53000`(9-2의 대시보드 URL 포함)은 기본값이다. 다른 폴더에서는 자기 포트로 바꿔 읽는다. `docker compose ... exec postgres`는 서비스 이름이라 그대로 쓴다.
- Prometheus job 이름(`tikitak-loadtest`)과 Grafana 데이터소스 uid는 폴더마다 바꾸지 않는다. 폴더마다 Prometheus·Grafana가 따로 떠서 섞이지 않고, 대시보드 기본값도 그대로 맞는다.

#### 10-2. 측정은 번갈아 한다

두 폴더의 앱·DB·k6는 같은 호스트 CPU와 메모리를 쓴다. 동시에 돌리면 서로의 지연에 섞인다.

- 시드와 측정은 PC 전체에서 한 번에 하나만 한다. `measure-lock.sh`(10-4)가 이것을 강제한다. 코드 작업과 gradle(빌드·테스트)은 막지 않는다. 대신 측정 중에 돈 다른 부하는 외부 부하 샘플러(10-5)가 기록한다.
- 한쪽이 측정할 때 다른 쪽은 앱을 끄고 컨테이너를 멈춘다. 다른 폴더에서 `docker compose -f loadtest/docker-compose.yml stop`을 실행한다. 볼륨(시드 DB, Prometheus 데이터)은 남는다. 다시 쓸 때는 `up -d --wait`. 멈추지 않았으면 10-5 요약의 "다른 컨테이너" 목록에 나온다.
- 측정 전에 `docker ps`로 자기 프로젝트 컨테이너만 떠 있는지 확인하고, 결과 문서에 다른 폴더 환경을 멈춘 상태였다고 적는다.

#### 10-3. `down -v` 전에 프로젝트 이름을 확인한다

```bash
docker compose ls -a
# NAME                    STATUS       CONFIG FILES
# tikitak-loadtest        running(4)   .../test-api/loadtest/docker-compose.yml
# tikitak-loadtest-push   exited(4)    .../test/loadtest/docker-compose.yml
docker compose -f loadtest/docker-compose.yml config | grep '^name'
# name: <이 폴더의 LOADTEST_PROJECT>
```

`config`의 `name`이 `docker compose ls -a`에서 CONFIG FILES가 이 폴더인 행의 NAME과 같을 때만 `down -v`를 한다.
다르면(예: `loadtest/.env`에 `LOADTEST_PROJECT`가 빠져 기본값 `tikitak-loadtest`로 풀림) 다른 폴더의 볼륨을 지운다. `.env`부터 고친다.

#### 10-4. PC 공용 측정 잠금 (`measure-lock.sh`)

시드와 측정은 `measure-lock.sh`로 감싼다. PC 전체에서 한 번에 하나만 돈다. 다른 쪽이 잡고 있으면 끝날 때까지 기다린다.

```bash
bash loadtest/scripts/measure-lock.sh <명령...>
bash loadtest/scripts/measure-lock.sh --status        # 누가 잡고 있는지만 본다
```

- 잠금은 저장소 밖의 디렉터리 하나다. 기본 `$HOME/.tikitak-loadtest-lock`(Git Bash에서 `C:\Users\<사용자>\.tikitak-loadtest-lock`)이고 `LOADTEST_LOCK_DIR`로 바꾼다. **모든 작업 폴더가 같은 경로를 봐야 하므로, 실제 측정에서는 바꾸지 않는다**(스크립트 시험용으로만 바꾼다).
- `mkdir`로 원자적으로 잡고, 안의 `owner` 파일에 작업 폴더, `LOADTEST_PROJECT`, Git Bash PID, Windows PID, 시작 시각, 명령을 적는다.
- 기다리는 동안 `LOADTEST_LOCK_POLL`초(기본 15)마다 다시 시도하며 잡은 쪽을 출력한다. `LOADTEST_LOCK_TIMEOUT`초(기본 7200 = 2시간, 0이면 무제한)를 넘으면 종료 코드 75로 끝난다. ramp 1회가 약 15분, 처음부터 전체 재현이 약 10분이라 2시간이면 앞 작업 몇 개를 기다릴 수 있다.
- 명령이 끝나면 정상·에러·Ctrl+C(INT)·TERM 모두 잠금을 푼다. 기다리던 쪽을 Ctrl+C로 끊으면 남의 잠금은 건드리지 않는다.
- `run-measure.sh`는 스스로 잠금을 잡는다. 따로 감싸지 않아도 된다.

**처음부터 재현 전체를 한 번에 감싸는 예.** 앱 기동(Flyway)부터 대상 추출까지 다른 폴더의 측정이 끼어들지 않는다. 볼륨을 지우기 전에 10-3으로 프로젝트 이름을 확인한다. DB만 비우고 Prometheus 데이터는 남긴다(7번).

```bash
bash loadtest/scripts/measure-lock.sh bash -c '
  set -e
  mkdir -p loadtest/results/raw loadtest/k6/data
  dc="docker compose -f loadtest/docker-compose.yml"
  $dc down && docker volume rm "$($dc config | sed -n "s/^name: //p")-pgdata" && $dc up -d --wait
  ( set -a; source loadtest/.env; set +a
    nohup java -Duser.timezone=Asia/Seoul -jar build/libs/tikitak-0.0.1-SNAPSHOT.jar > loadtest/results/raw/app.log 2>&1 & echo $! > loadtest/results/raw/app.pid )
  until curl -sf localhost:8081/actuator/health > /dev/null; do sleep 2; done   # 다른 폴더면 자기 MANAGEMENT_SERVER_PORT
  kill "$(cat loadtest/results/raw/app.pid)"; sleep 5                          # 시드 중에는 앱을 끈다(6-1)
  for f in 00_common 10_feed 20_notification; do
    $dc exec -T postgres psql -U tikitak -d tikitak -v ON_ERROR_STOP=1 -f - < loadtest/sql/$f.sql
  done
  $dc exec -T postgres psql -U tikitak -d tikitak -At -f - < loadtest/sql/30_targets.sql > loadtest/k6/data/targets.json
  bash loadtest/scripts/extract-comment-feeds.sh'
```

**중첩.** 잠금을 잡은 뒤 자식에게 `LOADTEST_LOCK_HELD=<토큰>`을 넘긴다. 자식이 `measure-lock.sh`나 `run-measure.sh`를 다시 부르면 토큰이 `owner`와 같은지 보고, 같으면 다시 잡지 않고 바로 실행한다(멈추지 않는다). 토큰이 다르면(env가 다른 셸로 새어 나간 경우) 경고하고 새로 잡는다.

**개선 전/후는 잠금 한 번 안에서 연달아 측정한다.** 따로 잡으면 그 사이에 다른 폴더의 시드·측정이 끼어 캐시와 호스트 상태가 달라진다.

```bash
bash loadtest/scripts/measure-lock.sh bash -c '
  RUN_ID=before-$(date +%Y%m%d-%H%M%S) bash loadtest/scripts/run-measure.sh mixed
  # 앱을 개선 후 jar로 바꿔 띄운다(같은 시드 DB)
  RUN_ID=after-$(date +%Y%m%d-%H%M%S) bash loadtest/scripts/run-measure.sh mixed'
```

**다른 측정 스크립트도 감싼다.** #215의 발송 배치 측정처럼 `run-measure.sh`를 쓰지 않는 측정·시드도 `bash loadtest/scripts/measure-lock.sh <명령>`으로 감싼다. 감싸지 않은 측정은 잠금을 무시하고 다른 쪽 측정과 겹친다. 가능하면 그 스크립트 안에서 `external-load-sampler.sh start/stop <접두사>`(10-5)로 외부 부하도 남긴다.

**남은 잠금.** 잠금을 잡은 셸이 강제로 죽으면(창을 닫음, `taskkill /F`) 디렉터리가 남는다.

- 자동 정리: 기다리는 쪽이 `owner`의 **Windows PID**를 `tasklist`로 확인해, 그 프로세스가 없다고 확실히 나올 때만 지운다. Git Bash PID는 Git Bash 안에서만 통하므로 보지 않는다. tasklist가 실패하거나, `owner` 파일이 없거나(잡은 직후 쓰는 중일 수 있다), 다른 호스트가 적은 것이면 지우지 않는다. 지우는 일은 `<잠금>.reap` 디렉터리를 잡은 한 프로세스만 하고, 잡은 뒤 다시 확인한다.
- 2026-11-25 확인: 다른 프로세스 트리(PowerShell `Start-Process`로 띄운 Git Bash)가 잡은 살아 있는 잠금은 지우지 않고 기다렸다. 그 프로세스를 `taskkill /F`로 죽이자 다음 시도에서 지우고 잡았다. Git Bash PID는 죽었지만 Windows PID는 살아 있는 `owner`도 지우지 않았다.
- 주의: 잠금을 잡은 셸만 강제로 죽이면 그 자식(k6, psql)은 계속 돌 수 있는데, 잠금은 자동 정리된다. 강제로 죽였으면 자식도 끝났는지 확인한다.
- 사람이 지울 때: `--status`로 잡은 쪽을 보고, `tasklist //FI "PID eq <winpid>"`로 그 프로세스가 없고 그 작업 폴더에서 시드·측정이 돌지 않는 것을 확인한 뒤 `rm -rf ~/.tikitak-loadtest-lock ~/.tikitak-loadtest-lock.reap`.

#### 10-5. 외부 부하 기록과 오염 표시

`run-measure.sh`는 측정 구간(웜업 시작부터 k6 종료까지) 동안 `external-load-sampler.sh`를 돌려, 이 측정과 무관한 부하를 기록한다. 잠금은 시드·측정끼리만 막으므로 gradle, IDE, 백신 검사, 멈추지 않은 다른 폴더 컨테이너는 여기서 잡는다.

| 기록 | 방법 | 빼는 것 |
|---|---|---|
| 호스트 프로세스 CPU (`-load-host.csv`) | PowerShell 1개를 계속 띄워 2초마다 성능 카운터 Process 범주를 한 번에 읽는다(`ReadCategory`, 1회 약 30ms). 단위는 논리 CPU 개수(1.00 = 1개를 다 씀) | 측정 앱(`SERVER_PORT`를 listen하는 PID), `k6`, `docker` CLI, Docker VM(`vmmem*`, `com.docker.*`), 샘플러 자신 |
| 다른 컨테이너 CPU (`-load-docker.csv`) | `docker stats` 스트림 1개(약 1초마다 갱신). 단위 %(100 = CPU 1개) | 이 측정의 compose 프로젝트(`LOADTEST_PROJECT` 라벨) 컨테이너 |
| 시작·끝 상태 (`-load-meta.txt`) | 호스트 여유 메모리, 떠 있는 다른 컨테이너 목록 | |

- 끝에 요약(`-contamination.txt`)을 낸다: 외부 프로세스 합계의 평균·최대·기준을 넘은 샘플 수와 주요 프로세스, 다른 컨테이너 합계의 평균·최대와 주요 컨테이너, 여유 메모리, 다른 컨테이너 목록.
- 기준을 넘으면 맨 끝에 `CONTAMINATION: POSSIBLE`과 이유가 나온다. 샘플이 없으면 `UNKNOWN`이다. 종료 코드는 바꾸지 않는다.
- **오염 표시가 나오면 그 측정만 다시 한다.** 개선 전/후를 연달아 쟀으면 표시가 나온 쪽만 같은 잠금 안에서 다시 잰다. 결과 문서에는 판정 줄을 옮긴다.
- 단독으로 돌릴 수도 있다: `bash loadtest/scripts/external-load-sampler.sh run loadtest/results/raw/<접두사> 30`. 다른 스크립트에서는 `start <접두사>` / `stop <접두사>`.
- 비용: 호스트 샘플러는 시작할 때 카운터 초기화로 10초 안팎(샘플러 CPU 합계 4~5초 중 대부분)이 걸려, 준비될 때까지 기다린 뒤 웜업을 시작한다. 그 뒤로는 2초마다 수십 ms다. 샘플 사이에 시작하고 끝난 짧은 프로세스는 보이지 않는다. `hikari-sampler.sh`의 bash·curl도 외부 쪽에 들어간다(작다).
- 이 Windows 성능 카운터 이름(`Process`, `% Processor Time`, `ID Process`)은 영어 표시 언어 Windows에서 확인했다. 다른 표시 언어에서는 확인하지 않았다.

기준값(env로 바꾼다)과 근거:

| env | 기본값 | 근거 |
|---|---|---|
| `LOAD_HOST_AVG_CPU` | 2.5 | 측정이 없을 때 이 PC(논리 CPU 8개, Orca·Claude Code·Chrome·백신이 떠 있음)의 외부 프로세스 평균이 1.0~1.5였다(2026-11-25, 30초 단독 실행 평균 1.49, 최대 3.30). 평소 수준 + 논리 CPU 1개를 기준으로 했다. 1.0으로 두면 평소에도 항상 표시된다 |
| `LOAD_HOST_PEAK_CPU` | 4.0 | 논리 CPU의 절반. 평소 순간 최대(3.30)보다 높다. 이 값 이상인 샘플을 "기준을 넘은 구간"으로 센다 |
| `LOAD_DOCKER_AVG_PCT` | 25 | 멈추지 않은 다른 폴더 compose 4개(#215)의 합계가 평균 5.8~11.6%, 순간 최대 20.4~39.4%였다(2026-11-25 세 번 실행). 그 2배 이상이면 놀고 있지 않은 것으로 본다. 시드 중인 Postgres는 CPU 2개를 다 쓴다(6-1) |
| `LOAD_DOCKER_PEAK_PCT` | 100 | 컨테이너 CPU 1개분 |
| `LOAD_PEAK_RATIO` | 0.05 | 기준을 넘은 샘플이 5% 이상이면 오염 가능으로 본다. P95는 느린 쪽 5% 요청으로 정해지므로, 측정 시간의 5% 이상 겹친 부하는 P95를 바꿀 수 있다 |
| `LOAD_HOST_INTERVAL_MS` | 2000 | 호스트 샘플 간격 |

2026-11-25 확인(스크립트 시험): 부하 없이 30초 → 평균 1.49로 기본 기준에서 `NONE`. CPU 루프 3개를 15초 건 30초 → 루프 구간 샘플 3.3~3.9, 평균 2.53으로 `POSSIBLE`(주요 프로세스 `bash`). 기준을 `LOAD_HOST_AVG_CPU=0.01 LOAD_DOCKER_AVG_PCT=0.01`로 낮춘 15초 → 그때의 배경 부하(#215 측정 시간대. 호스트 샘플 1개에 `java` 2.58 포함)로 `POSSIBLE`. 호스트 샘플이 1개뿐이었던 것은 시작 대기를 넣기 전이라 15초 중 대부분이 PowerShell 기동이었기 때문이다. 이 세 번 모두 앱이 없어 "측정 앱" 값은 0이다. `run-measure.sh` 안에서 샘플러를 돌린 측정은 아직 하지 않았다.

### 11. 대량 알림 배치 측정 (#215)

오늘의 질문 공개 알림 배치(`DailyQuestionOpenedNotificationBatchService`)를 받는 사람 1만·10만 규모로 돌려 처리 시간과 병목을 잰다(#215 베이스라인에서 100만은 선형 추정이었다. 결과는 [results/2026-11-25-bulk-notification-baseline.md](results/2026-11-25-bulk-notification-baseline.md)). #240부터 100만도 실측한다([results/2026-12-01-question-notification-parallel.md](results/2026-12-01-question-notification-parallel.md)). 10만 실측을 선형으로 늘린 100만 값은 실측보다 2배 넘게 컸다(#239 코드: 추정 약 76.0초, 실측 36.5초. 그 문서 5절).
#241부터 배치에 토큰 버킷(기본 초당 8,000, 60초 선형 램프업)과 429·5xx 재시도, 진행 기록(`notification_batch_run`, V27)이 들어갔다. 그래서 #241부터의 `elapsedMs`는 발송기로 넘기는 속도가 아니라 버킷 속도에 묶인다(100만 0ms 약 162초 이상, 계산). #240까지의 값과 바로 비교하지 않는다([results/2026-12-01-question-push-rate-retry.md](results/2026-12-01-question-push-rate-retry.md)).
앱은 `dev,loadtest` 프로필로 띄운다. 이 프로필에서는 실제 FCM 대신 가짜 발송기(`LoadTestPushSender`)가 지연·실패·재시도할 수 있는 결과(429·5xx)를 흉내 내고, 기동 직후 `LoadTestDailyQuestionOpenedRunner`가 배치를 한 번 실행한다(`loadtest.daily-question-opened.run-on-startup=true`일 때만).
결과 문서는 `results/` 아래에 따로 쓴다.

#### 11-1. 전제

- **#215 측정 DB에는 `00_common.sql`과 `40_bulk_notification.sql`만 넣는다.** `40_bulk_notification.sql`은 시작할 때 `notification`을 TRUNCATE하므로 `20_notification.sql`(#217)이 넣은 알림을 지운다. 두 파일을 같은 DB에서 쓰지 않는다. `10_feed.sql`도 배치와 관계없어 넣지 않는다.
- 같은 PC에서 #217 폴더도 이 환경을 쓰면 10번대로 폴더를 분리한다. #215 폴더의 `loadtest/.env`는 10-1의 "#215 폴더 예" 값(`LOADTEST_PROJECT=tikitak-loadtest-push`, Postgres 55433, Redis 56380, Prometheus 59091, Grafana 53001, 앱 8082·8083, `DB_URL`·`REDIS_PORT`도 새 포트)이다. `docker compose -f loadtest/docker-compose.yml config | grep -E '^name|container_name|published'`로 확인한다.
- 측정은 #217과 번갈아 한다(10-2). 측정 전에 #217 폴더의 앱을 끄고 그 폴더에서 `docker compose -f loadtest/docker-compose.yml stop`(볼륨 유지)을 한다. #217 쪽 stop/start는 그 작업 세션과 먼저 맞춘다. 스크립트는 시작할 때 이 프로젝트 밖 컨테이너가 떠 있으면 경고를 내고 `-docker-ps.txt`에 남긴다(막지는 않는다).
- `run-batch-measure.sh`는 `40_bulk_notification.sql`(TRUNCATE)을 실행하기 전에 `.env`의 `LOADTEST_PROJECT`와 `config`의 `name`이 같은지, 그리고 `<프로젝트>-postgres` 컨테이너의 compose `working_dir` 라벨이 이 폴더의 `loadtest`인지 확인하고, 다르면 멈춘다.
- `loadtest` 프로필에서도 다른 `@Scheduled` 배치(30분 주기 `ObjectDeleteOutboxRetryBatchService`, 새벽 정리 배치들)는 그대로 돈다. 긴 회차(10만 이상, 지연을 준 회차 등)는 그 시각과 겹치는지 결과 문서에 적는다.
- **진행 기록(#241).** 배치는 오늘(KST) `notification_batch_run` 행이 `COMPLETED`이거나 30분 안에 heartbeat가 있는 `RUNNING`이면 발송 없이 건너뛴다. 같은 날 반복 측정을 위해 `run-batch-measure.sh`가 `working_dir` 확인을 통과한 뒤, 40번 SQL 전에 그 테이블의 `DAILY_QUESTION_OPENED` 행을 지운다(테이블이 없으면 건너뛴다. 기동 때 Flyway가 V27로 만든다). 스크립트 밖에서 앱을 띄워 배치를 돌렸으면 다음 측정 전에 같은 행을 지운다.
- **재개 스케줄러(#241).** 같은 JVM에서 `resumeDailyQuestionOpenedNotifications`가 기동 5분 뒤부터 5분 주기(`initialDelay`·`fixedDelay` 5분)로 오늘 행을 본다. 측정 러너는 스케줄러 밖(`main` 스레드)에서 돌므로, 측정 실행의 heartbeat가 30분 넘게 멈추면(청크 하나가 30분 넘게 끝나지 않으면) 이 스케줄러가 측정 실행을 선점할 수 있다. `DAILY_QUESTION_OPENED_NOTIFICATION_CRON=-`여도 이 스케줄러는 돈다. `-summary.txt`의 `claim_conflict_log_lines`가 0인지 본다.
- 볼륨을 지우기 전에는 10-3대로 `config`의 `name`이 `tikitak-loadtest-push`이고 `docker compose ls -a`에서 이 폴더 행의 NAME과 같은지 확인한다. 다르면 #217 볼륨을 지운다. 규모를 바꿀 때는 `pgdata` 볼륨만 지우고 Prometheus·Grafana 볼륨은 남긴다(7번).
- Redis 키 프리픽스: `application.yaml`의 OAuth state·로그인 코드 프리픽스(`:56`, `:73`)는 `${spring.profiles.active}`를 쓰므로 `dev,loadtest`면 값에 쉼표가 들어간다(예상 `tikitak:dev,loadtest:oauth:state:`, 실제 값은 미확인). 이 프리픽스를 쓰는 곳은 `RedisOAuthStateStore`·`RedisLoginCodeStore`(OAuth 로그인)뿐이고, 배치·`NotificationService` 경로는 Redis를 쓰지 않으므로 배치 측정에는 영향이 없다(2026-11-25 `src/main/java`에서 `RedisTemplate` 사용처를 grep으로 확인).

#### 11-2. 규모별 준비

규모를 바꿀 때마다 빈 DB에서 다시 시드한다(`00_common.sql`은 빈 DB 전제). 명령은 저장소 루트에서 Git Bash로 실행한다.

```bash
# 0) 이 폴더의 프로젝트인지 확인 (10-3). name: tikitak-loadtest-push 여야 한다
docker compose ls -a
docker compose -f loadtest/docker-compose.yml config | grep '^name'

# 1) DB만 초기화하고 기동 (앱이 떠 있으면 먼저 끈다). Prometheus·Grafana 볼륨은 남겨 지난 회차 그래프를 보존한다(7번)
docker compose -f loadtest/docker-compose.yml down
docker volume rm tikitak-loadtest-push-pgdata
docker compose -f loadtest/docker-compose.yml up -d --wait

# 2) jar 빌드 (코드가 바뀌었을 때만)
./gradlew bootJar

# 3) 앱을 한 번 띄워 Flyway(V1~V27, #241부터 V27)를 적용하고 끈다. 프로필은 .env의 dev 그대로라 배치가 돌지 않는다
mkdir -p loadtest/results/raw
( set -a; source loadtest/.env; set +a
  nohup java -Duser.timezone=Asia/Seoul -jar build/libs/tikitak-0.0.1-SNAPSHOT.jar \
    > loadtest/results/raw/flyway-app.log 2>&1 & echo $! > loadtest/results/raw/flyway-app.pid )
until curl -sf localhost:8083/actuator/health; do sleep 1; done   # 8083 = 이 폴더의 MANAGEMENT_SERVER_PORT
grep -E 'Successfully applied|Started Tikitak' loadtest/results/raw/flyway-app.log
kill "$(cat loadtest/results/raw/flyway-app.pid)"

# 4) 공통 시드. normal_teams는 아래 표
time docker compose -f loadtest/docker-compose.yml exec -T postgres \
  psql -U tikitak -d tikitak -v normal_teams=2340 -f - < loadtest/sql/00_common.sql

# 5) 디바이스 토큰 시드와 확인 (측정 스크립트도 매 회차 실행한다. 여기서는 분포 확인용)
time docker compose -f loadtest/docker-compose.yml exec -T postgres \
  psql -U tikitak -d tikitak -f - < loadtest/sql/40_bulk_notification.sql
```

| 규모(받는 사람) | `normal_teams` | 근거 |
|---|---|---|
| 1만 | 2,340 | 실측: 회원 10,024명, 받는 사람 10,024명 (2026-11-25, 11-5) |
| 10만 | 23,340 | 1만 실측의 팀당 회원 수(10,024 ÷ 2,343팀 ≈ 4.28)에 비례해 정했다. 실측: 받는 사람 100,243명 (2026-11-25, `20261125-154900-batch-baseline-100k-0ms-summary.txt`의 `recipientCount`) |
| 100만 | 233,400 | 같은 비례로 정했다. 실측: 받는 사람 1,002,945명, 토큰 있는 사람 902,816명, 토큰 1,053,803개 (2026-12-01, `20261201-092255-reseed-1m.log`, `20261201-092827-batch-par-1m-0ms-p1-summary.txt`). `00_common.sql` 3분 7초, `40_bulk_notification.sql` 1분 12초, 재시드 전체 약 5분 13초, DB 752MB·`pgdata` 볼륨 2.154GB(11-5). `team_id` ≥ 100000이면 `00_common.sql`의 팀 이름(`lpad(team_id, 5)`)이 잘려 겹친다(unique 없음). 배치 측정에는 영향이 없었다(재시드 무결성 0, 배치 쿼리가 팀 이름을 쓰지 않음, 받는 사람 수 일치). 겹친 행 수는 미확인 |

`40_bulk_notification.sql`이 하는 일:

- `TRUNCATE notification, member_device_token RESTART IDENTITY`. 두 테이블을 FK로 참조하는 테이블은 없다(마이그레이션 grep). identity가 1부터 다시 시작하고 토큰 id는 identity 기본값으로 넣으므로 시퀀스를 따로 맞추지 않는다.
- `status = 'ACTIVE'`인 회원마다 토큰 0개 10% / 1개 75% / 2개 15%, 토큰마다 ANDROID 60% / IOS 40%. `fcm_token = 'loadtest-' || member_id || '-' || n`(n = 1, 2).
- `-v seed=X`: `setseed` 값(-1.0~1.0, 기본 0.215). 회원 ID 순으로 정렬한 뒤 `random()`을 부르므로 같은 seed·같은 회원이면 같은 분포가 나온다.
- 끝에서 확인 쿼리(건수, 토큰 수 분포, 플랫폼 비율, 무결성, 배치와 같은 조건의 받는 사람 수)를 출력한다. 마지막 표의 `recipients`가 배치 로그 `recipientCount`의 예상값, `recipient_tokens`가 가짜 발송기가 받는 토큰 수(`loadtest_push_results_total` 합)의 예상값이다.
- 매 측정 전에 다시 실행하면, 앞 회차가 쌓은 알림과 가짜 발송기가 `INVALID_TOKEN`으로 판정해 앱이 지운 토큰이 처음 상태로 돌아간다. 앱이 떠 있을 때 실행하지 않는다.

#### 11-3. 측정 실행 (`scripts/run-batch-measure.sh`)

```bash
bash loadtest/scripts/run-batch-measure.sh --delay-ms 0  --label 10k-0ms
bash loadtest/scripts/run-batch-measure.sh --delay-ms 50 --label 10k-50ms
bash loadtest/scripts/run-batch-measure.sh --delay-ms 0 --failure-rate 0.01 --invalid-token-rate 0.005 --seed 7 --label 10k-0ms-fail
bash loadtest/scripts/run-batch-measure.sh --delay-ms 0 --parallelism 4 --label 100k-0ms-p4   # 청크 4개를 동시에 처리(#240)
bash loadtest/scripts/run-batch-measure.sh --delay-ms 0 --parallelism 4 --label 1m-0ms-p4       # #241: 목표 (2) 판정 조건(병렬도 4, 버킷 기본값 8,000/s·램프업 60초)
bash loadtest/scripts/run-batch-measure.sh --parallelism 2 --unavailable-rate 0.0001 --quota-exceeded-rate 0.00001 \
  --retry-after-seconds 5 --label 1m-retry-p2                                                    # #241: 재시도
bash loadtest/scripts/run-batch-measure.sh --help
```

스크립트는 매 회차 앱을 새로 띄우고 끈다. 이 폴더의 actuator 포트에 이미 앱이 떠 있으면 시작하지 않는다.

1. 확인: `compose config`의 `name` = `.env`의 `LOADTEST_PROJECT`, `<프로젝트>-postgres` 컨테이너 실행 중, 그 컨테이너의 compose `working_dir`가 이 폴더의 `loadtest`, `.env` 줄 끝이 LF, actuator 포트 비어 있음, `build/libs/*-SNAPSHOT.jar` 있음
2. (#241) `notification_batch_run`의 `DAILY_QUESTION_OPENED` 행 삭제(테이블이 없으면 건너뜀). 지운 행 수는 `-summary.txt`의 `batch_run_rows_deleted_before`
3. `40_bulk_notification.sql` 실행(토큰·알림 초기화)
4. `pg_stat_statements` reset
5. Hikari 샘플러(1초)와 JVM 샘플러(`JVM_INTERVAL`, 기본 5초) 시작. 주소는 `.env`의 `MANAGEMENT_SERVER_PORT`
6. `.env`를 읽고 `SPRING_PROFILES_ACTIVE=dev,loadtest`, `LOADTEST_DAILY_QUESTION_OPENED_RUN_ON_STARTUP=true`, `DAILY_QUESTION_OPENED_NOTIFICATION_CRON=-`(스케줄 끔), `LOADTEST_PUSH_*`, (값이 있으면) `DAILY_QUESTION_OPENED_NOTIFICATION_{PARALLELISM,RATE_PER_SECOND,RAMP_UP_SECONDS}`를 덮어써 jar를 백그라운드로 기동
7. 앱 로그에 `Load test daily question opened batch run finished.`가 나올 때까지 기다린다(`BATCH_TIMEOUT`, 기본 21600초). 기동 실패·Runner 미실행·시간 초과면 실패로 끝낸다. (#241) Runner 종료 로그가 나와도 배치 `completed` 로그가 없으면(진행 기록으로 건너뜀, 버킷·재시도 대기 중 인터럽트로 `FAILED` 처리) `batch-not-completed`로 실패한다
8. `/actuator/prometheus` 스냅샷 저장 → 샘플러 종료 → `pg_stat_statements` 덤프 → 앱 종료 → (#241) `notification_batch_run` 행을 `-batch-run.txt`에 저장

가짜 발송기 값은 인자 > 셸 env(`LOADTEST_PUSH_DELAY_MS` 등) > `loadtest/.env` > 기본값(0) 순으로 정한다. 지연은 `send()` 호출(발송) 1회당 한 번이고 토큰 수와 관계없다. #239부터 배치는 토큰 최대 500개 묶음마다 `send()`를 1회 부르므로, 지연 횟수는 회원 수가 아니라 묶음 수(`notification_batch_push_calls_total`)다. 가짜 발송기는 토큰이 500개를 넘으면 쉬기 전에 `IllegalArgumentException`을 던진다(실제 SDK `sendEach`와 같다). 배치 병렬도(#240, 동시에 처리하는 청크 수)는 `--parallelism N`(1 이상 정수) > 셸 env `DAILY_QUESTION_OPENED_NOTIFICATION_PARALLELISM` > `loadtest/.env` 순으로 정하고, 셋 다 없으면 넘기지 않아 앱 기본값 1(운영 기본)로 돈다. 잘못된 값(0, 음수, 정수가 아님)은 1번 확인보다 먼저 종료 코드 2로 멈춘다. `-summary.txt`의 `parallelism_requested`는 스크립트가 넘긴 값, `parallelism_applied`는 배치 started 로그의 `parallelism=` 값(실제 적용 값)이다.
#241에서 인자 다섯 개가 늘었다. 우선순위는 위와 같다(인자 > 셸 env > `loadtest/.env`).

| 인자 | env | 뜻 | 없을 때 |
|---|---|---|---|
| `--rate-per-second N` | `DAILY_QUESTION_OPENED_NOTIFICATION_RATE_PER_SECOND` | 토큰 버킷 초당 토큰 수(1 이상 정수) | 넘기지 않음 → 앱 기본 8000 |
| `--ramp-up-seconds N` | `DAILY_QUESTION_OPENED_NOTIFICATION_RAMP_UP_SECONDS` | 버킷 선형 램프업 초(1 이상 정수) | 넘기지 않음 → 앱 기본 60 |
| `--quota-exceeded-rate X` | `LOADTEST_PUSH_QUOTA_EXCEEDED_RATE` | 가짜 발송기 토큰별 429 `RETRYABLE` 비율(0~1). `send()` 호출마다 다시 뽑아 재시도가 성공할 수 있다 | 0 |
| `--unavailable-rate X` | `LOADTEST_PUSH_UNAVAILABLE_RATE` | 가짜 발송기 토큰별 5xx `RETRYABLE` 비율(0~1). 위와 같이 호출마다 다시 뽑는다 | 0 |
| `--retry-after-seconds N` | `LOADTEST_PUSH_RETRY_AFTER_SECONDS` | 429 결과에 담는 Retry-After(0 이상 정수). 0이면 담지 않아 배치가 기본 60초를 멈춘다 | 0 |

- 네 비율(실패·무효·429·5xx)의 합이 1을 넘으면 앱이 기동에 실패한다(`LoadTestProperties`). 스크립트는 각 값의 범위만 본다.
- 버킷 적용 값은 started 로그의 `ratePerSecond=`·`rampUpSeconds=`(`-summary.txt` `rate_per_second_applied`·`ramp_up_seconds_applied`)로 확인한다.
- **재시도 비율을 크게 주면 회차가 매우 길어진다.** 묶음(토큰 최대 500개)에 429가 하나라도 섞이면 버킷 전체가 Retry-After 동안 멈추고(병렬도와 관계없이 전역), 5xx가 하나라도 섞이면 그 작업 스레드가 세마포어를 쥔 채 1초(다음 재시도 2·4초)를 쉰다. 100만(묶음 3,008개)에서 5xx 0.01이면 묶음의 약 80%가 1초씩 쉬어 병렬도 2로 약 20분 넘게 걸린다(계산, 결과 문서 "재시도 회차 조건").

종료 코드는 0(배치 completed 로그 확인), 1(실패. 배치는 끝났지만 Prometheus 스냅샷에 `notification_batch_` 지표가 3회 시도 뒤에도 없으면 `snapshot-failed`, completed 로그 없이 Runner만 끝나면 `batch-not-completed`), 2(사전 확인 실패)이고, 어느 경우든 샘플러와 앱은 끈다. 스크립트는 스스로 `measure-lock.sh`(10-4) 안에서 다시 실행되므로 따로 감싸지 않아도 된다(`--help`는 잠금 없이 본다).

결과 파일은 `loadtest/results/raw/<RUN_ID>-batch[-<label>]-*`로 남는다.

| 파일 | 내용 |
|---|---|
| `-summary.txt` | 조건(지연·실패율·무효율·seed, #241부터 429·5xx 비율·Retry-After, 프로필, 풀 크기, 다른 컨테이너, 지운 진행 기록 행 수), 시드 결과(회원·토큰 수, 예상 받는 사람 수), 배치 로그의 `recipientCount`·`successCount`·`failureCount`·`elapsedMs`와 초당 처리 수, 요청·적용 병렬도와 버킷 속도·램프업, 재개 횟수, 선점 경합 로그 줄 수(`claim_conflict_log_lines`), 재시도 소진 로그 줄 수, 측정 뒤 진행 기록 행(`batch_run_after`), Prometheus 스냅샷 요약(배치·키셋 회원 페이지 조회(sum·count)·토큰 조회·발송 루프 시간, 회원 단위 success/failure, 발송 호출 수 `batch_push_calls`, #241부터 재시도 토큰 수 `push_retry_quota`·`push_retry_server`, 소진 `push_retry_exhausted`, 버킷 대기 `rate_wait_duration_seconds_*`, 가짜 발송기 토큰별 결과(`RETRYABLE` 포함)), 샘플러 최대값 |
| `-batch-run.txt` | (#241) 앱 종료 뒤 `notification_batch_run`의 `DAILY_QUESTION_OPENED` 행. 정상이면 `COMPLETED`, `resume_count` 0 |
| `-app.log` | 앱 로그 전체. 배치 시작(`batch started. recipientCount=`)·종료(`batch completed. ... elapsedMs=`) 줄 |
| `-seed.log` | `40_bulk_notification.sql` 출력(확인 쿼리 포함) |
| `-prometheus.txt` / `-prometheus-batch.txt` | 배치 종료 직후 `/actuator/prometheus` 전체 / `notification_batch_*`, `loadtest_push_results_*`, `hikaricp_*`, `process_cpu_usage`, `jvm_memory_used_bytes`만 |
| `-hikari.csv` | 8-4와 같은 형식. 앱이 뜨기 전 샘플은 값이 비어 있다 |
| `-jvm.csv` | `epoch_ms,time,process_cpu_usage,heap_used_bytes,live_threads`. 앱이 뜨기 전 샘플은 값이 비어 있다 |
| `-pgss.csv` / `-pgss.txt` | 8-4와 같다. reset 뒤 앱 기동(Flyway 확인, JDBC 메타데이터) 쿼리도 몇 개 섞인다 |
| `-docker-ps.txt` | 시작 시점 `docker ps` (10-2 확인용) |

#### 11-4. 결과를 읽을 때

- 전체 소요는 `elapsedMs`(배치 메서드 안: 받는 사람 조회 + 발송 루프)다. 매 회차 새 JVM이라 JIT 웜업 전 구간이 포함된다.
- 단계별 시간은 `-summary.txt`의 아래 값을 본다. **#240부터 `recipient_query`의 의미가 바뀌었다.** #239까지의 결과와 비교할 때는 `member_page` + `recipient_query`를 이전 `recipient_query`에 대응시킨다(병렬도 1이어도 두 조회가 다른 스레드에서 돌아 겹치므로 합이 정확히 같은 구간은 아니다).

  | 요약 키 (Prometheus 지표) | #239까지 | #240부터 | 스레드 |
  |---|---|---|---|
  | `member_page_duration_seconds_sum`·`_count` (`notification_batch_member_page_duration_seconds`) | 없음 | 키셋 회원 페이지 조회 1회. count = 성공한 조회 횟수(마지막 페이지가 꽉 차서 빈 페이지를 한 번 더 조회하면 그것도 포함) | 배치 스레드(순차) |
  | `recipient_query_duration_seconds_sum` (`notification_batch_recipient_query_duration_seconds`) | 키셋 + 토큰 조회 | 청크별 토큰 IN 조회만 | 작업 스레드 |
  | `send_duration_seconds_sum` (`notification_batch_send_duration_seconds`) | 청크 하나의 발송 루프 | 같음 | 작업 스레드 |

- 병렬도 2 이상이면 작업 스레드 타이머(`recipient_query`, `send`)의 sum은 여러 스레드의 시간을 더한 값이라 `elapsedMs`(벽시계)를 넘을 수 있다. 비율로 볼 때는 `member_page` sum ÷ `elapsedMs`(키셋이 하한인지)처럼 배치 스레드 타이머를 쓴다.
- `notification.batch.sends`는 회원 단위이고 토큰별 `FAILED`도 success로 센다. 토큰별 결과는 `loadtest_push_results_total{status=...}`로 본다.
- `notification.batch.push.calls`(Prometheus `notification_batch_push_calls_total{type}`, `-summary.txt`의 `batch_push_calls`)는 `PushSender.send` 호출 수다(#239). 청크(회원 1,000명) 안에서 회원 순서대로 토큰을 모아 500개 이하 묶음마다 1씩 오르고, 발송이 예외로 끝나도 센다. 토큰이 없는 회원은 묶음에 넣지 않으므로, 청크에 토큰 있는 회원이 없으면 그 청크는 호출하지 않는다. 가짜 발송기 지연은 이 수만큼 걸린다(지연 합계 ≈ `batch_push_calls` × `--delay-ms`). 이 PC(Windows)에서는 호출당 지연이 설정보다 약 20% 길게 나왔다(50ms 설정에 약 60ms, `results/2026-11-30-push-bundle-send.md` 5절).
- **#241부터 `send_duration_seconds_sum`(`notification.batch.send.duration`)에는 버킷 대기와 재시도 대기(429 전역 정지, 5xx 백오프)가 들어간다.** 청크 발송 루프 안에서 `acquire`와 재시도 sleep을 하기 때문이다. 그래서 #240까지의 `send`(순수 발송 시간)와 비교할 수 없다. 버킷 대기만 따로 보려면 `rate_wait_duration_seconds_*`(`notification.batch.rate.wait.duration`, `acquire` 1회의 대기. 429 정지 대기도 들어감, 5xx 백오프 sleep은 안 들어감)를 본다. 둘 다 작업 스레드 합이라 병렬도 2 이상이면 `elapsedMs`를 넘을 수 있다.
- **`push.calls`는 묶음 첫 호출만 센다.** 재시도 호출은 세지 않는다. 재시도로 다시 보낸 토큰 수는 `notification_batch_push_retry_total{reason}`(`push_retry_quota`·`push_retry_server`)이다. `reason`은 직전 결과에 429가 하나라도 섞였으면 `quota`다. 429와 5xx가 같은 결과에 섞이면 5xx 토큰도 `quota`로 세고, 그 회차는 백오프 대신 전역 정지를 하므로 다음 5xx 백오프는 1초가 아니라 2·4초부터다. 재시도를 다 쓰고도(또는 대기 중 인터럽트로) 못 보낸 토큰은 `push_retry_exhausted`다.
- **버킷·재시도 대기 중 인터럽트(#241).** 첫 발송 전 `acquire`에서 인터럽트되면 그 묶음을 보내지 않고 묶음 회원 전부를 failure로 센다. 재시도 대기(429 정지·5xx 백오프·재시도 `acquire`)에서 인터럽트되면 남은 토큰을 `push_retry_exhausted`로 세고 재시도를 멈춘다(첫 호출은 끝났으므로 회원은 success). 어느 쪽이든 그 청크는 끝난 것으로 치지 않아 커서가 넘지 않고, 배치는 completed 대신 `FAILED`로 끝난다(스크립트는 `batch-not-completed`). 인터럽트된 청크나 작업 밖으로 빠져나온 예외(`Error` 등)가 생기면 배치 스레드는 새 청크 제출을 멈추고 이미 넘긴 청크만 기다린다(#241 PR 리뷰 반영).
- **429 정지가 풀리는 순간 최대 (N−1)×500토큰이 한꺼번에 나갈 수 있다(병렬도 N, #241).** 정지 전에 이미 예약하고 기다리던 다른 작업들이 정지 끝 시각에 함께 돌아가기 때문이다. 정지 뒤의 새 예약은 정지가 끝나는 시각부터 시작한다. `rate_wait`·`elapsedMs`로는 이 순간 초과가 보이지 않는다(측정하지 않음).
- 가짜 발송기의 `loadtest_push_results_total`은 재시도 호출의 결과까지 센다. 그래서 `SUCCESS` + `RETRYABLE` + `FAILED` + `INVALID_TOKEN` = 첫 호출 토큰 수 + 재시도 토큰 수다(`push_retry_quota` + `push_retry_server`).
- **#241부터 `elapsedMs`의 하한은 버킷이다.** 토큰 N개, 속도 R, 램프업 r초이면 버킷이 N개를 다 내주는 시각보다 짧을 수 없다.
  - **발송이 램프업 뒤에 끝나는 경우**(N ≥ 램프업 동안의 누적 허용량 `R × (r² + 1) / (2r)` ≈ `R × r / 2`. 8,000/s·60초면 240,066.7개, `PushRateLimiter.allowanceAt` 계산): 하한은 `N/R + r/2`(정확히는 `N/R + r/2 − 1/(2r)`)다. 100만 토큰 1,053,803개·8,000/s·60초면 약 161.7초(계산).
  - **램프업 안에서 끝나는 경우**(N이 위 값보다 작음): `N/R + r/2`는 맞지 않는다(실제보다 짧게 나온다). 누적 허용량 곡선의 역함수(`PushRateLimiter.elapsedAt`의 램프업 구간)로 계산한다. N ≤ `R/r`(첫 1초 허용량)이면 `N × r / R`, 그 위면 `√(2rN/R − 1)`초다. 예: 10만 토큰·8,000/s·60초면 √(1,500 − 1) ≈ 38.7초(계산, `N/R + r/2`로는 42.5초).
  - 버킷은 쉬는 동안 허용량을 쌓지 않으므로, 병렬도 1이면 작업 스레드의 토큰 조회·발송 시간이 버킷 시간에 더해진다. 버킷은 started 로그 직후 만들어지므로 count 쿼리(100만 약 3~5초)는 하한 밖에서 더해진다.
- 타이머 `_max`(예: `rate_wait_duration_seconds_max`)는 배치 전체의 최대가 아니라 최근 구간(Micrometer 기본 약 2분으로 추정, 이 앱은 설정하지 않음)의 최대다. 배치가 2분보다 길면 앞쪽 최대(램프업 초반 대기 등)가 빠진다.
- 회원당 쿼리 수: `-pgss.csv`의 `calls` ÷ `recipientCount`.
- 샘플러와 대기 루프도 같은 호스트 CPU를 쓴다. Git Bash는 외부 명령 실행이 무거워 간격을 넓게 뒀다(로그 확인 2초 `POLL_INTERVAL`, JVM 5초 `JVM_INTERVAL`, Hikari 1초).
- 앱 기동 중 샘플러의 `curl --max-time 2`가 끊기면 앱 로그에 `AsyncRequestNotUsableException`(actuator 응답 쓰기 실패) ERROR가 남는다. 배치와는 관계없다(2026-11-25 첫 스모크에서 2건).
- Prometheus·Grafana(이 폴더는 59091·53001)에도 같은 지표가 1초 간격으로 쌓인다. 구간은 `-summary.txt`의 배치 시작·종료 로그 시각으로 고른다.

#### 11-5. 실행 기록

**2026-11-25, 1만 규모 준비** (`normal_teams=2340`, 00 `seed=0.217`, 40 `seed=0.215`)

`docker compose ls -a`에 `tikitak-loadtest-push`가 없던 상태(이 폴더 첫 기동)라 `down -v`는 하지 않았다. `up -d --wait`(31초) → `bootJar` → 앱 기동(`Successfully applied 25 migrations`, `Started TikitakApplication in 22.852 seconds`) → 앱 종료 → 00 → 40 순서로 실행했다. 이때 #217 폴더의 컨테이너 4개(`tikitak-loadtest-*`)는 떠 있었다.

| 항목 | 값 |
|---|---|
| `00_common.sql` | 약 3초 (`time` real 2.968s). team 2,343, member 10,024, team_member 10,483 |
| `40_bulk_notification.sql` | 약 1.6초 (`time` real 1.585s) |
| 토큰 | 10,548 (알림 0) |
| ACTIVE 회원의 토큰 수 분포 | 0개 1,006명(0.100), 1개 7,488명(0.747), 2개 1,530명(0.153) |
| 플랫폼 | ANDROID 6,423(0.609), IOS 4,125(0.391) |
| 무결성 | `fcm_token` 중복 0, 512자 초과 0, ACTIVE 아닌 회원의 토큰 0 (최대 길이 16) |
| 배치와 같은 조건의 받는 사람 | 10,024명 (토큰 있는 사람 9,018명, 그 토큰 10,548개) |

**2026-11-25, 스크립트 스모크** (1만 규모, `--delay-ms 0`, 실패율·무효율 0. 베이스라인이 아니다)

`run-batch-measure.sh --delay-ms 0 --label smoke-10k-0ms`를 두 번 실행해 둘 다 종료 코드 0으로 끝까지 돌았다(두 번째는 대기 루프·JVM 샘플러 간격을 늘린 뒤). #217 컨테이너가 떠 있던 상태라 수치는 결과로 쓰지 않는다.
두 회차 모두 `-seed.log`의 확인 쿼리 결과가 위 표와 같았고, 배치 로그 `recipientCount`가 확인 쿼리의 `recipients`(10,024)와, `loadtest_push_results_total{status="SUCCESS"}`가 `recipient_tokens`(10,548)와 같았다. 종료 뒤 actuator 포트(8083)가 닫힌 것을 확인했다.
`--failure-rate 0.6 --invalid-token-rate 0.6`(합 > 1)으로는 앱이 `LoadTestProperties` 검증으로 기동에 실패하고, 스크립트가 `app-failed`·종료 코드 1로 끝나며 샘플러를 정리하는 것을 확인했다. 이 회차의 원시 파일은 지웠다(RUN_ID 기록 없음, 콘솔 출력으로만 확인).

`.env`에서 `LOADTEST_PROJECT` 줄을 지운 상태(이름이 기본값 `tikitak-loadtest`로 풀림)로 실행하면, 스크립트가 `<프로젝트>-postgres` 컨테이너의 `com.docker.compose.project.working_dir` 라벨이 이 폴더의 `loadtest`가 아니라는 이유로 종료 코드 2로 멈추고 아무 SQL도 실행하지 않는 것을 확인했다(2026-11-25, #217 폴더 컨테이너가 떠 있는 상태. `.env`는 백업 후 되돌림).

**2026-12-01, 100만 규모 준비** (`normal_teams=233400`, 00·40 모두 기본 seed, #240. 원시 로그 `results/raw/20261201-092255-reseed-1m.log`)

11-2 절차를 그대로 스크립트로 만들어 실행했다(저장소 밖 `reseed.sh`: `config` name·postgres `working_dir` 라벨 확인 → `down` → `pgdata` 볼륨만 삭제 → `up -d --wait` → jar로 Flyway 적용 후 종료 → 00 → 40 → 크기·건수 조회). 다른 작업 폴더 컨테이너는 없었다.

| 항목 | 값 |
|---|---|
| 재시드 전체 | 09:22:55 → 09:28:08 (약 5분 13초) |
| Flyway | `Successfully applied 26 migrations ... now at version v26`, 앱 `Started TikitakApplication in 24.955 seconds` |
| `00_common.sql` | 3분 7초 (`time` real 3m7.492s). team 233,403, member 1,002,945. 무결성 4개 0 |
| `40_bulk_notification.sql` | 1분 12초 (`time` real 1m12.389s). 측정 스크립트도 매 회차 실행한다(회차마다 `seed_seconds` 61~69초) |
| 토큰 | 1,053,803 (알림 0) |
| ACTIVE 회원의 토큰 수 분포 | 0개 100,129명(0.100), 1개 751,829명(0.750), 2개 150,987명(0.151) |
| 플랫폼 | ANDROID 631,928(0.600), IOS 421,875(0.400) |
| 무결성 | `fcm_token` 중복 0, 512자 초과 0, ACTIVE 아닌 회원의 토큰 0 (최대 길이 18) |
| 배치와 같은 조건의 받는 사람 | 1,002,945명 (토큰 있는 사람 902,816명, 그 토큰 1,053,803개) |
| 디스크 | DB(`pg_database_size`) 752MB. `pgdata` 볼륨(`docker system df -v`) 재시드 전 378.2MB(10만 측정 뒤) → 뒤 2.154GB |

**2026-12-01, 100만 시드 넘겨받기** (#241. 결과 `results/2026-12-01-question-push-rate-retry.md`, 원시 `results/raw/20261201-142750-handover-check.txt`)

다시 시드하지 않고 `refactor-2` 폴더가 띄운 같은 이름의 프로젝트(`tikitak-loadtest-push`)를 이 폴더로 옮겼다. 순서: `refactor-2` 폴더 compose 파일과 그 `.env`로 `config`의 `name`이 `tikitak-loadtest-push`인지 확인 → 그 compose로 `down`(`-v` 없이, 볼륨 유지) → 그 `.env`를 이 폴더 `loadtest/.env`로 복사 → 이 폴더에서 `up -d --wait`(명령·출력은 콘솔 확인, 원시 파일 없음). 그 뒤 postgres 컨테이너의 compose `working_dir` 라벨이 이 폴더의 `loadtest`이고, 받는 사람 1,002,945, 토큰 있는 사람 902,816, 토큰 1,053,803(위 100만 행과 같음), Flyway v26이었다. V27(`notification_batch_run`)은 첫 측정 회차 앱 기동 때 적용됐다.

### 12. 실제 FCM dry run 처리량 측정 (#252)

실제 FCM에 `sendEach(messages, dryRun=true)`(요청 본문 `validate_only: true`)로 500개 묶음을 보내 묶음당 시간과 초당 처리량을 잰다. **기기로 알림은 가지 않는다.** 앱은 `dev,fcm-dryrun` 프로필로 띄우고, 기동 직후 `FcmDryRunMeasureRunner`가 별도 스레드에서 한 번 측정한다(`fcm-dryrun.run-on-startup=true`일 때만). 결정 기록은 [2026-12-09-fcm-dryrun-measure-runner](../docs/decisions/2026-12-09-fcm-dryrun-measure-runner.md), 결과는 [results/2026-12-09-fcm-dryrun-throughput.md](results/2026-12-09-fcm-dryrun-throughput.md).

#### 12-1. 전제

- **dev와 prod는 같은 Firebase 프로젝트다.** 측정 트래픽이 운영 한도(프로젝트 분당 60만)를 함께 쓴다(dry run이 한도에 잡히는지는 미확인). 스크립트는 KST 09:55~10:12(운영 질문 도착 알림 10:03)와 매시 :00/:15/:30/:45 앞뒤 2분을 피해서만 시작한다. 한 회차(20묶음)는 앱 기동을 빼면 수십 초 안에 끝난다(결과 문서).
- **운영(prod)에서는 실행하지 않는다.** 빈은 `fcm-dryrun & !prod`에서만 등록되고, dryRun은 코드에 `true`로 고정돼 있다.
- `loadtest/.env`(커밋하지 않음)에 `FIREBASE_CREDENTIALS_BASE64`(서비스 계정 JSON의 base64 한 줄)가 있어야 한다. 비어 있으면 `FirebaseConfig`가 꺼지고 Runner는 `skipped` 로그만 남긴다.
- **주 측정은 실제 토큰이다.** 가짜 토큰(모두 `UNREGISTERED`)은 묶음당 시간이 실제 토큰의 3배 넘게 걸려 실제 경로를 대신하지 못했다(결과 문서). 가짜 토큰 회차는 기기 영향 없이 "병렬도를 올려도 처리량 상한이 같은지"를 볼 때만 쓴다.
- 실제 토큰은 `loadtest/.env`의 `FCM_DRYRUN_REAL_TOKEN`을 쓴다. `--with-real-token`이면 compare 단계(가짜1·실제1·가짜1)를, `--real-token-measure`를 더하면 measure·probe 단계도 실제 토큰으로 보낸다. 같은 기기에 보내므로 스크립트가 직전 실제 토큰 회차와 90초 넘게 띄우고, 어느 묶음이든 `QUOTA_EXCEEDED`가 오면 앱이 이후 발송을 멈춘다(`result=quota-stopped`). 로그에는 토큰 앞 6자·뒤 4자만 남고, 스크립트가 끝난 뒤 로그에 토큰 전체가 있으면 지우고 실패로 끝낸다. 토큰 값은 결과 문서·이슈·PR에 쓰지 않는다.
- DB 데이터는 쓰지 않지만 앱 기동에 Postgres·Redis가 필요하다. 다른 작업 폴더와 겹치지 않게 10-1대로 이 폴더 전용 `LOADTEST_PROJECT`·포트를 쓴다. Prometheus·Grafana는 띄우지 않아도 된다.

#### 12-2. 로컬 실행

```bash
# 0) 이 폴더 전용 이름인지 확인하고 DB·Redis만 기동
docker compose -f loadtest/docker-compose.yml config | grep '^name'
docker compose -f loadtest/docker-compose.yml up -d --wait postgres redis

# 1) jar 빌드 (코드가 바뀌었을 때만)
./gradlew bootJar

# 2) 측정 (Git Bash). 회차마다 앱을 새로 띄워 첫 호출(warmup)을 따로 잰다
bash loadtest/scripts/run-fcm-dryrun-measure.sh --label real-c1-1 --bundles 20 --concurrency 1 --probe-count 10 --with-real-token --real-token-measure
bash loadtest/scripts/run-fcm-dryrun-measure.sh --label real-c4-1 --bundles 20 --concurrency 4 --with-real-token --real-token-measure
# 가짜 토큰(기기 영향 없음): 병렬도에 따른 상한 확인용
bash loadtest/scripts/run-fcm-dryrun-measure.sh --label c4-1 --bundles 20 --concurrency 4
```

결과는 `loadtest/results/raw/<RUN_ID>-fcm-dryrun-<label>-app.log`(앱 로그 전체)와 `-summary.txt`(조건, 결과, `FCM dry run` 줄)다. 로그 줄의 뜻은 다음과 같다.

| 줄 | 뜻 |
|---|---|
| `FCM dry run bundle phase=… token=fake\|real index=… elapsedMs=… success=… failure=… errors={…}` | `sendEach` 한 번. `offsetMs`는 그 단계 시작부터 이 묶음 시작까지. `errors`는 `MessagingErrorCode`별 개수(코드 없으면 `UNKNOWN`) |
| `FCM dry run phase summary phase=… token=… bundles=… messages=… wallMs=… throughputPerSec=…` | 단계 처리량 = 메시지 수 ÷ (첫 묶음 시작 ~ 마지막 묶음 끝) |
| `phase=warmup` | 기동 뒤 첫 호출(인증 토큰 발급·연결 수립 포함, 추정) |
| `phase=compare` | 가짜1·실제1·가짜1(`token=` 칸으로 구분). 단계 요약은 `token=mixed` |
| `FCM dry run measurement stopped: QUOTA_EXCEEDED` | 한도 브레이크. 이후 발송 없음 |
| `phase=probe` | 토큰 1개짜리 순차 호출. 요청 1건 왕복의 하한 |

#### 12-3. dev 서버 실행 (PR 머지 뒤, 사람이 GitOps 수정)

dev 서버는 develop push로만 배포된다(`.github/workflows/cd.yml`). Runner가 develop에 들어간 뒤에 한다.

1. GitOps `apps/tikitak-be/dev/docker-compose.yaml`의 app `environment`에서 `SPRING_PROFILES_ACTIVE: dev`를 `dev,fcm-dryrun`으로 바꾸고 `FCM_DRYRUN_RUN_ON_STARTUP: "true"`를 추가한다. 필요하면 `FCM_DRYRUN_CONCURRENCY`, `FCM_DRYRUN_BUNDLES`, `FCM_DRYRUN_PROBE_COUNT`도 넣는다. 실제 토큰(`FCM_DRYRUN_REAL_TOKEN`)은 GitOps 저장소에 평문으로 넣지 않는다. 실제 토큰으로 재려면 Komodo 스택 변수에 `FCM_DRYRUN_REAL_TOKEN`을 넣고, GitOps에는 `FCM_DRYRUN_REAL_TOKEN: ${FCM_DRYRUN_REAL_TOKEN}`와 `FCM_DRYRUN_REAL_TOKEN_MEASURE: "true"`만 둔다(2026-12-12 #252 dev 측정 방식). 가짜 토큰만으로 잰 값은 처리량 판정에 쓰지 않는다.
2. 12-1의 시각 구간을 피해 Komodo에서 재배포한다. dev Runner에는 로컬 스크립트의 시각 검사가 없으므로 사람이 시각을 고른다. 앱이 뜨면 측정이 한 번 돌고 Komodo 로그에 `FCM dry run` 줄이 남는다. 그 줄을 `loadtest/results/raw/`에 저장한다.
3. 동시 1과 동시 4를 각각 재려면 `FCM_DRYRUN_CONCURRENCY`를 바꿔 재배포한다.
4. **끝나면 1번에서 바꾼 줄을 되돌리고, Komodo 스택 변수의 실제 토큰도 지운다.** CD는 이미지 태그만 바꾸므로, 되돌리지 않으면 재시작할 때마다 측정이 다시 돈다.

### 13. 장소 검색 격리 측정 (#250)

카카오 장소 검색이 느려지거나 실패할 때, 장소 검색과 무관한 조회 API(#232 mixed 8종)가 느려지는지 잰다. 장소 검색이 카카오를 기다리는 동안 DB 커넥션을 잡는지도 본다. 계약: [docs/contracts/2026-12-23-place-search-isolation-baseline.md](../docs/contracts/2026-12-23-place-search-isolation-baseline.md). 결과: [results/2026-12-23-place-search-isolation-baseline.md](results/2026-12-23-place-search-isolation-baseline.md).

**실제 카카오 API에 요청하지 않는다.** 앱은 `loadtest/.env`의 `KAKAO_MAP_BASE_URL=http://localhost:58080`(가짜 카카오 서버)으로 장소 검색을 보내고, `KAKAO_MAP_REST_API_KEY`는 가짜 값이다. 래퍼는 측정 k6 전에 장소 검색 1건을 보내 가짜 서버가 받았는지 확인하고, 받지 않았으면 멈춘다(13-5).

#### 13-1. 전제

- #232 성장 시드(6-4)와 그 k6 대상(6-4-5 `targets.json`, 8-1 `comment-feeds.json`). k6 env는 `PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0`(6-4-5).
- `loadtest/.env`가 최신 `.env.example`의 아래 두 줄을 갖고 있어야 한다. 예전에 복사한 `.env`에는 없으니 직접 더하고 앱을 다시 띄운다.
  - `KAKAO_MAP_BASE_URL=http://localhost:58080` (없으면 앱이 실제 카카오 주소로 요청한다. 보호 확인에서 멈춘다)
  - `SERVER_TOMCAT_MBEANREGISTRY_ENABLED=true` (없으면 `-hikari.csv`의 Tomcat 열이 비어 있다)
- 가짜 카카오 서버(13-2)를 앱과 같은 호스트에서 띄운다. Node 22(표준 라이브러리만, npm 설치 없음).

#### 13-2. 가짜 카카오 서버 (`fake-kakao/server.mjs`)

```bash
node loadtest/fake-kakao/server.mjs     # 다른 창에서 포그라운드로. Ctrl+C로 종료
```

| 항목 | 값 |
|---|---|
| API 포트 | `FAKE_KAKAO_PORT`(기본 58080). `GET /v2/local/search/keyword.json` → 카카오 응답 형식(meta + documents 15건)의 고정 JSON. 다른 경로는 404 |
| 제어 포트 | `FAKE_KAKAO_CONTROL_PORT`(기본 58081). API 포트를 닫는 `refuse`에서도 조건을 되돌릴 수 있게 따로 둔다 |
| 바인드 | `FAKE_KAKAO_HOST`(기본 `127.0.0.1`) |
| `POST /__control` | `{"mode":"ok\|delay\|status\|hang\|refuse","delayMs":N,"status":N}`. `delay`는 `delayMs` 필수, `status`는 생략 시 500 |
| `GET /__control` | 현재 설정 |
| `GET /__stats` | `byMode.<mode>.{received, completed, inFlight, clientAborted, serverAborted}`, `notFound`, `config`, `apiListening`, `startedAt` |
| `POST /__stats/reset` | 통계를 0으로 |

모드 동작과 세부 사항(h2c 업그레이드 요청 처리, refuse가 열린 연결을 끊는 방식)은 `server.mjs` 머리 주석에 있다.

셸에서 제어할 때는 `scripts/lib/fake-kakao.sh`를 source한다(래퍼도 이것을 쓴다). 제어 주소는 `FAKE_KAKAO_CONTROL_URL`(기본 `http://127.0.0.1:58081`)이다.

```bash
source loadtest/scripts/lib/fake-kakao.sh
fk_require_running                 # 제어 포트 응답 확인
fk_set_mode delay 1000             # ok | delay <ms> | status [코드] | hang | refuse
fk_received ok                     # 그 모드의 received
fk_wait_inflight_zero 30           # 진행 중 요청이 0이 될 때까지(최대 30초)
fk_dump_stats /tmp/s.json && fk_stats_table /tmp/s.json
fk_reset_stats
fk_set_mode ok                     # C1로 되돌림
```

#### 13-3. 조건

| 조건 | 가짜 카카오 | `place` 시나리오 |
|---|---|---|
| C0 | ok | 없음(`PLACE_OFF=1`). 고정 부하만 같은 시간 |
| C1 | ok (즉시 정상 응답) | 있음 |
| D100 / D1000 / D3000 / D4500 | delay 100 / 1000 / 3000 / 4500ms 뒤 정상 응답(4500은 앱 요청 타임아웃 5초 바로 아래. 5000이면 타임아웃으로 끝나 FHANG과 같아진다) | 있음 |
| F5XX | status 500 | 있음 |
| FHANG | hang (응답하지 않음. 앱의 요청 타임아웃 5초로 끝난다) | 있음 |
| FREFUSE | refuse (API 포트를 닫음. 연결 거부) | 있음 |

이 표는 `run-place-isolation-measure.sh`의 `CONDITION_TABLE` 하나에서 정한다. 조건을 더할 때도 그 표만 고친다.

k6 시나리오(`k6/place-search-isolation.js`)는 두 개를 동시에 돌린다.

- `fixed`: 8-2와 같은 8종·비중, `FIXED_RATE` RPS(`constant-arrival-rate`). 길이는 `place` 전체 길이와 같다(기본 12분 50초).
- `place`: `GET /api/v1/places/search`만. `PLACE_RATES`(기본 `1,2,5,10,20,40`) 단계마다 `STAGE_DURATION`(기본 2m) 유지, 사이 `TRANSITION`(기본 10s) 선형 전환(`ramping-arrival-rate`). 검색어·좌표·반경은 `k6/lib/place/search.js`의 고정 목록에서 하나씩 고른다(가짜 서버는 쿼리를 보지 않는다).
- 두 시나리오 요청 모두에 장소 검색 단계 태그를 붙인다: 유지 구간 `p001`, `p002`, `p005`, `p010`, `p020`, `p040`, 전환 구간 `transition`. C0도 단계 계획은 그대로라 같은 태그로 C1 이후와 비교한다.
- VU는 시나리오별: `MAX_VUS_FIXED`(기본 300), `MAX_VUS_PLACE`(기본 400. 40 RPS × 5초 대기 ≈ 200의 2배). `fixed`가 `place` 때문에 VU 부족으로 dropped되지 않게 나눴다.
- threshold는 모두 항상 통과하는 조건이다(단계별 하위 지표를 요약에 남기려고 건다). k6 종료 코드로 판정하지 않는다.
- `PLACE_RATES=`(빈 값)이면 단계 계획이 없고 `fixed`만 `FIXED_DURATION`(기본 5m) 돈다(동작 확인용).

#### 13-4. 고정 부하(`FIXED_RATE`) 정하기

고정 부하는 **이 PC에서 잰 상한의 60%**다(계약 결정 5). #232의 50 RPS는 다른 PC 값이라 그대로 쓰지 않는다.

1. 성장 시드를 넣고 앱을 띄운 뒤, 장소 검색 없이 ramp를 한 번 돈다(기본 단계 25/50/100/200/400, 약 11분 + 웜업 2분).
   ```bash
   PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0 bash loadtest/scripts/run-measure.sh ramp
   ```
2. 상한 = 단계별 표(`-k6.log`)에서 P95 < 300ms·실패율 < 1%이고 그 단계에 `dropped_iterations`가 없는(`-k6-metrics.csv.gz`) 가장 높은 단계 RPS.
3. `FIXED_RATE` = 상한 × 0.6을 10 단위로 내린 값. 예: 상한 100 → 60. 결과 문서에 ramp RUN_ID·단계 값과 계산을 적는다.

#### 13-5. 실행 (`scripts/run-place-isolation-measure.sh`)

```bash
# 조건 하나 (가짜 카카오 서버와 앱이 떠 있어야 한다)
PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0 FIXED_RATE=60 bash loadtest/scripts/run-place-isolation-measure.sh C1

# 9조건을 잠금 한 번 안에서 연달아. C0을 같은 앱 기동에서 먼저 재서 비교 기준으로 쓴다(#232에서 회차마다 p95가 3배까지 달랐다)
bash loadtest/scripts/measure-lock.sh bash -c '
  export PICK=member BIG_TEAM_RATIO=0 HEAVY_COMMENT_RATIO=0 FIXED_RATE=60
  for c in C0 C1 D100 D1000 D3000 D4500 F5XX FHANG FREFUSE; do
    bash loadtest/scripts/run-place-isolation-measure.sh "$c"; rc=$?
    echo "== $c exit $rc"
    [ "$rc" -eq 1 ] || [ "$rc" -eq 2 ] && break   # 1: 보호 확인·hook·웜업 대기 실패, 2: 사용법·앱 응답 없음
  done'
```

래퍼가 하는 일(순서):

0. `loadtest/.env`의 `KAKAO_MAP_BASE_URL`이 `http://localhost` 또는 `http://127.0.0.1`의 가짜 카카오 API 포트(`FAKE_KAKAO_PORT`, 기본 58080)인지 본다. 아니면 잠금을 잡기 전에 멈춘다(종료 코드 1). 2(a)의 보호 확인 전에도 한 번 더 본다
1. PC 공용 잠금(10-4)을 잡는다. 아래는 모두 잠금 안이라, 잠금을 기다리는 다른 실행이 측정 중인 가짜 카카오 조건을 바꾸지 않는다. 가짜 카카오 제어 포트 확인, C1(ok)로 둔다. 웜업 동안 C1이다
2. `run-measure.sh place <조건>`(8-4)을 `K6_SCRIPT=loadtest/k6/place-search-isolation.js`와 hook으로 부른다: (1에서 잡은 잠금 안이라 다시 잡지 않는다) 웜업(read-api-baseline.js mixed 비중 2분, 8-0) → 남은 요청 대기 →
   **PRE hook**: (a) 실제 카카오 보호 — C1에서 `k6/place-search-probe.js`로 장소 검색 1건을 보내 가짜 카카오 `ok` `received`가 정확히 1 늘었고 응답이 200인지 본다. 아니면 hook이 실패해 측정 k6를 돌리지 않고 멈춘다(종료 코드 1). (b) 조건 모드로 바꾸고 가짜 카카오 통계를 0으로 →
   `pg_stat_statements` reset → Hikari 샘플러 → 측정 k6 → 샘플러 종료 →
   **POST hook**: 가짜 카카오 통계 저장, 단계별 dropped 집계, 단계 유효성 확인(13-6) → `pg_stat_statements` 덤프 → 단계별 Hikari active/pending 최대값
3. 끝나면(실패·Ctrl+C 포함) 가짜 카카오를 C1로 되돌리고 진행 중 요청이 0이 될 때까지 기다린다

조건 하나는 웜업 2분 + 측정 12분 50초에 외부 부하 샘플러 준비(10초 안팎, 10-5)·남은 요청 대기·덤프 시간이 더해진다(계산, 약 15분). 9조건이면 약 2시간 15분 이상이다.

`run-measure.sh`의 확장점은 다른 측정에도 쓸 수 있다. 셋 다 주지 않으면 확장 전과 같은 명령이 같은 순서로 돈다(머리 주석).

| env | 뜻 |
|---|---|
| `K6_SCRIPT` | 측정 k6 스크립트(기본 `loadtest/k6/read-api-baseline.js`). 웜업은 계속 read-api-baseline.js |
| `PRE_MEASURE_HOOK` | 웜업·남은 요청 대기 뒤, reset·샘플러 시작 전에 `bash -c`로 실행. 실패하면 측정 중단 |
| `POST_MEASURE_HOOK` | k6·샘플러 종료 뒤, 덤프 전에 실행. 실패해도 덤프는 한다 |

hook에는 `MEASURE_PREFIX`(결과 파일 접두사)가 env로 간다. `MODE=place`는 `K6_SCRIPT`가 있어야 하고, ramp처럼 `--out csv=...-k6-metrics.csv.gz`와 단계별 Hikari 최대값을 낸다.

#### 13-6. 결과 파일과 판정

결과는 `loadtest/results/raw/<RUN_ID>-place-<조건>-*`다(8-4의 파일 + 아래).

| 파일 | 내용 |
|---|---|
| `-k6-summary.json` | `meta`(조건, `fixedRate`, `placeRates`, 시나리오, 단계 일정, 검색어 목록), `judgement`(단계별 판정), 모든 지표 |
| `-k6.log` | 단계별 고정 부하 API 표, 판정 줄과 "처음 불합격", 장소 검색 단계별 표(응답 시간 분포·실패율·outcome 수), outcome별 응답 시간 |
| `-stages.csv` | 단계 구간의 절대 시각(epoch ms). 전환 구간 포함 |
| `-dropped-by-stage.csv` | `-stages.csv` 구간별 `dropped_iterations`(`fixed_dropped`, `place_dropped`). k6 CSV의 시각이 초 단위라 경계에서 1초 오차가 있다 |
| `-k6-metrics.csv.gz` | 요청 단위 원시 지표. 장소 검색의 정확한 상태 코드·`code` 분포는 `place_outcomes` 줄(`status` 열, `extra_tags`의 `code`·`outcome`·`stage`)로 센다 |
| `-probe-k6.log` | 보호 확인 요청 1건 결과(`place probe status=... code=... outcome=...`) |
| `-fake-kakao-start.json` | 조건 적용·통계 초기화 직후 `/__stats`(`config`에 조건 모드) |
| `-fake-kakao-stats.json` / `.txt` | k6 종료 뒤 `/__stats`와 모드별 표(받은 요청·완료·진행 중·클라이언트가 끊음) |
| `-hikari.csv` | 8-4와 같다. acquire·Tomcat 열로 장소 검색 단계별 커넥션 대기와 스레드 점유를 본다 |
| `-stage-validity.txt` | 유지 단계별 판정·`place_dropped`·유효 여부(아래). 무효 단계가 있으면 래퍼가 경고하고 종료 코드 1을 낸다 |

판정(계약 "측정 설계"): 유지 단계마다 **고정 부하 API 중 하나라도** P95 > 300ms 또는 실패율 ≥ 1%이거나 그 단계 `fixed_dropped` > 0이면 불합격이다. 조건별로 처음 불합격한 장소 검색 RPS를 낸다.

- 실패율의 분모에는 요청을 보내지 못한 대상 선택 실패(`pick_failures`)도 넣는다: (HTTP 실패 + 대상 선택 실패) / (요청 수 + 대상 선택 실패). 불합격 사유에는 `(대상 선택 실패 N)`이 붙는다.
- 불합격 사유가 없는데 표본이 하나도 없는 API(요청도 대상 선택 실패도 0)가 있으면 그 단계는 `NO_DATA`다(사유 `표본 없음: ...`). 합격으로 세지 않는다.

- P95·실패율 판정은 k6 요약이 한다(`-k6.log`의 판정 줄, `judgement.stages[].verdict`). 요약에는 단계별 dropped가 없으므로(`dropped_iterations`에는 단계 태그가 붙지 않는다) `-dropped-by-stage.csv`의 `fixed_dropped`를 함께 본다.
- 전환 구간(`transition`)은 판정하지 않는다.
- 장소 검색 outcome: `ok`(200·success), `place001`(카카오 호출 실패. 5xx·무응답·연결 거부가 모두 이것), `other_code`, `no_code`, `bad_body`, `network_error`(k6가 응답을 못 받음). 원인은 응답 시간과 앱 로그로 나눈다(타임아웃·연결 거부도 앱 로그에는 `response parsing failed`로 찍힌다).
- `place`의 dropped(`place_dropped`)는 판정에 쓰지 않는다. 장소 검색이 목표 RPS에 못 미쳤다는 뜻이라 결과 문서에 같이 적는다.
- 다만 합격(`PASS`)한 단계에서 `place_dropped` > 0이면 그 단계는 목표 RPS를 다 걸지 못하고 합격한 것이라 무효다(`-stage-validity.txt`의 `valid=no`). `MAX_VUS_PLACE`를 늘려 다시 잰다. 불합격 단계는 덜 걸고도 불합격했으므로 유효로 둔다.

#### 13-7. 주의

- **실제 카카오 주소를 쓰지 않는다.** `KAKAO_MAP_REST_API_KEY`에 실제 키를 넣지 않는다. 래퍼는 `.env`의 주소를 먼저 확인하지만, 앱을 다른 env로 띄웠다면 그 확인을 지나 보호 확인 요청 1건이 그 주소로 갈 수 있다. 보호 확인이 실패하면 앱을 띄운 env와 재기동 여부부터 본다.
- 가짜 서버는 받은 요청을 모두 센다. 측정 중에 다른 클라이언트(수동 `curl` 등)가 가짜 서버를 부르면 보호 확인이 실패하거나 통계가 섞인다.
- `refuse`를 `curl`로 확인하면 Windows Git Bash의 `curl`은 닫힌 포트에서 약 2초 뒤 실패한다(curl 쪽 동작). 앱의 JDK HttpClient는 40ms 안에 실패했다(`server.mjs` 머리 주석, 2026-12-23 확인). curl의 2초를 연결 거부 지연으로 적지 않는다.
- 같은 PC의 다른 작업 폴더가 가짜 서버 포트를 쓰면 `FAKE_KAKAO_PORT`·`FAKE_KAKAO_CONTROL_PORT`를 바꿔 띄우고, `FAKE_KAKAO_CONTROL_URL`과 `.env`의 `KAKAO_MAP_BASE_URL`도 맞춘다.
- 래퍼가 C1로 되돌리지 못했다는 메시지가 나오면 다음 측정 전에 `source loadtest/scripts/lib/fake-kakao.sh; fk_set_mode ok`를 직접 실행한다.
