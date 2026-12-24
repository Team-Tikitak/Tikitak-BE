# 작업 계약: 장소 검색(카카오) 지연·실패가 다른 조회 API에 주는 영향 베이스라인

- **관련 이슈**: #250
- **브랜치**: `test/#250-place-search-isolation` (origin/develop cea447b에서 분기)
- **상태**: 완료 (2026-12-24, PR #257)

## 목표
카카오 장소 검색이 느려지거나 실패할 때, 장소 검색과 무관한 조회 API(#232 mixed)가 느려지는지 로컬에서 재고 베이스라인을 남긴다.
조건별로 조회 API가 합격 기준을 처음 넘는 장소 검색 RPS를 찾고, 장소 검색이 카카오를 기다리는 동안 DB 커넥션을 잡는지 확인한다.
**측정과 원인 확인까지만 한다.** 개선(트랜잭션 분리, 동시 호출 제한, 타임아웃 조정, circuit breaker, 캐시)은 후속 이슈로 넘긴다.

## 결정 사항 (2026-12-23 사람 선택: 권장안)
1. **가짜 카카오 서버**: Node 22 표준 라이브러리만 쓰는 파일 하나(`loadtest/fake-kakao/server.mjs`). 호스트에서 실행한다(앱도 호스트에서 돈다).
   - 포트 두 개: API(기본 58080)와 제어(기본 58081). 제어 포트가 따로 있어야 "연결 거부" 조건에서 API 포트를 닫아도 조건을 되돌릴 수 있다.
   - 제어 엔드포인트로 조건을 실행 중에 바꾼다. 조건마다 앱을 재시작·재웜업하지 않는다.
2. **설정**: `kakao.map.base-url` 하나만 추가한다. 경로(`/v2/local/search/keyword.json`)와 타임아웃(connect 3s, 요청 5s)은 코드에 그대로 둔다. 주소 조립과 헤더를 확인하는 단위 테스트를 하나 추가한다.
3. **실패 유형**: 5xx, 응답 없음(연결을 받고 답하지 않음 → 요청 타임아웃 5초), 연결 거부(포트 닫힘 → 즉시 실패). 연결 타임아웃 3초(SYN 무응답)는 로컬에서 재현하기 어려워 범위에서 빼고 결과 문서 "측정하지 않은 것"에 적는다.
4. **조건·단계·반복**: 아래 "측정 설계". 전체를 1회 재고, 불합격 경계가 나온 조건과 `CONTAMINATION: POSSIBLE` 회차만 1회 더 잰다(README 10-5).
5. **고정 부하**: #232 성장 시드 위에서 mixed, **이 PC에서 잰 상한의 60%**. 고정 부하 자체가 기준에 가까우면 장소 검색 때문인지 가릴 수 없어서다.
   - #232의 상한(50 RPS, [2026-11-28-growth-baseline.md](../../loadtest/results/2026-11-28-growth-baseline.md) 요약)은 다른 PC(i7-8565U, Docker 8 CPU)에서 잰 값이라 그대로 쓰지 않는다. 이 PC는 Intel Core Ultra 5 125H(논리 18), 메모리 15,964MB이고, 2026-12-23 시점 Docker는 `.wslconfig` 때문에 CPU 2·메모리 4GB였다(`docker info`).
   - 그래서 시드 뒤 장소 검색 없이 `run-measure.sh ramp`(기본 단계 25/50/100/200/400)를 한 번 돌려 상한을 정하고, 고정 부하 RPS는 그 60%를 10 단위로 내린 값으로 한다. 결과 문서에 근거를 적는다.
6. **장소 검색 시간 상한**은 이번 결과를 보고 결과 문서에서 제안만 한다(이슈 본문).
7. **유지보수 원칙 (2026-12-23 사람 지시: 추상화를 적극적으로 써서 파일을 관리한다)**
   - 새로 만드는 코드는 역할별 모듈로 나눈다. 파일 하나에 여러 역할(고정 데이터, 상태, 서버, 유틸)을 몰아 두지 않는다.
   - 기존 측정 도구와 겹치는 기능은 복사하지 않고 재사용한다. 재사용을 위해 기존 파일을 고칠 때는 **기본 동작이 그대로**인 확장점(env, hook)만 더한다.
   - k6 공용 모듈은 `k6/lib/` 아래 역할별 폴더로 나눈다(2026-12-23 사람 지시, 측정 뒤 커밋 6): `common/`(env 파싱, 토큰, 단계 계획, 요약 유틸), `read/`(조회 API 요청·입력 데이터·대상 고르기), `place/`(장소 검색 요청·응답 판정·요약). import 경로만 바뀌고 코드 본문은 그대로라 재측정하지 않는다. 같음은 `k6 inspect` 10종(read-api-baseline 5, place-search-isolation 4, probe 1)의 출력이 옮기기 전과 바이트 단위로 같은 것으로 확인한다.
   - 기존 스크립트끼리 이미 중복된 함수(`env_file_value`, `normalize_dir` 등, run-measure·run-batch-measure·run-fcm-dryrun-measure)는 이번에 고치지 않는다. 그 측정들을 다시 검증해야 해서 범위가 커진다. 결과 문서의 후속 이슈 후보에 적는다.

## 측정 설계

| 조건 | 가짜 카카오 동작 |
|---|---|
| C0 | 장소 검색 없음(고정 부하만, 같은 시간) |
| C1 | 즉시 정상 응답 |
| D100 / D1000 / D3000 / D4500 | 0.1 / 1 / 3 / 4.5초 뒤 정상 응답 (D5000에서 바꿈. 아래 6 스모크) |
| F5XX | 즉시 HTTP 500 |
| FHANG | 연결을 받고 응답하지 않음(앱의 요청 타임아웃 5초로 끝남) |
| FREFUSE | API 포트를 닫음(연결 거부) |

- k6 시나리오 두 개를 동시에 돌린다.
  - `fixed`: mixed 비중(read-api-baseline.js와 같은 8종), `FIXED_RATE` RPS 고정(결정 5. 2026-12-23 측정은 240), 전 구간.
  - `place`: 장소 검색만, RPS 1 → 2 → 5 → 10 → 20 → 40. 단계 2분, 전환 10초. 요청마다 단계 태그를 붙인다.
- 판정은 단계별로 한다. **고정 부하 API 중 하나라도** p95 > 300ms 또는 실패율 ≥ 1%이거나 `fixed`의 dropped_iterations > 0이면 그 단계를 불합격으로 본다. 조건별로 "처음 불합격한 장소 검색 RPS"를 표로 낸다.
- 측정 전 웜업은 README 8-0 규칙(mixed 비중 2분)을 따르고, 웜업 동안 가짜 카카오는 C1 상태로 둔다.
- 1회분 소요(계산): 조건당 웜업 2분 + 단계 6 × 2분 10초 ≈ 15분, 9조건 ≈ 2시간 15분.

### 측정 전에 계산해 둔 예상치 (추정, 측정으로 확인)
- 고정 부하가 30 RPS라면 평균 커넥션 점유 ≈ 30 × 요청당 2회 × 약 51ms ≈ 3개(#232 7-4의 점유 시간으로 계산. 다른 PC 값이라 이 PC의 ramp 결과로 다시 계산한다). 아래 숫자는 남는 커넥션을 약 7개로 놓은 예다.
- 장소 검색이 카카오 지연 d초 동안 커넥션 1개를 잡는다면, Hikari가 차는 장소 검색 RPS ≈ 7 / d: D4500 약 1.6, D3000 약 2.3, D1000 약 7, D100 약 70(단계 밖).
- Tomcat 스레드(기본 200)가 차는 RPS ≈ 200 / d: D4500 약 44. 트랜잭션을 분리해도 이 한계는 남으므로 두 한계를 결과 문서에서 구분한다.
- 커넥션을 못 얻은 요청은 Hikari `connectionTimeout`(기본 30초)까지 기다린다. 조회 API는 실패율보다 p95가 먼저 무너질 것으로 본다.

## 범위: 건드려도 되는 파일
- `src/main/java/kusitms/spin/tikitak/global/config/KakaoMapProperties.java` (`baseUrl` 추가)
- `src/main/java/kusitms/spin/tikitak/service/place/PlaceService.java` (상수 주소 대신 `baseUrl` + 경로. 그 외 로직·`@Transactional`·타임아웃은 바꾸지 않는다)
- `src/main/resources/application.yaml` (`kakao.map.base-url` 한 줄)
- `src/test/java/kusitms/spin/tikitak/service/place/PlaceServiceTest.java` (신규)
- `loadtest/fake-kakao/` (신규)
- `loadtest/k6/place-search-isolation.js`, `loadtest/k6/place-search-probe.js` (신규), `loadtest/k6/lib/` (신규, 아래 공용 코드 추출 시)
- `loadtest/k6/read-api-baseline.js` (공용 코드를 `lib/`로 옮기는 것만. 요청 구성·비중·옵션은 그대로)
- `loadtest/scripts/run-place-isolation-measure.sh` (신규), `loadtest/scripts/lib/fake-kakao.sh` (신규, 가짜 서버 제어 함수), `loadtest/scripts/hikari-sampler.sh` (열을 **뒤에만** 추가)
- `loadtest/scripts/run-measure.sh` (확장점만 추가: `K6_SCRIPT`, 측정 전·후 hook. env를 주지 않으면 지금과 같은 동작)
- `loadtest/.env.example`, `loadtest/README.md` (13절 추가, 구성·고정 환경값 표 갱신)
- `loadtest/results/<측정일>-place-search-isolation-baseline.md` (신규)
- `docs/lessons-log.md` (해당 시)

## 항목별 작업
1. **설정 분리**: `KakaoMapProperties`에 `@NotBlank @DefaultValue("https://dapi.kakao.com") String baseUrl`. `application.yaml`에 `base-url: ${KAKAO_MAP_BASE_URL:https://dapi.kakao.com}`. `PlaceService`는 `baseUrl + "/v2/local/search/keyword.json"`으로 조립한다.
   - 코드 기본값을 두는 이유: `src/test/resources/application.yaml`이 main의 `application.yaml`을 가려서, yaml 기본값만 두면 테스트 컨텍스트에서 `@NotBlank`가 깨질 수 있다.
2. **가짜 카카오 서버** (진입점 `loadtest/fake-kakao/server.mjs` + 역할별 모듈 `loadtest/fake-kakao/lib/*.mjs`. 사용법은 루트 README 13절에)
   - 모듈 경계: 고정 응답, 모드 설정·검증, 통계, API 서버(열기·닫기), 제어 서버, HTTP 유틸. 진입점은 env 읽기·조립·시작·종료만 한다.
   - API 포트: `GET /v2/local/search/keyword.json` → 카카오 응답 형식(meta + documents 15건)의 고정 JSON. 그 외 경로는 404.
   - 제어 포트: `POST /__control` `{"mode":"ok|delay|status|hang|refuse","delayMs":N,"status":N}`, `GET /__stats`(모드별 받은 요청 수, 응답 완료 수, 진행 중 수), `POST /__stats/reset`.
   - `refuse`는 API 리스너를 닫고 열린 keep-alive 연결도 끊는다. 다른 모드로 바꾸면 다시 연다.
   - `hang`은 클라이언트가 끊을 때까지 응답하지 않는다(서버 쪽 타이머 없음).
   - 기본 바인드는 `127.0.0.1`.
3. **Tomcat 지표**: `.env.example`에 `SERVER_TOMCAT_MBEANREGISTRY_ENABLED=true`와 `KAKAO_MAP_BASE_URL=http://localhost:58080`을 추가한다. `hikari-sampler.sh`에 Hikari acquire(count/sum/max)와 API 포트 Tomcat 커넥터의 busy/current/max 열을 기존 열 뒤에 추가한다.
4. **k6** (`place-search-isolation.js`): 위 두 시나리오. read-api-baseline.js의 토큰 서명·대상 선택·요청 생성은 `lib/`로 옮겨 두 스크립트가 함께 쓴다(복사하지 않는다). 장소 검색 요청은 고정 검색어 목록 중 하나와 좌표·반경을 넣는다. 요약 JSON에 단계 × API별 p95·실패율, 장소 검색의 상태 코드·`code` 분포와 응답 시간을 남긴다.
5. **측정 래퍼** (`run-place-isolation-measure.sh <조건>`): 잠금·웜업·pg_stat_statements·샘플러·외부 부하 기록은 `run-measure.sh`를 그대로 쓴다(복사하지 않는다). 래퍼는 조건 설정과 가짜 카카오 통계만 맡는다.
   - `run-measure.sh`에 확장점을 더한다: `K6_SCRIPT`(기본 `loadtest/k6/read-api-baseline.js`), `PRE_MEASURE_HOOK`(웜업·남은 요청 대기 뒤, 샘플러 시작 전에 실행), `POST_MEASURE_HOOK`(k6 종료 뒤 실행). 셋 다 주지 않으면 지금과 같은 순서·명령이다. 웜업은 계속 read-api-baseline.js(mixed 비중)로 한다.
   - 순서: 가짜 카카오 C1 → `run-measure.sh`(웜업 → PRE hook: 조건 설정·통계 초기화 → 샘플러 → k6 → POST hook: 통계 덤프) → C1 복구. 결과는 `results/raw/<RUN_ID>-place-<조건>-*`.
   - 가짜 카카오 제어(`set_mode`, `reset_stats`, `dump_stats`, `wait_inflight_zero`)는 `loadtest/scripts/lib/fake-kakao.sh`에 두고 source해서 쓴다.
   - 구현에서 정한 것(2026-12-23, 커밋 3):
     - 실제 카카오 보호 확인은 PRE hook 첫 단계(웜업 뒤, 측정 k6 전)에서 한다. `run-measure.sh`가 정한 BASE_URL·JWT_SECRET을 그대로 쓰려는 것이다. 웜업은 장소 검색을 부르지 않으므로 그 전에 카카오로 요청이 갈 일이 없다. 대가는 확인 실패 시 웜업 2분이 버려지는 것.
     - 보호 확인 요청은 `loadtest/k6/place-search-probe.js`(1건, k6 lib의 서명·요청 모듈 재사용)로 보낸다.
     - 단계별 dropped는 k6 요약에 단계 태그가 없어 POST hook이 `-k6-metrics.csv.gz`에서 센다(`-dropped-by-stage.csv`). 장소 검색 요약은 outcome 6분류까지만 넣고, 정확한 status·code 분포는 같은 CSV에서 센다.
     - `FIXED_RATE`는 기본값 없이 필수(결정 5대로 상한 ramp 뒤 정한다).
   - **실제 카카오 보호**: 측정 k6 전에(위 "구현에서 정한 것") 장소 검색 1건을 보내 가짜 카카오 `received`가 1 늘었는지 확인하고, 아니면 k6를 돌리지 않고 멈춘다.
6. **스모크(본 측정 전)**: 5초 지연에서 장소 검색 1건을 보내고, 그동안 Hikari active가 1 오르는지 본다. `HttpClient` 기본 HTTP/2가 `http://`에 보내는 `Upgrade: h2c` 요청을 가짜 서버가 HTTP/1.1로 정상 응답하는지도 여기서 본다.
   - 결과(2026-12-23): 대기 중 active 1·Tomcat busy 1, 끝나고 0. 응답은 5033ms에 500 PLACE001이었다(앱 요청 타임아웃 5초가 먼저 끊음). 5초 지연은 FHANG과 같은 조건이 되므로 사람 승인으로 D5000을 D4500(타임아웃 직전 정상 응답)으로 바꿨다. h2c: 앞서 probe(지연 없음)가 200으로 응답해 가짜 서버가 정상 처리함을 확인했다.
7. **측정과 결과 문서**: 위 "측정 설계". 결과 문서에 조건별 표(처음 불합격 RPS, 단계별 p95·실패율, 장소 검색 응답 시간·상태 분포, Hikari active/pending/acquire, Tomcat busy, 가짜 카카오 받은 요청 수), 커넥션 점유 여부 판정, 개선 후보(후속 이슈)를 적는다.

## 의도된 동작 변경
- 없음. `KAKAO_MAP_BASE_URL`을 주지 않으면 요청 URI가 지금과 문자 단위로 같다(`https://dapi.kakao.com/v2/local/search/keyword.json?...`).
- 리뷰 반영(아래)으로 `base-url` 끝의 `/`는 떼고 경로를 붙인다. 끝에 `/`가 없는 주소(기본값 포함)는 URI가 그대로다.
- `.env.example`의 mbeanregistry는 loadtest 환경에만 적용된다. 이후 loadtest 측정에도 켜지므로 README 고정 환경값 표에 추가하고, 오버헤드는 미확인으로 적는다.

## 완료 조건
- [x] `./gradlew test`, `./gradlew spotlessCheck` 통과
- [x] `PlaceServiceTest`: 로컬 `HttpServer`(JDK)를 `baseUrl`로 줘서 경로가 `/v2/local/search/keyword.json`이고, `query`·`x`·`y`·`radius`·`page`·`size`와 `Authorization: KakaoAK <키>`가 그대로 가는지 확인. 2xx가 아니면 `PLACE001`.
- [x] `KakaoMapProperties`의 `@DefaultValue`와 `application.yaml` 기본값이 둘 다 문자 단위로 `https://dapi.kakao.com`
- [x] `PlaceService`에 `@Transactional(readOnly = true)`·타임아웃 값이 그대로 남아 있음(개선을 섞지 않음)
- [x] 가짜 서버: 모드 5종 각각에서 `curl`로 기대 동작(지연 시간, 500, 무응답, 연결 거부)과 `/__stats` 증가를 확인한 기록이 결과 문서에 있음
- [x] read-api-baseline.js를 공용 코드 추출 후 `MODE=mixed DURATION=10s`로 돌려 요청 비중·상태가 추출 전과 같음
- [x] `run-measure.sh`를 새 env 없이 실행하면 확장 전과 같은 명령이 같은 순서로 실행됨(diff 검토 + 측정 세션에서 `DURATION=10s solo map_pins` 1회)
- [x] 가짜 서버 모듈 분리 뒤 모드 5종 `curl` 확인을 다시 통과함(분리 전 출력과 같은 결과)
- [x] 스모크 결과(Hikari active 변화, h2c 응답)가 결과 문서에 있음
- [x] 9조건 측정 결과와 위 판정 표가 결과 문서에 있고, 모든 수치에 원시 파일 이름이 붙어 있음
- [x] 개선 후보가 후속 이슈로 나눌 수 있는 단위로 정리돼 있음

## 리뷰 반영 (2026-12-24, PR #257 CodeRabbit)
- `PlaceService`: `base-url` 끝의 `/`를 떼고 경로를 붙인다(`//v2/...` 방지). `PlaceServiceTest`에 끝 `//` 주소로 경로가 `/v2/local/search/keyword.json`인지 보는 테스트를 더한다.
- `PLACE_RATES`: 각 값이 양의 정수(`^[1-9][0-9]*$`)가 아니면 k6가 시작 전에 멈춘다(`1.5`가 `1`로 잘리지 않게).
- 단계 판정: 대상 선택 실패(`pick_failures`)를 단계·API별로 세어 실패율 분모·분자에 넣는다. 표본이 없는 API가 있으면 그 단계는 합격이 아니라 `NO_DATA`다.
- 래퍼: 잠금을 잡기 전과 보호 확인 전에 `loadtest/.env`의 `KAKAO_MAP_BASE_URL`이 로컬 가짜 카카오 API 포트인지 본다. POST hook에서 합격 단계의 `place_dropped` > 0을 무효로 표시한다(`-stage-validity.txt`, 경고·종료 코드 1).
- 반복: 결정 4대로 불합격 경계가 나온 4조건(D1000·D3000·D4500·FHANG)을 위 수정이 들어간 jar와 스크립트로 1회 더 재고, 처음 불합격 RPS가 1회차와 같은지 결과 문서에 적는다(1회차에 빠뜨린 것을 리뷰에서 지적받음). 반복 중 PC가 절전 대기(Modern Standby)에 들어간 회차는 경계 비교에 쓰지 않고, FHANG은 측정 동안 절전 대기를 막고 한 번 더 쟀다(2026-12-24 사람 승인). 결과 문서 3-4.
- 적용하지 않음: 가짜 서버 204 응답의 `Content-Length`. 측정은 5xx 모드에서 500만 쓰고 204를 보내는 조건이 없다.

## 커밋 구성
1. `kakao.map.base-url` 설정 분리 + `PlaceServiceTest`
2. 가짜 카카오 서버 + `.env.example`(base-url, mbeanregistry) + 샘플러 열 추가
3. k6 시나리오(+ 공용 코드 추출) + 측정 래퍼(+ `run-measure.sh` 확장점, `lib/fake-kakao.sh`) + README 13절(+ `-hikari.csv` 열 설명 갱신)
4. 결과 문서 + D4500 조건 변경(계약·래퍼·README). lessons-log는 남기지 않는다(2026-12-23 사람 결정)
5. 리뷰 반영: 래퍼가 잠금을 잡은 뒤에 가짜 카카오 조건을 바꾸도록 수정
6. `k6/lib/`를 `common/`·`read/`·`place/`로 정리 (README 구성 트리 갱신)
7. 리뷰 반영(CodeRabbit): 끝 슬래시, `PLACE_RATES` 검증, 대상 선택 실패·`NO_DATA` 판정, 래퍼 `.env` 확인·단계 유효성 (README 13절 갱신)
8. 불합격 경계 4조건 반복 측정 결과 + 계약 상태 변경

## 하지 말 것
- **실제 카카오 API에 부하를 주지 않는다.** `KAKAO_MAP_REST_API_KEY`에 실제 키를 넣지 않는다.
- 개선 작업(트랜잭션 분리, 동시 호출 제한, 타임아웃 변경, circuit breaker, 캐시)
- Hikari 풀 크기·Tomcat 스레드 수 등 README 고정 환경값을 측정 도중 바꾸기
- dev/prod DB 접속
- read-api-baseline.js의 요청 구성·비중·threshold 변경
- 사람 승인 없이 커밋/푸시

## 남은 리스크 / 미확인
- readOnly 트랜잭션이 시작할 때 커넥션을 가져온다는 것은 Spring·Hibernate 동작으로 알고 있는 내용이다. 미확인이며 스모크(6)로 확인한다.
- `TokenAuthenticationFilter`는 repository를 쓰지 않는다(grep 확인). 그래서 장소 검색 중 Hikari active 증가는 트랜잭션 때문이라고 보지만, 다른 경로가 있는지는 스모크로 다시 본다.
- Node `http` 서버가 `Upgrade: h2c` 요청을 일반 요청으로 처리하는지 미확인. 안 되면 `upgrade` 이벤트에서 HTTP/1.1로 응답하게 고친다.
- 모든 실패가 `PLACE001`(500)이라 응답만으로는 원인을 나눌 수 없다. 응답 시간과 앱 로그로 나눈다. 타임아웃·연결 거부도 앱 로그에 `"response parsing failed"`로 찍힌다(`PlaceService.java`의 IOException 분기). 이번에는 고치지 않고 개선 후보로 적는다.
- `place` 40 RPS × 5초면 장소 검색 VU가 약 200개 필요하다. `MAX_VUS`는 시나리오별로 따로 잡아 `fixed`가 VU 부족으로 dropped되지 않게 한다.
- #232에서 같은 조건의 mixed p95가 회차마다 3배까지 달랐다(호스트 요인 미확인). C0을 같은 기동에서 먼저 재서 비교 기준으로 쓴다.

## 참고
- 결정 기록: [external-call-outside-transaction](../decisions/2026-11-05-external-call-outside-transaction.md) (장소 검색은 대상 아니었음), [external-call-timeout 계약](2026-11-15-external-call-timeout.md)
- 코드: `PlaceService.java` (클래스 `@Transactional(readOnly = true)`, connect 3s, 요청 5s), `ErrorCode.PLACE001`
- 측정 환경: `loadtest/README.md` 6-4(성장 시드), 8(측정), 10(여러 폴더·잠금·오염)
- lessons-log: 같은 PC의 다른 폴더 볼륨을 `down -v`로 지운 사례(2026-11-25 #217·#215)
