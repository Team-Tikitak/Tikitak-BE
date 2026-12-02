# 이미지 업로드 지연 분석 — 2026-12-02

사진이 들어가는 기능(피드 작성, 오늘의 질문 답변)의 업로드 지연을 처리 흐름별 요청 단위로 나누고, 구간마다 어디서 시간이 쓰이는지 측정한 결과다.
대상은 prod이고, 데이터는 Grafana(prod), prod DB `media`/`feed` 테이블 조회(SELECT만), R2 직접 업로드 실험(curl)에서 얻었다. 코드는 바꾸지 않았다.
관련 이슈: #248.

이 문서는 부하(처리량) 측정이 아니다. 최근 30일 이미지 업로드는 49건이라, 지금 문제는 "동시 요청"이 아니라 "요청 1건의 지연"이다.

표기: 측정 도구나 DB에서 그대로 옮긴 값은 표시 없이 쓴다. 옮긴 값으로 다시 계산한 값은 "계산", 근거 있는 짐작은 "추정"(계산식 포함), 확인하지 않은 원인 설명은 "가설", 원시 파일 없이 화면에서 읽은 값은 "화면 확인, 원시 파일 없음"으로 표시했다.
원시 파일은 `loadtest/results/raw/`에 있다(커밋하지 않는다. `.gitignore` 51행).

## 요약

- **서버 처리는 병목이 아니다.** 업로드 흐름의 서버 API(①③④)는 URI별 P95가 대부분 0.1초 미만, 높은 지점도 약 0.3초였다. 같은 시간대 앱 CPU는 1% 미만, DB 커넥션 대기는 0이었다(화면 확인, 원시 파일 없음. 3-1).
- **업로드 시간의 대부분은 서버가 보지 못하는 ② 앱→R2 직접 업로드 구간이다.** ①(업로드 URL 발급)부터 ③(업로드 완료 처리)까지는 최근 30일 p50 2.41초(피드), 2.65초(오늘의 질문)였다(3-3).
- **② 안에는 크기와 무관한 고정 비용과 크기에 비례하는 비용이 함께 있다.**
  - 고정 비용: 1KB를 올려도 R2 응답까지 약 1.1초가 걸렸다(와이파이·LTE 모두. 4절).
  - 크기 비례 비용: LTE에서 0.76MB 사진은 1KB보다 약 0.68초 더 걸렸다(계산. 4절). 30일 데이터의 크기-시간 상관계수는 0.31(오늘의 질문), 0.52(피드)다(3-3).
- **업로드는 사용자가 공유 버튼을 누른 뒤에 시작된다.** 관찰한 피드 작성 2건 모두 ①③④가 1~3초 안에 연달아 호출됐고, 그 전에는 업로드 요청이 없었다(2-1). 그래서 ①→③ 시간이 그대로 공유 후 대기 시간이 된다.
- **오늘의 질문 사진이 피드 사진보다 크다.** 평균 3.06MB 대 1.70MB이고, 오늘의 질문 사진은 30일 동안 1MB 미만이 한 건도 없었다. 피드 사진은 1MB 미만(8건, p50 1.56초)과 2~4MB(7건, p50 3.16초)로 나뉜다(3-4).
- **느린 꼬리는 크기만으로 설명되지 않는다.** 가장 느린 건은 4.65MB 20.04초였지만, 7.68MB가 5.78초에 끝난 건도 있다(3-5).

## 1. 데이터 출처

| 출처 | 내용 | 범위 | 원시 파일 |
|---|---|---|---|
| Grafana (prod) | URI별 P95/P99, CPU, Hikari 지표 | 2026-12-02 11:20~17:10 KST | 화면 확인, 원시 파일 없음 |
| Grafana "Recent API Requests" (prod) | 요청 시각(초 단위), 메서드, URI, 상태 코드 | 2026-12-02 17:06~17:12 KST | 화면 확인, 원시 파일 없음 |
| prod DB `media`, `feed_image`, `feed` | 업로드 URL 발급 시각(`media.created_at`), 업로드 완료 시각(`media.uploaded_at`), 피드 생성 시각, 파일 크기 | 최근 30일(조회 시점 2026-12-02) | Supabase SQL Editor 결과 화면, 원시 파일 없음. 쿼리는 부록 A |
| R2 PUT 실험 (curl) | 1KB, 0.76MB 파일을 prod 버킷 전용 경로에 각 10회 업로드 | 2026-12-02 18:08(와이파이), 18:11(LTE) KST | `20261202-r2-put-wifi.txt`, `20261202-r2-put-lte.txt` |

