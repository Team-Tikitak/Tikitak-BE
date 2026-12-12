#!/usr/bin/env bash
# 실제 FCM dry run(validate_only) 발송 처리량 측정 한 번을 묶어서 실행한다 — #252
#   0) 환경 확인: loadtest/.env(LF, FIREBASE_CREDENTIALS_BASE64 있음), compose 프로젝트 이름과 postgres 컨테이너의
#      working_dir가 이 폴더, 앱 포트(MANAGEMENT_SERVER_PORT)에 다른 앱이 없음, bootJar jar 있음
#   1) 시각 확인(KST): 운영 질문 도착 알림(10:03)과 FCM 권고 구간(:00/:15/:30/:45 앞뒤 2분)을 피해서 시작한다.
#      09:55~10:12면 10:13까지, 분 % 15가 3~9가 아니면 다음 3분(:03/:18/:33/:48)까지 기다린다
#   2) 앱을 dev,fcm-dryrun 프로필로 백그라운드 기동. 기동 직후 FcmDryRunMeasureRunner가 별도 스레드에서
#      warmup 1묶음 → measure N묶음(동시 C) → (--with-real-token이면) compare 가짜1·실제1·가짜1 → (probe>0이면) probe를 보낸다.
#      dryRun은 코드에 true로 고정돼 있어 기기로 알림이 가지 않는다
#   3) "FCM dry run measurement finished." 또는 failed 로그를 기다림
#   4) 앱 종료, 로그에서 측정 줄을 -summary.txt로 뽑음, 실제 토큰 전체 문자열이 로그에 없는지 확인
# 결과는 loadtest/results/raw/<RUN_ID>-fcm-dryrun[-<label>]-{app.log,summary.txt} 로 남는다(RUN_ID = 호스트 로컬 시각).
#
# 사용 (저장소 루트 또는 어디서든, Git Bash)
#   bash loadtest/scripts/run-fcm-dryrun-measure.sh --label seq-1 --bundles 20 --concurrency 1 --probe-count 10 --with-real-token
#   bash loadtest/scripts/run-fcm-dryrun-measure.sh --label c4-1 --bundles 20 --concurrency 4
#   bash loadtest/scripts/run-fcm-dryrun-measure.sh --label real-c1-1 --bundles 20 --concurrency 1 --probe-count 10 --with-real-token --real-token-measure
#
# 인자
#   --bundles N         measure 단계 묶음 수(1~50). 기본 20
#   --concurrency N     measure 단계 동시 호출 수(1~4). 기본 1
#   --probe-count N     토큰 1개짜리 순차 호출 수(0~20). 기본 0
#   --bundle-size N     묶음 크기(1~500). 기본 500
#   --with-real-token   loadtest/.env의 FCM_DRYRUN_REAL_TOKEN으로 compare 단계(가짜1·실제1·가짜1)를 실행한다. 없으면 그 값을 비워서 넘긴다.
#                       같은 기기에 보내므로 직전 실제 토큰 회차와 MIN_REAL_GAP초(기본 90) 넘게 띄운다
#   --real-token-measure  measure·probe 단계도 실제 토큰으로 보낸다(--with-real-token 필요. #252 주 측정).
#                       어느 묶음이든 QUOTA_EXCEEDED가 오면 앱이 이후 발송을 멈추고, 스크립트는 result=quota-stopped로 끝난다
#   --label TEXT        파일 이름에 붙일 이름. 영문·숫자·-·_ 만
# 그 밖의 env
#   MEASURE_TIMEOUT     앱 기동부터 종료 로그까지 기다리는 최대 초(기본 900)
#   SKIP_TIME_GUARD=1   1)의 시각 확인을 건너뛴다(로컬 시험용. 운영과 같은 Firebase 프로젝트면 쓰지 않는다)
#   JAR, RUN_ID         run-batch-measure.sh와 같다
#
# 종료 코드: 0 = finished 로그 확인, 1 = 실패(앱 기동 실패, 시간 초과, failed 로그, quota-stopped, 토큰 노출), 2 = 사전 확인 실패.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

