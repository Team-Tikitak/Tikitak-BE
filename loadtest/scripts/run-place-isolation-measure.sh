#!/usr/bin/env bash
# 장소 검색 격리 측정 1회 (조건 하나) — #250
#
# 가짜 카카오 서버의 동작을 조건에 맞게 바꾸고, 고정 조회 부하(fixed) + 장소 검색 단계 부하(place)를 잰다.
# 잠금·측정 전 웜업·pg_stat_statements·Hikari 샘플러·외부 부하 기록은 run-measure.sh를 그대로 쓴다(MODE=place).
# 이 스크립트는 조건 설정, 실제 카카오 보호 확인, 가짜 카카오 통계, 단계별 dropped 집계만 한다.
#
# 사용 (가짜 카카오 서버와 앱이 떠 있어야 한다. README 13)
#   FIXED_RATE=30 bash loadtest/scripts/run-place-isolation-measure.sh <조건>
#   조건: C0 C1 D100 D1000 D3000 D4500 F5XX FHANG FREFUSE (아래 CONDITION_TABLE)
#
# 순서
#   0) PC 공용 잠금(measure-lock.sh)을 잡고 이 스크립트를 그 안에서 다시 실행한다. 아래는 모두 잠금 안이다
#   1) 가짜 카카오 제어 포트 확인, C1(ok)로 둔다(웜업 동안 C1)
#   2) run-measure.sh place <조건>: 잠금 → 웜업(read-api-baseline.js mixed 비중) → 남은 요청 대기
#      → PRE hook(이 스크립트 --hook-pre):
#           a. 실제 카카오 보호: C1에서 장소 검색 1건(k6/place-search-probe.js)을 보내 가짜 카카오 ok received가 정확히 1 늘었는지,
#              응답이 200인지 본다. 아니면 hook이 실패해 run-measure.sh가 측정 k6를 돌리지 않고 멈춘다
#           b. 조건 모드로 바꾸고 가짜 카카오 통계를 0으로
#      → pg_stat_statements reset → Hikari 샘플러 → k6(place-search-isolation.js) → 샘플러 종료
#      → POST hook(이 스크립트 --hook-post): 가짜 카카오 통계 저장, 단계별 dropped 집계 → pg_stat_statements 덤프
#   3) 끝나면(실패·중단 포함) C1로 되돌리고 진행 중 요청이 0이 될 때까지 기다린다
#
# 결과: loadtest/results/raw/<RUN_ID>-place-<조건>-* (run-measure.sh 파일 + 아래)
#   -probe-k6.log            보호 확인 요청 1건의 결과
#   -fake-kakao-start.json   조건 적용·통계 초기화 직후의 /__stats (config에 조건 모드가 있다)
#   -fake-kakao-stats.json   k6 종료 뒤 /__stats, -fake-kakao-stats.txt 같은 내용의 표
#   -dropped-by-stage.csv    -stages.csv 구간별 dropped_iterations(fixed, place). k6 CSV의 timestamp가 초 단위라 경계에서 1초 오차가 있다
#
# env
#   FIXED_RATE              (필수) fixed RPS. 이 PC에서 잰 상한의 60%를 10 단위로 내린 값(계약 결정 5, README 13)
#   FAKE_KAKAO_CONTROL_URL  가짜 카카오 제어 주소(기본 http://127.0.0.1:58081, lib/fake-kakao.sh)
#   FAKE_KAKAO_RESTORE_WAIT 끝난 뒤 진행 중 요청을 기다리는 최대 초(기본 30)
#   그 밖의 env(PLACE_RATES, STAGE_DURATION, TRANSITION, MAX_VUS_FIXED, MAX_VUS_PLACE, PREWARM_*, RUN_ID, PICK 등)는
#   run-measure.sh와 k6로 그대로 넘어간다. PLACE_OFF는 조건표가 정한다(C0만 1).
# 종료 코드: run-measure.sh의 것(k6 종료 코드, 보호 확인·hook 실패면 1). 사용법 오류 2.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
SELF="$ROOT/loadtest/scripts/run-place-isolation-measure.sh"
# shellcheck source=lib/fake-kakao.sh
source "$ROOT/loadtest/scripts/lib/fake-kakao.sh"