DB의 `created_at`, `uploaded_at`, `feed.created_at`은 Grafana의 KST 시각과 정확히 9시간 차이가 나서 UTC로 저장된 것으로 본다. 이 문서의 시각은 모두 KST로 바꿔 적었다.

## 2. 처리 흐름별 요청 순서

### 2-1. 흐름 A: 피드 작성 (사진 포함)

| 번호 | 요청 | 경로 | 서버가 하는 일 |
|---|---|---|---|
| ① | `POST /api/v1/media/uploads` | 앱 → API 서버 | 회원 행 잠금(`FOR UPDATE`), `media_upload`·`media` 저장, presigned PUT URL 발급(유효 15분) |
| ② | `PUT https://<account>.r2.cloudflarestorage.com/...` | 앱 → R2 직접 | (서버 관여 없음) 이미지 원본 저장 |
| ③ | `POST /api/v1/media/uploads/{uploadId}/complete` | 앱 → API 서버 | 사전 검증 트랜잭션 → R2 `headObject`(파일마다 순차, 트랜잭션 밖) → 잠금 후 재검증, `UPLOADED` 전환 |
| ④ | `POST /api/v1/teams/{teamId}/feeds` | 앱 → API 서버 | 미디어 잠금·검증, 피드·이미지·태그 저장, 커밋 후 알림 이벤트(`@Async`, 응답 시간에 포함되지 않음) |
| ⑤ | `GET /api/v1/teams/{teamId}/feeds` | 앱 → API 서버 | 목록 다시 조회 |

"Recent API Requests"에서 본 실제 순서(prod, 2026-12-02, 사진 1장 피드 2건):

| 시각(KST) | 1건째 | 시각(KST) | 2건째 |
|---|---|---|---|
| 17:06:43 | ① 201 | 17:09:43 | ① 201 |
| 17:06:46 | ③ 200 | 17:09:45 | ③ 200 |
| 17:06:47 | ④ 201 | 17:09:45 | ④ 201 |
| 17:06:47 | ⑤ 200 | 17:09:45 | ⑤ 200 |

두 건 모두 ① 직전 수십 초 동안 업로드 관련 요청이 없었다(2건째는 17:09:15 `GET /feeds` 다음 요청이 17:09:43의 ①). 사진을 고르는 시점에는 서버 요청이 없고, ①~⑤가 공유 버튼을 누른 뒤 한 번에 실행된다고 본다.

같은 두 건의 DB 시각(초 단위 아래까지):

| | 1건째 | 2건째 |
|---|---|---|
| 파일 크기 | 0.67MB | 0.67MB |
| ① `media.created_at` | 17:06:43.587 | 17:09:43.047 |
| ③ `media.uploaded_at` | 17:06:46.606 | 17:09:45.267 |
| ④ `feed.created_at` | 17:06:47.000 | 17:09:45.468 |
| ①→③ (계산) | 3.02초 | 2.22초 |
| ③→④ (계산) | 0.39초 | 0.20초 |

업로드 파일 이름은 `feed-<13자리 숫자>-0.jpeg` 형태이고, 숫자를 Unix 밀리초로 읽으면 17:06:43.311, 17:09:42.906이다(계산). 각각 ①보다 0.28초, 0.14초 앞선다. 앱이 공유 직후 업로드용 파일을 만든다는 해석과 맞지만, 숫자의 의미는 앱 코드로 확인하지 않았다(가설). 휴대폰과 서버의 시계 차이도 반영하지 않았다.

### 2-2. 흐름 B: 오늘의 질문 답변 (사진 포함)

| 번호 | 요청 |
|---|---|
| ① | `POST /api/v1/media/uploads` (purpose `DAILY_QUESTION_IMAGE`) |
| ② | 앱 → R2 직접 PUT |
| ③ | `POST /api/v1/media/uploads/{uploadId}/complete` |
| ④ | `POST /api/v1/teams/{teamId}/daily-questions/{questionId}/my-answer` |

서버 코드 기준 순서다. 이 흐름의 실제 호출 순서는 로그로 확인하지 않았다. ①→③ 시간은 DB로 측정했다(3-3).

### 2-3. 측정하지 않은 흐름