# PC 공용 측정 잠금(README 10-4) 안에서 다시 실행한다.
case " $* " in *" -h "* | *" --help "*) ;; *)
	if [ "${_RUN_FCM_DRYRUN_IN_LOCK:-}" != 1 ]; then
		_RUN_FCM_DRYRUN_IN_LOCK=1 exec bash "$ROOT/loadtest/scripts/measure-lock.sh" bash "$ROOT/loadtest/scripts/run-fcm-dryrun-measure.sh" "$@"
	fi
	unset _RUN_FCM_DRYRUN_IN_LOCK ;;
esac

usage() {
	awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"
}

BUNDLES=20
CONCURRENCY=1
PROBE_COUNT=0
BUNDLE_SIZE=500
WITH_REAL_TOKEN=0
REAL_TOKEN_MEASURE=false
RUN_LABEL="${RUN_LABEL:-}"
while [ $# -gt 0 ]; do
	case "$1" in
		--bundles) BUNDLES="${2:?--bundles 값}"; shift 2 ;;
		--concurrency) CONCURRENCY="${2:?--concurrency 값}"; shift 2 ;;
		--probe-count) PROBE_COUNT="${2:?--probe-count 값}"; shift 2 ;;
		--bundle-size) BUNDLE_SIZE="${2:?--bundle-size 값}"; shift 2 ;;
		--with-real-token) WITH_REAL_TOKEN=1; shift ;;
		--real-token-measure) REAL_TOKEN_MEASURE=true; shift ;;
		--label) RUN_LABEL="${2:?--label 값}"; shift 2 ;;
		-h | --help) usage; exit 0 ;;
		*) echo "알 수 없는 인자: $1 (--help 참고)" >&2; exit 2 ;;
	esac
done
for pair in "bundles:$BUNDLES" "concurrency:$CONCURRENCY" "probe-count:$PROBE_COUNT" "bundle-size:$BUNDLE_SIZE"; do
	if ! [[ "${pair#*:}" =~ ^[0-9]+$ ]]; then
		echo "${pair%%:*}은 0 이상의 정수여야 한다: ${pair#*:} (범위는 앱이 기동할 때 검사한다)" >&2
		exit 2
	fi
done
if [ -n "$RUN_LABEL" ] && ! [[ "$RUN_LABEL" =~ ^[A-Za-z0-9_-]+$ ]]; then
	echo "label은 영문·숫자·-·_ 만 쓴다: $RUN_LABEL" >&2
	exit 2
fi
if [ "$REAL_TOKEN_MEASURE" = true ] && [ "$WITH_REAL_TOKEN" != 1 ]; then
	echo "--real-token-measure 는 --with-real-token 과 함께 쓴다." >&2
	exit 2
fi
MEASURE_TIMEOUT="${MEASURE_TIMEOUT:-900}"
MIN_REAL_GAP="${MIN_REAL_GAP:-90}"

ENV_FILE="loadtest/.env"
COMPOSE=(docker compose -f loadtest/docker-compose.yml)
env_file_value() {
	sed -n "s/^$1=//p" "$ENV_FILE" 2>/dev/null | tr -d '\r' | tail -n 1
}

# ---------------------------------------------------------------------------
# 0) 환경 확인
# ---------------------------------------------------------------------------
if [ ! -f "$ENV_FILE" ]; then
	echo "$ENV_FILE 가 없다. README 3번과 12번을 먼저 한다." >&2
	exit 2
fi
if grep -q $'\r' "$ENV_FILE"; then
	echo "$ENV_FILE 줄 끝이 CRLF다. LF로 바꾼다(README 3번)." >&2
	exit 2
fi
if [ -z "$(env_file_value FIREBASE_CREDENTIALS_BASE64)" ]; then
	echo "$ENV_FILE 의 FIREBASE_CREDENTIALS_BASE64 가 비어 있다. 비어 있으면 FirebaseConfig가 꺼져 측정하지 않는다(README 12번)." >&2
	exit 2
