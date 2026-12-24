#!/usr/bin/env bash
# 측정 한 번을 묶어서 실행한다 — #217
#   1) 앱 health 확인  2) 측정 전 웜업(mixed 비중, 기본 2분)과 남은 요청 처리 대기  3) pg_stat_statements reset
#   4) Hikari 샘플러 시작  5) k6 실행  6) 샘플러 종료  7) pg_stat_statements dump
# 웜업은 reset과 샘플러 시작 전에 끝나므로 웜업 요청은 pg_stat_statements·Hikari CSV에 섞이지 않는다.
# 결과는 모두 loadtest/results/raw/<RUN_ID>-* 로 남는다(RUN_ID = 호스트 로컬 시각. Git Bash의 date는 TZ=Asia/Seoul을 해석하지 못해 UTC로 떨어지므로 TZ를 지정하지 않는다).
#
# 사용 (저장소 루트 또는 어디서든)
#   bash loadtest/scripts/run-measure.sh mixed
#   bash loadtest/scripts/run-measure.sh ramp
#   bash loadtest/scripts/run-measure.sh solo <api>
# k6 env(WARMUP, DURATION, RATE, STAGE_DURATION, TRANSITION, MAX_VUS, BASE_URL 등)는 그대로 넘어간다. 예:
#   DURATION=10s bash loadtest/scripts/run-measure.sh solo map_pins
# JWT_SECRET이 없으면 loadtest/.env 에서 읽는다.
#
# 측정 전 웜업(README "측정 전 2분 웜업" 규칙)
#   PREWARM_DURATION  기본 2m. 0 또는 off면 건너뛴다(같은 앱 기동에서 방금 웜업했을 때만 끈다)
#   PREWARM_RATE      기본 100 RPS. 요청 비중은 mixed와 같다(모드가 solo·ramp여도 웜업은 mixed 비중)
#   PREWARM_DRAIN_TIMEOUT  웜업 뒤 앱의 남은 요청이 끝나기를 기다리는 최대 초(기본 180). 넘으면 측정을 중단한다
# 주소: BASE_URL(API), MANAGEMENT_URL(actuator). env에 없으면 loadtest/.env의 SERVER_PORT·MANAGEMENT_SERVER_PORT로
#   http://localhost:<포트>를 만든다(그 줄이 없으면 8080·8081). 같은 PC의 다른 작업 폴더가 앱 포트를 바꿔도
#   그 폴더의 앱을 재게 하려는 것이다(README "같은 PC에서 여러 작업 폴더가 이 환경을 쓸 때").
#
# PC 공용 잠금(README 10-4): 잠금을 쥐고 있지 않으면 measure-lock.sh로 스스로 잡고 다시 실행된다. 이미 measure-lock.sh 안이면
#   (개선 전/후를 잠금 한 번 안에서 연달아 돌리는 경우) 다시 잡지 않는다. 다른 작업 폴더가 측정·시드 중이면 끝날 때까지 기다린다.
# 외부 부하 기록(README 10-5): 웜업부터 k6 종료까지 external-load-sampler.sh를 돌려 이 측정과 무관한 호스트 프로세스·컨테이너
#   CPU를 남기고, 끝에 요약(<접두사>-contamination.txt)을 낸다. 기준을 넘으면 마지막에 "CONTAMINATION: POSSIBLE"이 나온다.
#   이 표시는 종료 코드를 바꾸지 않는다. 기준값 env(LOAD_*)는 external-load-sampler.sh 머리말을 본다.
#
# 종료 코드는 k6의 것을 돌려준다(threshold 실패면 99). 실패해도 샘플러 종료와 덤프는 한다.
#
# 확장점(#250). 셋 다 주지 않으면 확장 전과 같은 명령이 같은 순서로 돈다.
#   K6_SCRIPT          측정 k6 스크립트(기본 loadtest/k6/read-api-baseline.js). 측정 k6에만 쓴다. 측정 전 웜업은 계속
#                      read-api-baseline.js(mixed 비중)다
#   PRE_MEASURE_HOOK   웜업·남은 요청 대기 뒤, pg_stat_statements reset·Hikari 샘플러 시작 전에 `bash -c`로 실행하는 명령.
#                      실패(0이 아닌 종료)하면 측정을 중단한다(종료 코드 1)
#   POST_MEASURE_HOOK  k6 종료 뒤, Hikari·외부 부하 샘플러를 멈춘 뒤, pg_stat_statements 덤프 전에 `bash -c`로 실행하는 명령.
#                      실패해도 덤프는 하고 경고만 낸다(종료 코드는 k6의 것)
#   hook에는 MEASURE_PREFIX(결과 파일 접두사 loadtest/results/raw/<RUN_ID>-<라벨>)를 env로 넘긴다. RUN_ID, BASE_URL,
#   MANAGEMENT_URL, JWT_SECRET도 export돼 있다.
#   MODE=place: 장소 검색 격리 측정(README 13)용. K6_SCRIPT가 있어야 하고, ramp처럼 --out csv와 단계별 Hikari 최대값을 낸다.
#     보통은 run-place-isolation-measure.sh <조건>이 `place <조건>`으로 부른다(라벨 place-<조건>).
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