- **프로필 사진**: 같은 ①②③ 구조. 30일 동안 2건뿐이라 분석에서 뺐다.
- **이미지 조회**: API는 이미지 URL에 `?preset=`만 붙여 내려주고, 앱이 Cloudflare Worker를 거쳐 받는다(Worker가 프리셋별 크기·WebP 변환, 응답에 `Cache-Control: public, max-age=31536000, immutable`). 이번에는 측정하지 않았다.

## 3. 구간별 시간

### 3-1. 서버 처리 (①③④)

Grafana prod 대시보드, 2026-12-02 11:20~17:10 KST(화면 확인, 원시 파일 없음).

| 지표 | 값 |
|---|---|
| URI별 P95 (`P95 Latency (Each URI)`) | 대부분 0.1초 미만. 높은 지점(15:20, 16:00, 17:00 무렵)도 약 0.2~0.3초 |
| 전체 P99 | 최대 약 0.75초 |
| 앱 CPU (`process_cpu_usage`) | 1% 미만 |
| Hikari active / pending | 거의 0 / 0 |

호출 빈도가 낮아(①③④ 각 약 0.002 RPS) URI별 P95는 표본이 적다. "서버 처리가 수백 ms 안에 끝난다"는 수준으로만 쓴다.

### 3-2. ③→④

흐름 A 2건에서 0.20초, 0.39초였다(2-1, 계산). ④의 서버 처리와 앱→서버 왕복이 함께 들어 있다.

### 3-3. ①→③ 최근 30일 분포

`media.uploaded_at - media.created_at`. ① 응답, ② 업로드, ③ 요청과 `headObject`까지 들어 있다. ① 응답 뒤 ③ 요청 전까지 앱에서 일어난 일(백그라운드 전환, 재시도 등)도 모두 포함된다.

| purpose | 건수 | 평균 크기 | p50 | p95 | 크기-시간 상관계수 |
|---|---|---|---|---|---|
| `DAILY_QUESTION_IMAGE` | 32 | 3.06MB | 2.65초 | 16.17초 | 0.31 |
| `FEED_IMAGE` | 15 | 1.70MB | 2.41초 | 5.96초 | 0.52 |
| `PROFILE_IMAGE` | 2 | 0.28MB | 1.73초 | 2.24초 | (2건이라 해석하지 않음) |

30일 동안 피드 업로드 15건은 모두 사진 1장이었다(`upload_id`별 파일 수 집계 결과 1행). 그래서 여러 장을 올릴 때 순차인지 병렬인지는 이 데이터로 판단할 수 없다.

### 3-4. 크기 구간별 ①→③ p50

| purpose | 크기 | 건수 | p50 |
|---|---|---|---|
| `FEED_IMAGE` | 1MB 미만 | 8 | 1.56초 |
| `FEED_IMAGE` | 2~4MB | 7 | 3.16초 |
| `DAILY_QUESTION_IMAGE` | 1~2MB | 2 | 4.27초 |
| `DAILY_QUESTION_IMAGE` | 2~4MB | 26 | 2.36초 |
| `DAILY_QUESTION_IMAGE` | 4MB 이상 | 4 | 12.22초 |

- 피드는 1MB 미만과 2~4MB 두 무리로 나뉘고, 1~2MB와 4MB 이상은 없다. 1MB 미만 무리의 p50이 1.60초 짧다(계산).
- 오늘의 질문 사진은 1MB 미만이 없다. 두 기능에서 앱의 이미지 처리(압축 여부나 강도)가 다를 수 있다(가설. 앱 코드 미확인).
- 1~2MB(2건)와 4MB 이상(4건)은 표본이 적다.

### 3-5. 느린 업로드 상위 10건 (최근 30일)

| purpose | id | 크기 | 시각(KST) | ①→③ |
|---|---|---|---|---|
| `DAILY_QUESTION_IMAGE` | 481 | 4.65MB | 11-29 12:43:26 | 20.04초 |
| `DAILY_QUESTION_IMAGE` | 439 | 4.04MB | 11-10 17:16:07 | 18.66초 |
| `DAILY_QUESTION_IMAGE` | 472 | 2.76MB | 11-21 01:55:37 | 14.13초 |
| `FEED_IMAGE` | 477 | 3.19MB | 11-24 16:54:16 | 9.36초 |
| `DAILY_QUESTION_IMAGE` | 479 | 2.64MB | 11-25 17:27:23 | 7.99초 |
| `DAILY_QUESTION_IMAGE` | 457 | 7.68MB | 11-19 13:47:24 | 5.78초 |
| `FEED_IMAGE` | 467 | 3.70MB | 11-20 19:34:51 | 4.50초 |
| `DAILY_QUESTION_IMAGE` | 471 | 1.92MB | 11-21 01:54:52 | 4.35초 |
| `DAILY_QUESTION_IMAGE` | 436 | 1.45MB | 11-05 21:28:26 | 4.20초 |
| `DAILY_QUESTION_IMAGE` | 484 | 2.58MB | 12-02 01:46:23 | 4.20초 |