fi
REAL_TOKEN=""
if [ "$WITH_REAL_TOKEN" = 1 ]; then
	REAL_TOKEN="$(env_file_value FCM_DRYRUN_REAL_TOKEN)"
	if [ -z "$REAL_TOKEN" ]; then
		echo "--with-real-token 인데 $ENV_FILE 의 FCM_DRYRUN_REAL_TOKEN 이 비어 있다." >&2
		exit 2
	fi
fi
PROJECT="$(env_file_value LOADTEST_PROJECT)"
PROJECT="${PROJECT:-tikitak-loadtest}"
CONFIG_NAME="$("${COMPOSE[@]}" config 2>/dev/null | tr -d '\r' | sed -n 's/^name: //p' | head -n 1)"
if [ -z "$CONFIG_NAME" ] || [ "$CONFIG_NAME" != "$PROJECT" ]; then
	echo "compose 프로젝트 이름($CONFIG_NAME)이 $ENV_FILE의 LOADTEST_PROJECT($PROJECT)와 다르다(README 10-1)." >&2
	exit 2
fi
PG_CONTAINER="$PROJECT-postgres"
if [ "$(docker inspect -f '{{.State.Running}}' "$PG_CONTAINER" 2>/dev/null | tr -d '\r')" != "true" ]; then
	echo "$PG_CONTAINER 컨테이너가 떠 있지 않다. docker compose -f loadtest/docker-compose.yml up -d --wait postgres redis 를 먼저 한다." >&2
	exit 2
fi
normalize_dir() { tr -d '\r' | tr '\\' '/' | sed 's#/*$##' | tr '[:upper:]' '[:lower:]'; }
PG_WORKDIR="$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$PG_CONTAINER" 2>/dev/null | normalize_dir)"
THIS_DIR="$( (pwd -W 2>/dev/null || pwd) | normalize_dir)/loadtest"
if [ -z "$PG_WORKDIR" ] || [ "$PG_WORKDIR" != "$THIS_DIR" ]; then
	echo "$PG_CONTAINER 는 다른 폴더의 compose로 만든 컨테이너다(working_dir=$PG_WORKDIR, 이 폴더=$THIS_DIR). README 10-1." >&2
	exit 2
fi
APP_MANAGEMENT_PORT="$(env_file_value MANAGEMENT_SERVER_PORT)"
APP_MANAGEMENT_PORT="${APP_MANAGEMENT_PORT:-8081}"
MANAGEMENT_URL="http://localhost:$APP_MANAGEMENT_PORT"
if curl -s --max-time 2 -o /dev/null "$MANAGEMENT_URL/actuator/health"; then
	echo "$MANAGEMENT_URL 에 이미 앱이 떠 있다. 그 앱을 끄고 다시 실행한다(회차마다 새로 기동해 첫 호출을 잰다)." >&2
	exit 2
fi
if [ -z "${JAR:-}" ]; then
	JAR="$(ls -1 build/libs/*-SNAPSHOT.jar 2>/dev/null | grep -v -- '-plain' | head -n 1)"
fi
if [ -z "$JAR" ] || [ ! -f "$JAR" ]; then
	echo "실행할 jar가 없다. ./gradlew bootJar 를 먼저 한다(또는 JAR=경로)." >&2
	exit 2
fi

RAW="loadtest/results/raw"
mkdir -p "$RAW"
LAST_REAL_FILE="$RAW/.fcm-dryrun-last-real-epoch"
if [ "$WITH_REAL_TOKEN" = 1 ] && [ -f "$LAST_REAL_FILE" ]; then
	gap=$(( $(date +%s) - $(cat "$LAST_REAL_FILE") ))
	if [ "$gap" -lt "$MIN_REAL_GAP" ]; then
		wait_s=$((MIN_REAL_GAP - gap))
		echo "== 직전 실제 토큰 회차와 ${gap}초 차이. ${wait_s}초 기다린다(기기당 한도 보호) =="
		sleep "$wait_s"
	fi
fi

