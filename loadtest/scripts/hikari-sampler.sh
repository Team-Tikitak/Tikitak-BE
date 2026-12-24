#!/usr/bin/env bash
# Hikari 커넥션 풀 샘플러 — #217 (#250에서 Hikari acquire·Tomcat 스레드 열을 뒤에 추가)
#
# 1초마다 /actuator/prometheus 에서 hikaricp_connections_active/pending/idle(과 max)을 읽어 CSV에 한 줄씩 쓴다.
# #250부터 Hikari 커넥션 획득 대기(acquire)와 API 포트 Tomcat 커넥터의 스레드 수도 같은 줄 뒤에 쓴다.
# SIGINT/SIGTERM(Ctrl+C, kill)을 받으면 멈춘다.
# 샘플 시각은 시작 시각 + n × INTERVAL에 맞춘다(처리 시간만큼 간격이 밀리지 않게). 응답이 2초 안에 없으면 그 줄은
# 값이 비어 있고 놓친 시각은 건너뛴다. 실제 시각은 epoch_ms 열로 본다.
# Git Bash는 프로세스 생성이 느려서(외부 명령 하나에 수십~수백 ms) 시각은 bash 내장($EPOCHREALTIME, printf %T)으로 얻는다.
#
# 사용
#   bash loadtest/scripts/hikari-sampler.sh <출력 CSV> &      # 백그라운드
#   kill <pid>                                                  # 종료
# env: MANAGEMENT_URL(actuator 주소, 기본 http://localhost:8081 = loadtest/.env의 MANAGEMENT_SERVER_PORT), INTERVAL(정수 초, 기본 1)
#      API 포트(Tomcat 열을 고를 때만 쓴다): BASE_URL에 포트가 있으면 그것(run-measure.sh가 export한다), 없으면 SERVER_PORT, 없으면 8080
#
# CSV 열: epoch_ms, time(호스트 로컬 시각), active, pending, idle, max
#   #250에서 뒤에 추가(앞 6열의 순서·이름·의미는 그대로다. 열 번호로 읽는 기존 스크립트·결과 문서는 영향이 없다):
#   acquire_count, acquire_sum_s, acquire_max_s
#       hikaricp_connections_acquire_seconds_count / _sum / _max. count·sum은 앱 기동 뒤 누적값(초)이라 구간 값은 두 샘플의 차이로 본다.
#       max는 Micrometer의 최근 구간(기본 2분, 감쇠) 최대 획득 대기 시간(초)이다
#   tomcat_busy, tomcat_current, tomcat_max
#       API 포트 커넥터(name="http-nio-<API 포트>")의 tomcat_threads_busy_threads / current_threads / config_max_threads.
#       management 포트(8081) 커넥터 줄은 name이 달라 고르지 않는다. 앱이 server.address로 주소를 묶으면 name이 달라져 빈 값이 된다.
#       SERVER_TOMCAT_MBEANREGISTRY_ENABLED=true(loadtest/.env.example)가 아니면 지표가 없어 빈 값이다
set -uo pipefail

OUT="${1:?usage: $0 <출력 CSV>}"
MANAGEMENT_URL="${MANAGEMENT_URL:-http://localhost:8081}"
INTERVAL="${INTERVAL:-1}"
API_PORT=""
if [[ "${BASE_URL:-}" =~ ^https?://[^/]*:([0-9]+)(/|$) ]]; then
	API_PORT="${BASH_REMATCH[1]}"
fi
API_PORT="${API_PORT:-${SERVER_PORT:-8080}}"
TOMCAT_CONNECTOR="http-nio-$API_PORT"
mkdir -p "$(dirname "$OUT")"

running=1
trap 'running=0' INT TERM

now_us() {
	local t="${EPOCHREALTIME/[.,]/}"
	echo "$t"
}

echo "epoch_ms,time,active,pending,idle,max,acquire_count,acquire_sum_s,acquire_max_s,tomcat_busy,tomcat_current,tomcat_max" > "$OUT"
step_us=$((INTERVAL * 1000000))
next_us=$(now_us)
while [ "$running" -eq 1 ]; do
	ts_us=$(now_us)
	printf -v ts '%(%Y-%m-%dT%H:%M:%S)T' "${ts_us:0:-6}"
	# 예: hikaricp_connections_active{pool="HikariPool-1"} 3.0  -> 마지막 필드
	#     tomcat_threads_busy_threads{application="...",name="http-nio-8080"} 3.0  -> name이 API 포트 커넥터인 줄만
	vals="$(curl -s --max-time 2 "$MANAGEMENT_URL/actuator/prometheus" 2>/dev/null | awk -v tname="name=\"$TOMCAT_CONNECTOR\"" '
		/^hikaricp_connections_active[{ ]/  { a = $NF }
		/^hikaricp_connections_pending[{ ]/ { p = $NF }
		/^hikaricp_connections_idle[{ ]/    { i = $NF }
		/^hikaricp_connections_max[{ ]/     { m = $NF }
		/^hikaricp_connections_acquire_seconds_count[{ ]/ { ac = $NF }
		/^hikaricp_connections_acquire_seconds_sum[{ ]/   { as = $NF }
		/^hikaricp_connections_acquire_seconds_max[{ ]/   { ax = $NF }
		/^tomcat_threads_busy_threads[{ ]/        && index($0, tname) { tb = $NF }
		/^tomcat_threads_current_threads[{ ]/     && index($0, tname) { tc = $NF }
		/^tomcat_threads_config_max_threads[{ ]/  && index($0, tname) { tm = $NF }
		END { printf "%s,%s,%s,%s,%s,%s,%s,%s,%s,%s", a, p, i, m, ac, as, ax, tb, tc, tm }')"
	echo "$((ts_us / 1000)),$ts,$vals" >> "$OUT"

	next_us=$((next_us + step_us))
	now=$(now_us)
	while [ "$next_us" -le "$now" ]; do
		next_us=$((next_us + step_us))
	done
	wait_us=$((next_us - now))
	# sleep을 백그라운드로 두고 wait해야 시그널을 받자마자 trap이 돈다.
	sleep "$((wait_us / 1000000)).$(printf '%06d' $((wait_us % 1000000)))" &
	wait $! 2>/dev/null || true
done
echo "hikari sampler stopped: $OUT ($(($(wc -l < "$OUT") - 1)) samples)" >&2