7.68MB(5.78초)보다 작은 2.76MB(14.13초), 4.04MB(18.66초)가 더 오래 걸렸다. 10초가 넘는 3건은 크기보다 그 시점의 네트워크 상태나 앱 상태(화면 전환, 백그라운드 등)의 영향이 컸을 것으로 본다(가설). 서버 로그로는 ② 구간 안을 볼 수 없어 확인하지 못했다.

## 4. ② R2 PUT 분해 실험

서버가 볼 수 없는 ②를 따로 재려고, 같은 파일을 네트워크만 바꿔 R2에 직접 올렸다.

### 조건

| 항목 | 값 |
|---|---|
| 대상 | prod 버킷 `tikitak-prod-media`, 전용 경로 `loadtest/put-latency/`. 실험 후 전부 삭제(와이파이 22건, LTE 21건 삭제 성공) |
| 인증 | 이 버킷에만 Object Read & Write 권한이 있는 임시 R2 API 토큰. curl `--aws-sigv4 "aws:amz:auto:s3"` |
| 도구 | Windows 기본 curl 8.22.0. Git Bash에 든 curl 8.8.0은 `--aws-sigv4` 요청에서 에러 43으로 실패해 쓰지 않았다 |
| 연결 | curl 1회마다 새 연결(DNS·TCP·TLS를 매번 새로 함) |
| 파일 | `tiny` 1,024 bytes, `photo` 763,276 bytes(prod 버킷에 있던 실제 피드 사진 1장) |
| 횟수 | 파일별 10회(사전 확인 1회는 집계에서 뺌) |
| 네트워크 | 와이파이: PC를 집 와이파이에 연결. LTE: 휴대폰 와이파이를 끄고 모바일 핫스팟에 PC 연결. 두 회차 모두 Cloudflare `colo=ICN` |
| 버킷 위치 | Asia-Pacific (APAC) |

### 결과 (초)

| 회차 | 파일 | 건수 | 평균 | 최소 | 최대 | 왕복(tcp−dns) | TLS(tls−tcp) | 전송+R2 응답(ttfb−tls) |
|---|---|---|---|---|---|---|---|---|
| 와이파이 | tiny 전체 | 10 | 1.759 | 1.104 | 3.927 | 0.048 | 0.033 | 1.667 |
| 와이파이 | tiny 4~10회 | 7 | 1.247 | 1.104 | 1.346 | 0.055 | 0.032 | 1.149 |
| 와이파이 | photo | 10 | 1.061 | 0.965 | 1.218 | 0.010 | 0.019 | 1.020 |
| LTE | tiny | 10 | 1.252 | 1.074 | 1.447 | 0.066 | 0.087 | 1.087 |
| LTE | photo | 10 | 1.930 | 1.667 | 2.396 | 0.058 | 0.082 | 1.774 |

평균·최소·최대와 세 열의 차이값은 원시 파일에서 계산했다.

### 해석

- **R2 응답 고정 비용 약 1.0~1.15초**: 1KB를 올릴 때 `ttfb−tls`(전송량이 거의 없으므로 대부분 R2가 저장하고 응답하는 시간)가 와이파이 1.149초(4~10회), LTE 1.087초였다(계산). 연결 비용(왕복+TLS)은 0.1~0.2초다. 네트워크와 관계없이 비슷하므로 R2 쪽 비용으로 본다.
- **LTE 전송 비용 약 0.68초**: LTE photo 평균 − LTE tiny 평균 = 1.930 − 1.252 = 0.678초(계산). 763,276 bytes를 0.678초에 보냈다면 약 9.0Mbps다(계산: 763,276 × 8 / 0.678).
- 와이파이에서는 photo(1.061초)가 tiny 4~10회(1.247초)보다 빨라 전송 몫을 떼어 낼 수 없었다. 같은 조건에서 R2 응답 시간이 0.2초 안팎으로 흔들린다는 뜻으로 본다.
- 와이파이 tiny 1~3회는 3.927초, 2.566초, 2.369초로 이후보다 1~2.7초 느렸다. 첫 요청 무렵의 지연인데 원인은 확인하지 않았다(가설: 경로나 연결 준비 비용).
- 이 결과를 3-3과 비교하면 이렇다. 피드 1MB 미만의 ①→③ p50 1.56초는 실험의 와이파이 photo 1회(1.06초) + 서버 ①③ 처리와 앱↔서버 왕복으로 설명되는 크기다(추정). 다만 실험은 PC 1대, 한 장소, 한 시간대라 사용자 분포를 대표하지 않는다.