# ---------------------------------------------------------------------------
# 1) 시각 확인 (KST)
# ---------------------------------------------------------------------------
if [ "${SKIP_TIME_GUARD:-}" != 1 ]; then
	while true; do
		# Git Bash(MSYS)는 TZ=Asia/Seoul을 몰라 UTC로 계산한다. POSIX 표기 KST-9(UTC+9)를 쓴다
		hm="$(TZ=KST-9 date '+%H %M')"
		h=$((10#${hm% *}))
		m=$((10#${hm#* }))
		mins=$((h * 60 + m))
		if [ "$mins" -ge $((9 * 60 + 55)) ] && [ "$mins" -le $((10 * 60 + 12)) ]; then
			echo "== KST $h:$m. 운영 질문 도착 알림(10:03) 구간이라 10:13까지 기다린다 =="
		elif [ $((m % 15)) -lt 3 ] || [ $((m % 15)) -gt 9 ]; then
			echo "== KST $h:$m. FCM 권고 구간(:00/:15/:30/:45 앞뒤 2분)과 겹치지 않게 다음 :03/:18/:33/:48까지 기다린다 =="
		else
			break
		fi
		sleep 20
	done
fi

RUN_ID="${RUN_ID:-$(date '+%Y%m%d-%H%M%S')}"
LABEL="fcm-dryrun${RUN_LABEL:+-$RUN_LABEL}"
PREFIX="$RAW/$RUN_ID-$LABEL"
APP_LOG="$PREFIX-app.log"
SUMMARY="$PREFIX-summary.txt"

APP_PID=""
stop_app() {
	if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
		kill "$APP_PID" 2>/dev/null
		for _ in $(seq 1 30); do
			kill -0 "$APP_PID" 2>/dev/null || break
			sleep 1
		done
		if kill -0 "$APP_PID" 2>/dev/null; then
			kill -9 "$APP_PID" 2>/dev/null
		fi
		wait "$APP_PID" 2>/dev/null
	fi
	APP_PID=""
}
trap 'stop_app' EXIT
trap 'echo "중단됨" >&2; exit 130' INT TERM

echo "== run $RUN_ID ($LABEL) bundles=$BUNDLES concurrency=$CONCURRENCY probe=$PROBE_COUNT bundleSize=$BUNDLE_SIZE realToken=$WITH_REAL_TOKEN realTokenMeasure=$REAL_TOKEN_MEASURE =="

# ---------------------------------------------------------------------------
# 2) 앱 기동
# ---------------------------------------------------------------------------
set -a
# shellcheck disable=SC1090
source "$ENV_FILE"
set +a
export SPRING_PROFILES_ACTIVE=dev,fcm-dryrun
export DAILY_QUESTION_OPENED_NOTIFICATION_CRON=-
export FCM_DRYRUN_RUN_ON_STARTUP=true
export FCM_DRYRUN_BUNDLES="$BUNDLES"
export FCM_DRYRUN_CONCURRENCY="$CONCURRENCY"
export FCM_DRYRUN_PROBE_COUNT="$PROBE_COUNT"
export FCM_DRYRUN_BUNDLE_SIZE="$BUNDLE_SIZE"
export FCM_DRYRUN_REAL_TOKEN="$REAL_TOKEN"
export FCM_DRYRUN_REAL_TOKEN_MEASURE="$REAL_TOKEN_MEASURE"
APP_LAUNCHED_AT="$(date '+%Y-%m-%dT%H:%M:%S%z')"
nohup java -Duser.timezone=Asia/Seoul -jar "$JAR" > "$APP_LOG" 2>&1 &
APP_PID=$!
app_start=$SECONDS
echo "   pid=$APP_PID log=$APP_LOG"

# ---------------------------------------------------------------------------
# 3) 종료 로그 대기
# ---------------------------------------------------------------------------
FINISHED_MARK="FCM dry run measurement finished."
FAILED_MARK="FCM dry run measurement failed"
SKIPPED_MARK="FCM dry run measurement is not run"
SKIPPED_MARK2="FCM dry run measurement skipped"
QUOTA_MARK="FCM dry run measurement stopped: QUOTA_EXCEEDED"
RESULT="ok"
while true; do
	mark="$(grep -o -F -e "$FINISHED_MARK" -e "$FAILED_MARK" -e "$SKIPPED_MARK" -e "$SKIPPED_MARK2" -e "$QUOTA_MARK" -e "APPLICATION FAILED TO START" "$APP_LOG" 2>/dev/null | head -n 1)"
	if [ "$mark" = "$FINISHED_MARK" ]; then
		break
	fi
	if [ "$mark" = "$QUOTA_MARK" ]; then
		echo "QUOTA_EXCEEDED가 와서 앱이 발송을 멈췄다. 한도 영향이 풀릴 때까지 다음 회차를 미룬다." >&2
		RESULT="quota-stopped"
		break
	fi
	if [ "$mark" = "$FAILED_MARK" ]; then
		echo "측정 중 실패 로그가 나왔다. $APP_LOG 를 본다." >&2
		RESULT="measure-failed"
		break
	fi
	if [ "$mark" = "$SKIPPED_MARK" ] || [ "$mark" = "$SKIPPED_MARK2" ]; then
		echo "Runner가 측정을 실행하지 않았다(run-on-startup 또는 FirebaseMessaging 빈 없음). $APP_LOG 를 본다." >&2
		RESULT="skipped"
		break
	fi
	if [ -n "$mark" ] || ! kill -0 "$APP_PID" 2>/dev/null; then
		echo "앱이 기동 중에 멈췄다. $APP_LOG 를 본다." >&2
		RESULT="app-failed"
		break
	fi
	if [ $((SECONDS - app_start)) -ge "$MEASURE_TIMEOUT" ]; then
		echo "${MEASURE_TIMEOUT}초 안에 측정이 끝나지 않았다." >&2
		RESULT="timeout"
		break
	fi
	sleep 2
done
APP_SECONDS=$((SECONDS - app_start))

# ---------------------------------------------------------------------------
# 4) 앱 종료, 요약, 토큰 노출 확인
# ---------------------------------------------------------------------------
stop_app
if [ "$WITH_REAL_TOKEN" = 1 ]; then
	date +%s > "$LAST_REAL_FILE"
fi
TOKEN_LEAK="no"
if [ -n "$REAL_TOKEN" ] && grep -q -F -- "$REAL_TOKEN" "$APP_LOG"; then
	# 로그에 실제 토큰 전체가 남았다. 파일에서 지우고 실패로 끝낸다(Runner의 마스킹이 깨진 것이다)
	TOKEN_LEAK="yes (masked in file)"
	sed -i "s|$REAL_TOKEN|<REAL_TOKEN_REDACTED>|g" "$APP_LOG"
	RESULT="token-leak"
fi
FIREBASE_KEY="$(env_file_value FIREBASE_CREDENTIALS_BASE64)"
if grep -q -F -- "${FIREBASE_KEY:0:40}" "$APP_LOG"; then
	TOKEN_LEAK="$TOKEN_LEAK; firebase key prefix found"
	RESULT="token-leak"
fi
{
	echo "run_id=$RUN_ID"
	echo "label=$LABEL"
	echo "app_launched_at=$APP_LAUNCHED_AT"
	echo "jar=$JAR"
	echo "jar_mtime=$(date -r "$JAR" '+%Y-%m-%dT%H:%M:%S%z' 2>/dev/null)"
	echo "bundles=$BUNDLES concurrency=$CONCURRENCY probe_count=$PROBE_COUNT bundle_size=$BUNDLE_SIZE with_real_token=$WITH_REAL_TOKEN real_token_measure=$REAL_TOKEN_MEASURE"
	echo "result=$RESULT"
	echo "app_seconds=$APP_SECONDS"
	echo "token_leak=$TOKEN_LEAK"
	echo "--- FCM dry run lines ---"
	grep -F "FCM dry run" "$APP_LOG"
} > "$SUMMARY"
echo "== result=$RESULT summary=$SUMMARY =="
if [ "$RESULT" != "ok" ]; then
	exit 1
fi
exit 0
