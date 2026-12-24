#!/usr/bin/env bash
# 가짜 카카오 서버 제어 함수 — #250 (source해서 쓴다. 직접 실행하지 않는다)
#
#   source loadtest/scripts/lib/fake-kakao.sh
#   fk_require_running || exit 1
#   fk_set_mode delay 1000
#
# 서버는 loadtest/fake-kakao/server.mjs(README 13). 제어 포트의 /__control, /__stats, /__stats/reset을 부른다.
# env: FAKE_KAKAO_CONTROL_URL (기본 http://127.0.0.1:58081)
# JSON은 node -e 한 줄로 읽는다(jq를 가정하지 않는다. 서버가 Node라 node는 항상 있다).
#
# 함수 (실패하면 stderr에 이유를 쓰고 0이 아닌 값을 돌려준다. 인자가 틀리면 2. source한 셸을 끝내지 않는다)
#   fk_require_running            제어 포트가 응답하는지. 아니면 실행 방법을 출력
#   fk_set_mode <mode> [값]        ok | delay <ms> | status [코드, 기본 500] | hang | refuse. 성공하면 서버가 돌려준 현재 설정을 출력
#   fk_reset_stats                통계를 0으로
#   fk_dump_stats <파일>           GET /__stats 응답을 파일에 저장
#   fk_received <mode>            그 모드의 received(정수)를 출력
#   fk_inflight                   모든 모드의 inFlight 합(정수)을 출력
#   fk_wait_inflight_zero <초>     inFlight 합이 0이 될 때까지 기다린다. 넘으면 1
#   fk_stats_table <파일>          fk_dump_stats로 저장한 파일을 모드별 한 줄 표로 출력

FAKE_KAKAO_CONTROL_URL="${FAKE_KAKAO_CONTROL_URL:-http://127.0.0.1:58081}"
FAKE_KAKAO_CONTROL_URL="${FAKE_KAKAO_CONTROL_URL%/}"

# curl 래퍼: 2xx가 아니거나 연결 실패면 1. 응답 body는 stdout
_fk_curl() {
	local method="$1" path="$2" body="${3:-}" out code
	if [ -n "$body" ]; then
		out="$(curl -s --max-time 5 -w '\n%{http_code}' -X "$method" -H 'Content-Type: application/json' --data "$body" "$FAKE_KAKAO_CONTROL_URL$path")"
	else
		out="$(curl -s --max-time 5 -w '\n%{http_code}' -X "$method" "$FAKE_KAKAO_CONTROL_URL$path")"
	fi
	code="${out##*$'\n'}"
	out="${out%$'\n'*}"
	out="${out%$'\n'}"
	if [ "${code:0:1}" != "2" ]; then
		echo "fake-kakao: $method $path 실패 (HTTP ${code:-없음}) ${out}" >&2
		return 1
	fi
	printf '%s\n' "$out"
}

# stdin의 JSON에 JS 식을 적용해 출력한다. 식 안에서 JSON은 j
_fk_json() {
	node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{const j=JSON.parse(s);const v=('"$1"');process.stdout.write(String(v)+"\n")}catch(e){console.error("fake-kakao: "+e.message);process.exit(1)}})'
}

fk_require_running() {
	if ! _fk_curl GET /__control > /dev/null 2>&1; then
		echo "가짜 카카오 서버가 응답하지 않는다: $FAKE_KAKAO_CONTROL_URL/__control" >&2
		echo "  다른 창에서 실행: node loadtest/fake-kakao/server.mjs (README 13)" >&2
		return 1
	fi
}

fk_set_mode() {
	local mode="${1:-}" value="${2:-}" body
	case "$mode" in
		ok | hang | refuse) body="{\"mode\":\"$mode\"}" ;;
		delay)
			if ! [[ "$value" =~ ^[0-9]+$ ]]; then
				echo "usage: fk_set_mode delay <ms>" >&2
				return 2
			fi
			body="{\"mode\":\"delay\",\"delayMs\":$value}"
			;;
		status)
			value="${value:-500}"
			if ! [[ "$value" =~ ^[0-9]+$ ]]; then
				echo "usage: fk_set_mode status [코드]" >&2
				return 2
			fi
			body="{\"mode\":\"status\",\"status\":$value}"
			;;
		*)
			echo "usage: fk_set_mode ok | delay <ms> | status [코드] | hang | refuse (받은 값: $mode)" >&2
			return 2
			;;
	esac
	_fk_curl POST /__control "$body"
}

fk_reset_stats() {
	_fk_curl POST /__stats/reset > /dev/null
}

# 인자 하나가 비어 있으면 usage를 쓰고 1
_fk_need_arg() {
	if [ -z "$2" ]; then
		echo "usage: $1" >&2
		return 1
	fi
}

fk_dump_stats() {
	local file="${1:-}" out
	_fk_need_arg 'fk_dump_stats <파일>' "$file" || return 2
	out="$(_fk_curl GET /__stats)" || return 1
	printf '%s\n' "$out" > "$file"
}

fk_received() {
	local mode="${1:-}" out
	_fk_need_arg 'fk_received <mode>' "$mode" || return 2
	out="$(_fk_curl GET /__stats)" || return 1
	printf '%s' "$out" | MODE_NAME="$mode" _fk_json '(j.byMode[process.env.MODE_NAME] || (()=>{throw new Error("알 수 없는 mode: "+process.env.MODE_NAME)})()).received'
}

fk_inflight() {
	local out
	out="$(_fk_curl GET /__stats)" || return 1
	printf '%s' "$out" | _fk_json 'Object.values(j.byMode).reduce((a,m)=>a+m.inFlight,0)'
}

fk_wait_inflight_zero() {
	local timeout="${1:-30}" start=$SECONDS n
	while :; do
		n="$(fk_inflight)" || return 1
		if [ "$n" = "0" ]; then
			return 0
		fi
		if [ $((SECONDS - start)) -ge "$timeout" ]; then
			echo "fake-kakao: ${timeout}초 안에 진행 중 요청이 0이 되지 않았다(inFlight=$n)" >&2
			return 1
		fi
		sleep 1
	done
}

fk_stats_table() {
	local file="${1:-}"
	_fk_need_arg 'fk_stats_table <파일>' "$file" || return 2
	_fk_json '["mode       received completed inFlight clientAborted serverAborted"].concat(Object.entries(j.byMode).map(([k,m])=>k.padEnd(11)+String(m.received).padEnd(9)+String(m.completed).padEnd(10)+String(m.inFlight).padEnd(9)+String(m.clientAborted).padEnd(14)+m.serverAborted)).concat(["notFound="+j.notFound+" startedAt="+j.startedAt+" config="+JSON.stringify(j.config)]).join("\n")' < "$file"
}