MODE="${1:-mixed}"
API="${2:-}"
if [ "$MODE" = "solo" ] && [ -z "$API" ]; then
	echo "usage: $0 solo <api>" >&2
	exit 2
fi
if [ "$MODE" = "place" ] && [ -z "${K6_SCRIPT:-}" ]; then
	echo "usage: K6_SCRIPT=loadtest/k6/place-search-isolation.js $0 place <조건> (보통 run-place-isolation-measure.sh <조건>으로 실행한다)" >&2
	exit 2
fi
if [ -n "${K6_SCRIPT:-}" ] && [ ! -f "$K6_SCRIPT" ]; then
	echo "K6_SCRIPT 파일이 없다: $K6_SCRIPT (저장소 루트 기준 경로)" >&2
	exit 2
fi
# 잠금 안에서 다시 실행한다. 중첩이면 measure-lock.sh가 다시 잡지 않고 바로 실행한다.
if [ "${_RUN_MEASURE_IN_LOCK:-}" != 1 ]; then
	_RUN_MEASURE_IN_LOCK=1 exec bash "$ROOT/loadtest/scripts/measure-lock.sh" bash "$ROOT/loadtest/scripts/run-measure.sh" "$@"
fi
unset _RUN_MEASURE_IN_LOCK
export MODE API
# loadtest/.env에서 KEY=값 한 줄을 읽는다(없으면 빈 값)
env_file_value() {
	sed -n "s/^$1=//p" loadtest/.env 2>/dev/null | tr -d '\r' | tail -n 1
}
APP_PORT="$(env_file_value SERVER_PORT)"
APP_MANAGEMENT_PORT="$(env_file_value MANAGEMENT_SERVER_PORT)"
export BASE_URL="${BASE_URL:-http://localhost:${APP_PORT:-8080}}"
export MANAGEMENT_URL="${MANAGEMENT_URL:-http://localhost:${APP_MANAGEMENT_PORT:-8081}}"
PREWARM_DURATION="${PREWARM_DURATION:-2m}"
PREWARM_RATE="${PREWARM_RATE:-100}"
K6_SCRIPT="${K6_SCRIPT:-loadtest/k6/read-api-baseline.js}"
if [ -z "${JWT_SECRET:-}" ]; then
	JWT_SECRET="$(sed -n 's/^JWT_SECRET=//p' loadtest/.env | tr -d '\r')"
	export JWT_SECRET
fi
if [ -z "$JWT_SECRET" ]; then
	echo "JWT_SECRET이 없다(loadtest/.env 확인)" >&2
	exit 2
fi
for f in loadtest/k6/data/targets.json loadtest/k6/data/comment-feeds.json; do
	if [ ! -s "$f" ]; then
		echo "$f 가 없다. README 6-2(targets.json)와 8-1(comment-feeds.json)을 먼저 실행한다." >&2
		exit 2
	fi
done
if ! curl -sf --max-time 5 "$MANAGEMENT_URL/actuator/health" > /dev/null; then
	echo "앱이 응답하지 않는다: $MANAGEMENT_URL/actuator/health (loadtest/.env의 MANAGEMENT_SERVER_PORT와 앱이 같은 env로 떴는지 확인)" >&2
	exit 2
fi