## 5. 결론

| 구간 | 측정값 | 판단 |
|---|---|---|
| 서버 처리 ①③④ | 각 수백 ms 이내 (3-1) | 병목 아님 |
| ② 앱→R2 | R2 응답 약 1.1초 + LTE에서 0.76MB 전송 약 0.68초 (4절) | **①→③ 시간의 대부분** |
| ①→③ 전체 | p50 2.41초(피드), 2.65초(오늘의 질문) (3-3) | 공유 버튼 이후에 실행되므로 그대로 대기 시간이 됨 (2-1) |
| ③→④ | 0.20초, 0.39초 (3-2) | 작음 |

서버 쿼리 최적화나 R2 버킷 이전(이미 APAC)은 이 지연을 줄이는 수단이 아니다.

## 6. 개선 후보

| 후보 | 담당 | 기대 효과 | 근거 |
|---|---|---|---|
| 사진을 고르는 시점에 ①②③ 시작(선택 즉시 업로드) | 앱 | 공유 후 대기에서 ①→③(p50 2.41~2.65초)이 빠지고 ④⑤만 남음(추정) | 2-1, 3-3. 서버는 이미 지원한다: ①~③과 ④가 분리돼 있고, 쓰이지 않은 업로드는 보관 기간(7일) 뒤 정리 배치가 지운다 |
| 오늘의 질문 사진도 피드 1MB 미만 무리와 같은 수준으로 압축 | 앱 | 오늘의 질문 ①→③ p50이 2.36초(2~4MB)에서 피드 1MB 미만 p50(1.56초) 근처로 줄어듦(추정. 두 무리의 사용자·시기가 달라 차이가 모두 크기 때문이라고 할 수는 없음) | 3-4, 4절 LTE 전송 비용 |
| ③의 `headObject` 소요 시간 계측(Micrometer Timer) | 서버 | 개선 효과 아님. 서버→R2 읽기 비용을 직접 확인 | 지금은 ③ 전체 시간 안에 섞여 있음 |
| 앱 쪽 구간 지표(③ 요청 도착 시각 − ① 응답 시각 히스토그램) | 서버 | 개선 효과 아님. 서버 처리를 뺀 앱 쪽 시간(앱↔서버 왕복 + ② + 그 사이 앱 대기)의 실사용자 분포를 대시보드로 상시 확인하고 개선 전후를 비교. ②만 따로 떼어 내지는 못함 | 지금은 DB 시각(①→③, 서버 처리 일부 포함)으로 사후 계산만 가능(3-3) |

## 7. 한계

- 서버 처리 시간과 호출 순서는 Grafana 화면에서 읽었고 원시 데이터를 남기지 않았다. 호출 순서 로그는 초 단위다.
- 30일 표본이 작다(피드 15건, 오늘의 질문 32건). p95는 사실상 가장 느린 1~2건이다.
- R2 실험은 PC 1대, 한 장소, 한 시간대, 회차당 10회다. 휴대폰 앱의 HTTP 클라이언트 동작(연결 재사용 등)과 다를 수 있다.
- ②가 앱에서 정확히 언제 시작하고 끝나는지, ① 응답과 ③ 요청 사이에 앱이 다른 일을 하는지는 앱 코드나 앱 쪽 네트워크 기록으로 확인하지 않았다.
- 사진을 고른 뒤 공유 버튼을 누르기 전까지의 앱 내부 처리는 서버 요청이 없어 이번 방법으로 측정할 수 없었다.
- ③의 `headObject` 시간은 따로 재지 않았다.

## 부록 A. 쿼리 (prod, SELECT만)