# 조건 → 가짜 카카오 모드. 값이 없으면 -. place off면 장소 검색 시나리오가 없다(같은 길이의 고정 부하만)
CONDITION_TABLE=(
	# 조건   모드    값     place
	"C0      ok      -      off"
	"C1      ok      -      on"
	"D100    delay   100    on"
	"D1000   delay   1000   on"
	"D3000   delay   3000   on"
	"D4500   delay   4500   on"
	"F5XX    status  500    on"
	"FHANG   hang    -      on"
	"FREFUSE refuse  -      on"
)

usage() {
	local names=() row c
	for row in "${CONDITION_TABLE[@]}"; do
		read -r c _ <<< "$row"
		names+=("$c")
	done
	echo "usage: FIXED_RATE=<RPS> $0 <조건>   조건: ${names[*]}" >&2
	exit 2
}

# 조건 한 줄을 COND_MODE, COND_VALUE, COND_PLACE에 넣는다. 없는 조건이면 1
read_condition() {
	local row c m v p
	for row in "${CONDITION_TABLE[@]}"; do
		read -r c m v p <<< "$row"
		if [ "$c" = "$1" ]; then
			COND_MODE="$m"
			COND_VALUE="$v"
			COND_PLACE="$p"
			return 0
		fi
	done
	return 1
}

apply_condition() {
	if [ "$COND_VALUE" = "-" ]; then
		fk_set_mode "$COND_MODE"
	else
		fk_set_mode "$COND_MODE" "$COND_VALUE"
	fi
}