RAW="loadtest/results/raw"
mkdir -p "$RAW"
RUN_ID="${RUN_ID:-$(date '+%Y%m%d-%H%M%S')}"
export RUN_ID
LABEL="$MODE${API:+-$API}"
PREFIX="$RAW/$RUN_ID-$LABEL"

echo "== run $RUN_ID ($LABEL) =="
echo "== app: BASE_URL=$BASE_URL MANAGEMENT_URL=$MANAGEMENT_URL =="
# 외부 부하 샘플러: 웜업 전에 시작해 k6가 끝나면 멈춘다. 중간에 끝나도(웜업 실패, INT 등) EXIT trap이 멈추고 요약한다.
# 앱 PID는 BASE_URL의 포트를 listen하는 프로세스로 찾는다.
APP_LISTEN_PORT="${BASE_URL##*:}"
APP_LISTEN_PORT="${APP_LISTEN_PORT%%/*}"
LOAD_SAMPLER_RUNNING=0
stop_load_sampler() {
	if [ "$LOAD_SAMPLER_RUNNING" = 1 ]; then
		LOAD_SAMPLER_RUNNING=0
		echo "== 외부 부하 요약 ==" >&2
		bash loadtest/scripts/external-load-sampler.sh stop "$PREFIX"
	fi
}
trap stop_load_sampler EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if SERVER_PORT="$APP_LISTEN_PORT" bash loadtest/scripts/external-load-sampler.sh start "$PREFIX"; then
	LOAD_SAMPLER_RUNNING=1
else
	echo "외부 부하 샘플러를 시작하지 못했다. 측정은 계속하지만 오염 여부를 알 수 없다." >&2
fi
if [ "$PREWARM_DURATION" = "0" ] || [ "$PREWARM_DURATION" = "off" ]; then
	echo "== prewarm: 건너뜀 (PREWARM_DURATION=$PREWARM_DURATION) =="