```sql
-- A-1. 최근 업로드와 피드 생성 시각
SELECT m.id, m.file_name, m.content_type,
       round(m.size / 1024.0 / 1024.0, 2) AS size_mb,
       m.created_at                       AS t1_presigned,
       m.uploaded_at                      AS t3_completed,
       m.uploaded_at - m.created_at       AS upload_gap,
       f.created_at                       AS t4_feed_created,
       f.created_at - m.uploaded_at       AS until_feed
FROM media m
LEFT JOIN feed_image fi ON fi.media_id = m.id
LEFT JOIN feed f        ON f.id = fi.feed_id
WHERE m.purpose = 'FEED_IMAGE'
  AND m.created_at > now() - interval '1 day'
ORDER BY m.created_at DESC
LIMIT 20;

-- A-2. 용도별 ①→③ 분포
SELECT purpose, count(*) AS n,
       round(avg(size) / 1024.0 / 1024.0, 2) AS avg_mb,
       round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY extract(epoch FROM uploaded_at - created_at))::numeric, 2) AS p50_s,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM uploaded_at - created_at))::numeric, 2) AS p95_s,
       round(corr(size, extract(epoch FROM uploaded_at - created_at))::numeric, 2) AS size_time_corr
FROM media
WHERE uploaded_at IS NOT NULL
  AND created_at > now() - interval '30 days'
GROUP BY purpose;

-- A-3. 업로드 1건당 파일 수별 ①→③
SELECT files, count(*) AS uploads,
       round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY gap_s)::numeric, 2) AS p50_s,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY gap_s)::numeric, 2) AS p95_s
FROM (
  SELECT upload_id, count(*) AS files,
         extract(epoch FROM max(uploaded_at) - min(created_at)) AS gap_s
  FROM media
  WHERE uploaded_at IS NOT NULL
    AND purpose = 'FEED_IMAGE'
    AND created_at > now() - interval '30 days'
  GROUP BY upload_id
) t
GROUP BY files
ORDER BY files;

-- A-4. 느린 업로드 상위 10건
SELECT purpose, id,
       round(size / 1024.0 / 1024.0, 2) AS mb,
       created_at + interval '9 hours'  AS created_kst,
       round(extract(epoch FROM uploaded_at - created_at)::numeric, 2) AS gap_s
FROM media
WHERE uploaded_at IS NOT NULL
  AND created_at > now() - interval '30 days'
ORDER BY gap_s DESC
LIMIT 10;

-- A-5. 크기 구간별 ①→③ p50
SELECT purpose,
       CASE WHEN size < 1048576     THEN '1) <1MB'
            WHEN size < 2 * 1048576 THEN '2) 1~2MB'
            WHEN size < 4 * 1048576 THEN '3) 2~4MB'
            ELSE                         '4) 4MB+' END AS size_bucket,
       count(*) AS n,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM uploaded_at - created_at))::numeric, 2) AS p50_s
FROM media
WHERE uploaded_at IS NOT NULL
  AND created_at > now() - interval '30 days'
  AND purpose IN ('FEED_IMAGE', 'DAILY_QUESTION_IMAGE')
GROUP BY purpose, size_bucket
ORDER BY purpose, size_bucket;
```

## 부록 B. R2 PUT 측정 명령

Git Bash에서 Windows 기본 curl로 실행했다. 키는 실행 중에 입력받고, 업로드한 키 목록을 남겨 끝날 때 같은 방식으로 `DELETE` 했다.

```bash
CURL="/c/Windows/System32/curl.exe"
ENDPOINT="https://$R2_ACCOUNT_ID.r2.cloudflarestorage.com/tikitak-prod-media"
SIG=(--aws-sigv4 "aws:amz:auto:s3" --user "$R2_KEY:$R2_SECRET")

KEY="loadtest/put-latency/$(date +%s%N)-$LABEL-$NAME"
"$CURL" -sS -o /dev/null -T "$FILE" -H "Content-Type: application/octet-stream" "${SIG[@]}" "$ENDPOINT/$KEY" \
  -w "dns=%{time_namelookup} tcp=%{time_connect} tls=%{time_appconnect} ttfb=%{time_starttransfer} total=%{time_total} code=%{http_code}"

# 정리
"$CURL" -sS -o /dev/null -X DELETE "${SIG[@]}" "$ENDPOINT/$KEY" -w "%{http_code}"
```