# 실제 카카오 보호 1단계: loadtest/.env의 KAKAO_MAP_BASE_URL이 가짜 카카오 API 포트인지 본다(요청을 보내기 전).
# 실행 중인 앱이 이 .env로 떴는지는 알 수 없으므로 2단계 probe로 다시 확인한다.
check_env_base_url() {
	local url port="${FAKE_KAKAO_PORT:-58080}"
	url="$(grep -E '^KAKAO_MAP_BASE_URL=' "$ROOT/loadtest/.env" 2> /dev/null | tail -n 1 | cut -d= -f2- | tr -d '\r')"
	if ! [[ "$url" =~ ^http://(localhost|127\.0\.0\.1):${port}/*$ ]]; then
		echo "실제 카카오 보호: loadtest/.env의 KAKAO_MAP_BASE_URL이 가짜 카카오(http://localhost:$port)가 아니다: '${url}'" >&2
		echo "  .env를 고치고 앱을 다시 띄운다(README 13-1). 장소 검색 요청을 보내지 않고 멈춘다." >&2
		return 1
	fi
}

# 실제 카카오 보호 2단계: C1에서 장소 검색 1건을 보내 가짜 카카오가 받았는지 본다.
# 앱이 .env와 다른 주소로 떠 있으면 이 1건은 그 주소로 가고(가짜 키라 인증 실패), received가 늘지 않아 여기서 멈춘다.
guard_real_kakao() {
	local prefix="$1" before after probe_status
	check_env_base_url || return 1
	fk_set_mode ok > /dev/null || return 1
	fk_wait_inflight_zero 30 || return 1
	before="$(fk_received ok)" || return 1
	echo "== 실제 카카오 보호 확인: 장소 검색 1건 ($BASE_URL) =="
	k6 run --quiet loadtest/k6/place-search-probe.js 2>&1 | tee "$prefix-probe-k6.log"
	probe_status=${PIPESTATUS[0]}
	after="$(fk_received ok)" || return 1
	if [ "$after" -ne $((before + 1)) ]; then
		echo "실제 카카오 보호: 가짜 카카오 ok received가 $before -> $after 이다(정확히 1 늘어야 한다)." >&2
		echo "  앱이 loadtest/.env의 KAKAO_MAP_BASE_URL(가짜 서버 API 포트)로 떴는지, 다른 클라이언트가 가짜 서버를 부르지 않는지 확인한다." >&2
		return 1
	fi
	if [ "$probe_status" -ne 0 ]; then
		echo "실제 카카오 보호: 가짜 카카오는 요청을 받았지만 앱 응답이 200이 아니다(k6 exit $probe_status, $prefix-probe-k6.log)." >&2
		return 1
	fi
	echo "== 보호 확인 통과: 가짜 카카오 ok received $before -> $after =="
}

# -stages.csv 구간별 dropped_iterations. k6 CSV(--out csv) 헤더에서 열 위치를 찾는다.
dropped_by_stage() {
	local stages="$1" gz="$2"
	if [ ! -s "$stages" ] || [ ! -s "$gz" ]; then
		echo "단계별 dropped: 입력이 없다($stages, $gz)" >&2
		return 1
	fi
	gzip -dc "$gz" | awk -F, -v stages="$stages" '
		BEGIN {
			while ((getline line < stages) > 0) {
				if (++n == 1) continue
				split(line, f, ",")
				k++; st[k] = f[1]; rate[k] = f[2]; from[k] = f[3]; to[k] = f[4]
			}
		}
		NR == 1 {
			for (i = 1; i <= NF; i++) col[$i] = i
			if (!("timestamp" in col) || !("scenario" in col) || !("metric_value" in col)) {
				print "k6 CSV 헤더에 timestamp·scenario·metric_value 열이 없다: " $0 > "/dev/stderr"
				bad = 1; exit 1
			}
			next
		}
		$1 == "dropped_iterations" {
			t = $col["timestamp"] + 0
			if (t < 100000000000) t = t * 1000 # 초 → ms (k6 기본 timeFormat=unix)
			idx = "after"
			if (t < from[1]) idx = "before"
			for (i = 1; i <= k; i++) if (t >= from[i] && t < to[i]) { idx = i; break }
			c[idx, $col["scenario"]] += $col["metric_value"]
		}
		END {
			if (bad) exit 1
			print "stage,rate,from_epoch_ms,to_epoch_ms,fixed_dropped,place_dropped"
			if (c["before", "fixed"] + c["before", "place"] > 0) printf "before,,,,%d,%d\n", c["before", "fixed"], c["before", "place"]
			for (i = 1; i <= k; i++) printf "%s,%s,%s,%s,%d,%d\n", st[i], rate[i], from[i], to[i], c[i, "fixed"], c[i, "place"]
			if (c["after", "fixed"] + c["after", "place"] > 0) printf "after,,,,%d,%d\n", c["after", "fixed"], c["after", "place"]
		}'
}

# 장소 부하 미달 단계: place dropped가 있으면 그 단계는 목표 RPS보다 적게 보낸 것이라, PASS여도 판정에 쓰지 않는다.
# 결과는 -stage-validity.txt. 미달한 PASS 단계가 있으면 1(VU를 늘려 다시 잰다. README 13-6)
check_place_underload() {
	local csv="$1" summary="$2" out="$3"
	node -e '
		const fs = require("fs");
		const [csv, summary, out] = process.argv.slice(1);
		const dropped = {};
		for (const line of fs.readFileSync(csv, "utf8").trim().split(/\r?\n/).slice(1)) {
			const f = line.split(",");
			dropped[f[0]] = Number(f[5]);
		}
		const stages = JSON.parse(fs.readFileSync(summary, "utf8")).judgement.stages;
		const bad = stages.filter((s) => s.verdict === "PASS" && dropped[s.stage] > 0);
		const lines = ["stage,verdict,place_dropped,valid"];
		for (const s of stages) {
			const d = dropped[s.stage] ?? "";
			lines.push([s.stage, s.verdict, d, s.verdict === "PASS" && d > 0 ? "no(place underload)" : "yes"].join(","));
		}
		fs.writeFileSync(out, lines.join("\n") + "\n");
		console.log(lines.join("\n"));
		if (bad.length > 0) {
			console.error("장소 부하 미달로 판정에 쓰지 않는 PASS 단계: " + bad.map((s) => s.stage).join(", ") + " (MAX_VUS_PLACE를 늘려 다시 잰다)");
			process.exit(1);
		}
	' "$csv" "$summary" "$out"
}

# ---------------------------------------------------------------------------
# hook (run-measure.sh가 MEASURE_PREFIX와 함께 부른다)
# ---------------------------------------------------------------------------
hook_pre() {
	fk_require_running || exit 1
	guard_real_kakao "$MEASURE_PREFIX" || exit 1
	echo "== 조건 $COND: 가짜 카카오 $COND_MODE ${COND_VALUE/#-/} (place $COND_PLACE) =="
	apply_condition || exit 1
	fk_reset_stats || exit 1
	fk_dump_stats "$MEASURE_PREFIX-fake-kakao-start.json" || exit 1
}

hook_post() {
	local rc=0
	echo "== 가짜 카카오 통계 ($MEASURE_PREFIX-fake-kakao-stats.json) =="
	if fk_dump_stats "$MEASURE_PREFIX-fake-kakao-stats.json"; then
		fk_stats_table "$MEASURE_PREFIX-fake-kakao-stats.json" | tee "$MEASURE_PREFIX-fake-kakao-stats.txt"
	else
		rc=1
	fi
	echo "== 단계별 dropped_iterations ($MEASURE_PREFIX-dropped-by-stage.csv) =="
	if dropped_by_stage "$MEASURE_PREFIX-stages.csv" "$MEASURE_PREFIX-k6-metrics.csv.gz" > "$MEASURE_PREFIX-dropped-by-stage.csv"; then
		cat "$MEASURE_PREFIX-dropped-by-stage.csv"
		if [ "$COND_PLACE" = "on" ]; then
			echo "== 단계 유효성: 장소 부하 미달 ($MEASURE_PREFIX-stage-validity.txt) =="
			check_place_underload "$MEASURE_PREFIX-dropped-by-stage.csv" "$MEASURE_PREFIX-k6-summary.json" "$MEASURE_PREFIX-stage-validity.txt" || rc=1
		fi
	else
		rc=1
	fi
	exit "$rc"
}

# ---------------------------------------------------------------------------
# 진입
# ---------------------------------------------------------------------------
case "${1:-}" in
	--hook-pre | --hook-post)
		COND="${2:-}"
		read_condition "$COND" || usage
		if [ -z "${MEASURE_PREFIX:-}" ]; then
			echo "$1 은 run-measure.sh가 MEASURE_PREFIX와 함께 부른다" >&2
			exit 2
		fi
		if [ "$1" = "--hook-pre" ]; then hook_pre; else hook_post; fi
		exit $?
		;;
esac

COND="${1:-}"
read_condition "$COND" || usage
if ! [[ "${FIXED_RATE:-}" =~ ^[1-9][0-9]*$ ]]; then
	echo "FIXED_RATE(고정 부하 RPS, 양의 정수)가 필요하다. 이 PC 상한의 60%를 10 단위로 내린 값(README 13)." >&2
	exit 2
fi
export FIXED_RATE
check_env_base_url || exit 1
# 가짜 카카오 모드를 바꾸기 전에 PC 공용 잠금을 잡는다. 잠금 밖에서 모드를 바꾸면, 잠금을 기다리는 두 번째 실행이
# 다른 실행의 측정 중 조건을 ok로 되돌린다. 중첩이면 measure-lock.sh가 다시 잡지 않고 바로 실행한다(run-measure.sh와 같은 방식).
if [ "${_PLACE_ISOLATION_IN_LOCK:-}" != 1 ]; then
	_PLACE_ISOLATION_IN_LOCK=1 exec bash "$ROOT/loadtest/scripts/measure-lock.sh" bash "$SELF" "$@"
fi
unset _PLACE_ISOLATION_IN_LOCK
fk_require_running || exit 1
fk_set_mode ok > /dev/null || exit 1

restore_c1() {
	echo "== 가짜 카카오 C1(ok)로 복구 ==" >&2
	if ! fk_set_mode ok > /dev/null || ! fk_wait_inflight_zero "${FAKE_KAKAO_RESTORE_WAIT:-30}"; then
		echo "가짜 카카오를 C1로 되돌리지 못했다. 다음 측정 전에 fk_set_mode ok를 직접 실행한다(README 13)." >&2
	fi
}
trap restore_c1 EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

export CONDITION="$COND"
export K6_SCRIPT="loadtest/k6/place-search-isolation.js"
printf -v PRE_MEASURE_HOOK 'bash %q --hook-pre %q' "$SELF" "$COND"
printf -v POST_MEASURE_HOOK 'bash %q --hook-post %q' "$SELF" "$COND"
export PRE_MEASURE_HOOK POST_MEASURE_HOOK
if [ "$COND_PLACE" = "off" ]; then
	export PLACE_OFF=1
else
	unset PLACE_OFF
fi

echo "== place isolation: $COND (가짜 카카오 $COND_MODE ${COND_VALUE/#-/}, place $COND_PLACE, fixed $FIXED_RATE RPS) =="
bash "$ROOT/loadtest/scripts/run-measure.sh" place "$COND"
exit $?