else
	echo "== prewarm: mixed 비중 $PREWARM_RATE RPS × $PREWARM_DURATION (pg_stat_statements reset·샘플러 시작 전) =="
	# 본 측정의 env(MODE, API, WARMUP, DURATION, RATE)는 이 호출에만 덮어쓴다. 판정(threshold 실패)은 하지 않는다.
	MODE=mixed API= WARMUP_ONLY=1 WARMUP="$PREWARM_DURATION" WARMUP_RATE="$PREWARM_RATE" LOG_ERRORS=0 \
		k6 run --quiet loadtest/k6/read-api-baseline.js 2>&1 | tee "$RAW/$RUN_ID-prewarm-k6.log"
	PREWARM_STATUS=${PIPESTATUS[0]}
	if [ "$PREWARM_STATUS" -ne 0 ]; then
		echo "웜업 k6가 실패했다(exit $PREWARM_STATUS). 측정을 중단한다." >&2
		exit 1
	fi
	# k6가 끝나도 앱에는 웜업 요청이 남아 있을 수 있다(콜드 캐시에서 과부하면 수백 건). 그대로 reset하면
	# 남은 요청이 pg_stat_statements·Hikari CSV·본 측정 지연에 섞이므로, 처리 중 요청과 Hikari active·pending이
	# 3초 연속 0이 될 때까지 기다린다(최대 PREWARM_DRAIN_TIMEOUT초, 기본 180).
	echo "== prewarm: 남은 요청이 끝나기를 기다린다 =="
	drain_timeout="${PREWARM_DRAIN_TIMEOUT:-180}"
	idle=0
	drain_start=$SECONDS
	while [ "$idle" -lt 3 ]; do
		if [ $((SECONDS - drain_start)) -ge "$drain_timeout" ]; then
			echo "웜업 요청이 ${drain_timeout}초 안에 끝나지 않았다. 측정을 중단한다." >&2
			exit 1
		fi
		busy="$(curl -s --max-time 2 "$MANAGEMENT_URL/actuator/prometheus" 2>/dev/null | awk '
			/^http_server_requests_active_seconds_gcount[{ ]/ { r += $NF; seen = 1 }
			/^hikaricp_connections_(active|pending)[{ ]/      { h += $NF }
			END { if (!seen) print "?"; else printf "%d", r + h }')"
		if [ "$busy" = "0" ]; then
			idle=$((idle + 1))
		else
			idle=0
		fi
		sleep 1
	done
	echo "== prewarm: 끝 (대기 $((SECONDS - drain_start))초) =="
fi
if [ -n "${PRE_MEASURE_HOOK:-}" ]; then
	echo "== pre-measure hook: $PRE_MEASURE_HOOK =="
	if ! MEASURE_PREFIX="$PREFIX" bash -c "$PRE_MEASURE_HOOK"; then
		echo "측정 전 hook이 실패했다. 측정을 중단한다." >&2
		exit 1
	fi
fi
bash loadtest/scripts/pgss.sh reset || { echo "pg_stat_statements 리셋 실패. DB 컨테이너 상태를 확인한다. 측정을 중단한다." >&2; exit 1; }

bash loadtest/scripts/hikari-sampler.sh "$PREFIX-hikari.csv" &
SAMPLER_PID=$!
stop_sampler() {
	if kill -0 "$SAMPLER_PID" 2>/dev/null; then
		kill "$SAMPLER_PID" 2>/dev/null
		wait "$SAMPLER_PID" 2>/dev/null
	fi
}
trap 'stop_sampler; exit 130' INT TERM

K6_ARGS=()
if [ "$MODE" = "ramp" ] || [ "$MODE" = "place" ]; then
	# 단계별 dropped_iterations와 시계열을 나중에 보려고 원시 지표를 남긴다(gzip CSV).
	K6_ARGS+=(--out "csv=$PREFIX-k6-metrics.csv.gz")
fi

k6 run --quiet "${K6_ARGS[@]}" "$K6_SCRIPT" 2>&1 | tee "$PREFIX-k6.log"
K6_STATUS=${PIPESTATUS[0]}

stop_sampler
trap 'exit 130' INT
trap 'exit 143' TERM
stop_load_sampler
if [ -n "${POST_MEASURE_HOOK:-}" ]; then
	echo "== post-measure hook: $POST_MEASURE_HOOK =="
	MEASURE_PREFIX="$PREFIX" bash -c "$POST_MEASURE_HOOK" || echo "측정 뒤 hook이 실패했다(exit $?). 덤프는 계속한다." >&2
fi
bash loadtest/scripts/pgss.sh dump "$PREFIX"

echo "== hikari max (active / pending) =="
awk -F, 'NR > 1 && $3 != "" { if ($3 > a) a = $3; if ($4 > p) p = $4; n++ }
	END { printf "samples=%d active_max=%s pending_max=%s\n", n, a + 0, p + 0 }' "$PREFIX-hikari.csv"
awk -F, 'NR > 1 && $3 == "" { n++ } END { if (n) printf "empty samples=%d (actuator가 2초 안에 응답하지 않음)\n", n }' "$PREFIX-hikari.csv"
if { [ "$MODE" = "ramp" ] || [ "$MODE" = "place" ]; } && [ -s "$PREFIX-stages.csv" ]; then
	echo "== hikari max by stage (stages.csv 구간, 빈 샘플 제외) =="
	awk -F, '
		FNR == NR { if (FNR > 1) { st[++k] = $1; from[k] = $3; to[k] = $4 } next }
		FNR > 1 && $3 != "" {
			for (i = 1; i <= k; i++) if ($1 >= from[i] && $1 < to[i]) {
				c[i]++; if ($3 > a[i]) a[i] = $3; if ($4 > p[i]) p[i] = $4
			}
		}
		END { for (i = 1; i <= k; i++) printf "%-11s samples=%-4d active_max=%-4s pending_max=%s\n", st[i], c[i], a[i] + 0, p[i] + 0 }
	' "$PREFIX-stages.csv" "$PREFIX-hikari.csv"
fi
echo "== files =="
ls -1 "$RAW" | grep "^$RUN_ID-" | sed "s|^|$RAW/|"
echo "k6 exit code: $K6_STATUS"
# 외부 부하 판정은 마지막에 다시 보여 준다(요약 전문은 위와 <접두사>-contamination.txt)
if [ -s "$PREFIX-contamination.txt" ]; then
	awk '/^(#####|CONTAMINATION:)/ { f = 1 } f' "$PREFIX-contamination.txt"
else
	echo "CONTAMINATION: UNKNOWN (외부 부하 요약 없음)"
fi
exit "$K6_STATUS"
