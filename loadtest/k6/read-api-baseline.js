// 피드·알림 조회 API 베이스라인 측정 (#217)
//
// 실행은 저장소 루트에서 한다(요약 JSON 경로가 실행 위치 기준이다). 절차는 loadtest/README.md "8. 측정".
//   JWT_SECRET=<loadtest/.env 값> k6 run loadtest/k6/read-api-baseline.js                  # MODE=mixed
//   JWT_SECRET=... MODE=ramp k6 run loadtest/k6/read-api-baseline.js
//   JWT_SECRET=... MODE=solo API=map_pins k6 run loadtest/k6/read-api-baseline.js
//
// env
//   JWT_SECRET      (필수) 앱과 같은 HS256 키. VU가 회원의 첫 요청 때 access token을 서명해 VU 안에 캐시한다
//   MODE            mixed(기본) | ramp | solo
//   API             solo 대상 (아래 APIS 키)
//   BASE_URL        API 주소(기본 http://localhost:8080)
//   MANAGEMENT_URL  actuator 주소(기본 http://localhost:8081, loadtest/.env의 MANAGEMENT_SERVER_PORT). setup()의 health 확인에 쓴다
//   RATE            mixed 측정 RPS(기본 100) / solo RPS(기본 20)
//   WARMUP          mixed 웜업 시간(기본 1m)
//   WARMUP_RATE     mixed 웜업 RPS(기본 20)
//   WARMUP_ONLY     1이면 mixed에서 웜업 시나리오만 돌린다(판정 없음). scripts/run-measure.sh의 측정 전 웜업이 쓴다
//   DURATION        mixed 측정 시간(기본 5m) / solo 시간(기본 1m)
//   RAMP_RATES      ramp 단계 RPS 목록(기본 25,50,100,200,400)
//   STAGE_DURATION  ramp 단계 유지 시간(기본 2m)
//   TRANSITION      ramp 단계 사이 전환 시간(기본 10s, 이 구간 요청은 stage=transition)
//   MAX_VUS         maxVUs(기본 300)
//   RUN_ID          요약 파일 이름 접두사(기본 실행 시각). scripts/run-measure.sh가 넘긴다
//   SUMMARY_DIR     요약 저장 디렉터리(기본 loadtest/results/raw)
//   TARGETS, COMMENT_FEEDS  입력 JSON 경로(이 파일 기준, 기본 ./data/targets.json, ./data/comment-feeds.json)
//   PICK            요청 대상 고르는 방식. team(기본, #217 스트레스 시드) | member(growth 시드)
//                     team  : 팀을 먼저 고르고(BIG_TEAM_RATIO 확률로 큰 팀) 그 팀 회원 중 하나
//                     member: 회원 전체에서 균등하게 하나, 두 팀 소속이면 그중 한 팀. 그 팀에 API 대상이 없으면
//                             회원을 다시 고르고(최대 MAX_PICK_ATTEMPTS번), 못 찾으면 요청하지 않고 에러로 센다
//                             (pick_failures 카운터, checks 'target picked' 실패)
//                     두 방식 모두 feed_deep은 커서를 먼저 고르고, 댓글 많은 피드는 피드를 먼저 고른 뒤 그 팀 회원으로 요청한다
//   BIG_TEAM_RATIO  PICK=team에서 큰 팀을 고를 확률(기본 0.3). PICK=member에서는 쓰지 않으므로 0이어야 한다
//   HEAVY_COMMENT_RATIO  댓글 요청 중 commentHeavyFeeds를 고를 확률(기본 0.2)
//   비율이 0보다 큰데 그 대상 배열(큰 팀, 댓글 많은 피드, 깊은 커서 등)이 비어 있으면 setup()이 원인을 출력하고 실패한다
//
// 토큰 서명, 입력 데이터 로드, 대상 고르기, API별 요청 만들기, 요약 유틸은 lib/에 있다(#250. place-search-isolation.js와 함께 쓴다).
// 이 파일에는 모드별 시나리오·threshold·요약 형식만 둔다.

import http from 'k6/http';
import { parseDuration, parseIntList, trimUrl } from './lib/common/env.js';
import { MAX_PICK_ATTEMPTS, createPicker, readPickOptions } from './lib/read/picker.js';
import { createReadApis } from './lib/read/apis.js';
import { executeReadApi } from './lib/read/request.js';
import { createStagePlan } from './lib/common/stages.js';
import { counterValue, rows, thresholdsLine, timestamp } from './lib/common/summary.js';
import { loadTargets, targetProblems } from './lib/read/targets.js';
import { requireJwtSecret } from './lib/common/token.js';

const MODE = (__ENV.MODE || 'mixed').toLowerCase();
const BASE_URL = trimUrl(__ENV.BASE_URL, 'http://localhost:8080');
const MANAGEMENT_URL = trimUrl(__ENV.MANAGEMENT_URL, 'http://localhost:8081');
const WARMUP_ONLY = MODE === 'mixed' && __ENV.WARMUP_ONLY === '1';
const MAX_VUS = parseInt(__ENV.MAX_VUS || '300', 10);
const SUMMARY_DIR = (__ENV.SUMMARY_DIR || 'loadtest/results/raw').replace(/\/+$/, '');
const { pick: PICK, bigTeamRatio: BIG_TEAM_RATIO, heavyCommentRatio: HEAVY_COMMENT_RATIO } = readPickOptions();

// ---------------------------------------------------------------------------
// 입력 데이터와 요청 유형(lib/read/targets.js, lib/read/apis.js). open()은 이 파일 기준 경로로 읽는다.
// ---------------------------------------------------------------------------
const TARGETS_PATH = __ENV.TARGETS || './data/targets.json';
const COMMENT_FEEDS_PATH = __ENV.COMMENT_FEEDS || './data/comment-feeds.json';
const targets = loadTargets({ targetsPath: TARGETS_PATH, commentFeedsPath: COMMENT_FEEDS_PATH, pick: PICK, readFile: (p) => open(p) });
const { bigTeams, normalTeams, heavyFeeds, deepCursors, members } = targets;
const picker = createPicker({ pickMode: PICK, bigTeamRatio: BIG_TEAM_RATIO, targets });
const readApis = createReadApis({ baseUrl: BASE_URL, pickMode: PICK, heavyCommentRatio: HEAVY_COMMENT_RATIO, picker, targets });
const { APIS, API_NAMES } = readApis;

// ---------------------------------------------------------------------------
// 시나리오
// ---------------------------------------------------------------------------
const RAMP_RATES = parseIntList(__ENV.RAMP_RATES || '25,50,100,200,400');
const STAGE_SECONDS = parseDuration(__ENV.STAGE_DURATION || '2m');
const TRANSITION_SECONDS = parseDuration(__ENV.TRANSITION || '10s');
const rampPlan = createStagePlan({ rates: RAMP_RATES, stageSeconds: STAGE_SECONDS, transitionSeconds: TRANSITION_SECONDS, prefix: 'r' });
const stageLabel = rampPlan.label;

function buildScenarios() {
	if (MODE === 'mixed') {
		const warmup = __ENV.WARMUP || '1m';
		const warmupScenario = {
			executor: 'constant-arrival-rate',
			rate: parseInt(__ENV.WARMUP_RATE || '20', 10),
			timeUnit: '1s',
			duration: warmup,
			preAllocatedVUs: 20,
			maxVUs: MAX_VUS,
			gracefulStop: '0s',
		};
		if (WARMUP_ONLY) {
			return { warmup: warmupScenario };
		}
		return {
			// 웜업은 별도 시나리오라 threshold(scenario:measure)에 섞이지 않는다.
			warmup: warmupScenario,
			measure: {
				executor: 'constant-arrival-rate',
				startTime: warmup,
				rate: parseInt(__ENV.RATE || '100', 10),
				timeUnit: '1s',
				duration: __ENV.DURATION || '5m',
				preAllocatedVUs: 50,
				maxVUs: MAX_VUS,
			},
		};
	}
	if (MODE === 'ramp') {
		return {
			ramp: {
				executor: 'ramping-arrival-rate',
				startRate: RAMP_RATES[0],
				timeUnit: '1s',
				stages: rampPlan.executorStages(),
				preAllocatedVUs: 50,
				maxVUs: MAX_VUS,
			},
		};
	}
	if (MODE === 'solo') {
		if (!APIS[__ENV.API]) {
			throw new Error(`MODE=solo에는 API=<${API_NAMES.join('|')}>가 필요하다. 받은 값: ${__ENV.API}`);
		}
		return {
			solo: {
				executor: 'constant-arrival-rate',
				rate: parseInt(__ENV.RATE || '20', 10),
				timeUnit: '1s',
				duration: __ENV.DURATION || '1m',
				preAllocatedVUs: 50,
				maxVUs: MAX_VUS,
			},
		};
	}
	throw new Error(`알 수 없는 MODE: ${MODE} (mixed | ramp | solo)`);
}

function buildThresholds() {
	const th = {};
	if (WARMUP_ONLY) {
		// 판정하지 않는다. 요약 표에 API별 웜업 지연이 나오도록 항상 통과하는 조건으로 하위 지표만 만든다.
		for (const api of API_NAMES) {
			th[`http_req_duration{scenario:warmup,api:${api}}`] = ['max>=0'];
			th[`http_req_failed{scenario:warmup,api:${api}}`] = ['rate>=0'];
			th[`checks{scenario:warmup,api:${api}}`] = ['rate>=0'];
		}
		return th;
	}
	if (MODE === 'mixed') {
		for (const api of API_NAMES) {
			th[`http_req_duration{scenario:measure,api:${api}}`] = ['p(95)<300'];
			th[`http_req_failed{scenario:measure,api:${api}}`] = ['rate<0.01'];
			th[`checks{scenario:measure,api:${api}}`] = ['rate>0.99'];
		}
		th['dropped_iterations{scenario:measure}'] = ['count==0'];
	} else if (MODE === 'ramp') {
		// 판정용이 아니라 단계별 P95·실패율을 요약에 남기려고 건다(높은 단계에서 실패하는 것이 정상일 수 있다).
		for (const rate of RAMP_RATES) {
			th[`http_req_duration{stage:${stageLabel(rate)}}`] = ['p(95)<300'];
			th[`http_req_failed{stage:${stageLabel(rate)}}`] = ['rate<0.01'];
			th[`checks{stage:${stageLabel(rate)}}`] = ['rate>0.99'];
		}
		for (const api of API_NAMES) {
			th[`http_req_duration{api:${api}}`] = ['p(95)<300'];
			th[`http_req_failed{api:${api}}`] = ['rate<0.01'];
			th[`checks{api:${api}}`] = ['rate>0.99'];
		}
		th['dropped_iterations'] = ['count==0'];
	} else {
		const api = __ENV.API;
		th[`http_req_duration{scenario:solo,api:${api}}`] = ['p(95)<300'];
		th[`http_req_failed{scenario:solo,api:${api}}`] = ['rate<0.01'];
		th[`checks{scenario:solo,api:${api}}`] = ['rate>0.99'];
		th['dropped_iterations{scenario:solo}'] = ['count==0'];
	}
	return th;
}

export const options = {
	scenarios: buildScenarios(),
	thresholds: buildThresholds(),
	summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
	setupTimeout: '2m',
	discardResponseBodies: false,
	insecureSkipTLSVerify: false,
};

// 이번 실행에서 요청을 만들 API 목록(solo는 그 API 하나, mixed·ramp는 비중이 0보다 큰 API)
function activeApis() {
	return MODE === 'solo' ? [__ENV.API] : API_NAMES.filter((n) => APIS[n].weight > 0);
}

export function setup() {
	requireJwtSecret();
	const problems = targetProblems({
		apis: activeApis(), pick: PICK, bigTeamRatio: BIG_TEAM_RATIO, heavyCommentRatio: HEAVY_COMMENT_RATIO, targets,
	});
	if (problems.length > 0) {
		throw new Error(`요청 대상이 비어 있다(TARGETS=${TARGETS_PATH}, PICK=${PICK}):\n  - ${problems.join('\n  - ')}`);
	}
	const health = http.get(`${MANAGEMENT_URL}/actuator/health`, { tags: { api: 'setup' } });
	if (health.status !== 200) {
		throw new Error(`앱이 응답하지 않는다: ${MANAGEMENT_URL}/actuator/health status=${health.status}`);
	}
	return {
		startedAt: new Date().toISOString(),
		startedAtMs: Date.now(),
	};
}

// ---------------------------------------------------------------------------
// 요청 (lib/read/request.js). ramp는 stage 태그를 더한다.
// ---------------------------------------------------------------------------
function pickApi() {
	if (MODE === 'solo') {
		return __ENV.API;
	}
	return readApis.pickWeighted();
}

const extraTags = MODE === 'ramp' ? () => ({ stage: rampPlan.current() }) : () => ({});

export default function () {
	executeReadApi(pickApi(), readApis, PICK, extraTags);
}

// ---------------------------------------------------------------------------
// 요약: loadtest/results/raw/<RUN_ID>-<mode>[-api]-k6-summary.json 으로 저장하고, API별 표를 stdout에 출력한다.
// ---------------------------------------------------------------------------
export function handleSummary(data) {
	const runId = __ENV.RUN_ID || timestamp();
	const suffix = MODE === 'solo' ? `${MODE}-${__ENV.API}` : (WARMUP_ONLY ? 'prewarm' : MODE);
	const file = `${SUMMARY_DIR}/${runId}-${suffix}-k6-summary.json`;
	const setupData = data.setup_data || {};
	const m = data.metrics;
	const meta = {
		mode: MODE,
		api: __ENV.API || null,
		baseUrl: BASE_URL,
		managementUrl: MANAGEMENT_URL,
		warmupOnly: WARMUP_ONLY,
		scenarios: options.scenarios,
		setupFinishedAt: setupData.startedAt || null,
		setupFinishedAtMs: setupData.startedAtMs || null,
		// 토큰은 VU가 첫 요청 때 서명한다. tokensSigned는 VU마다 따로 센 합이라 회원 수보다 클 수 있다
		tokenSigning: 'per-vu-lazy',
		tokensSigned: counterValue(m, 'tokens_signed'),
		weights: Object.fromEntries(API_NAMES.map((n) => [n, APIS[n].weight])),
		pick: PICK,
		bigTeamRatio: BIG_TEAM_RATIO,
		heavyCommentRatio: HEAVY_COMMENT_RATIO,
		maxPickAttempts: PICK === 'member' ? MAX_PICK_ATTEMPTS : null,
		pickFailures: counterValue(m, 'pick_failures'),
		targets: {
			path: TARGETS_PATH,
			bigTeams: bigTeams.length,
			normalTeams: normalTeams.length,
			members: PICK === 'member' ? members.length : null,
			commentHeavyFeeds: heavyFeeds.length,
			deepCursors: deepCursors.length,
		},
		rampSchedule: MODE === 'ramp' ? rampPlan.schedule() : null,
	};
	const out = { meta, state: data.state, metrics: data.metrics };

	const dropped = counterValue(m, 'dropped_iterations');
	let text = `\n[${WARMUP_ONLY ? 'prewarm' : MODE}${__ENV.API ? ` ${__ENV.API}` : ''}] summary -> ${file}\n`;
	if (MODE === 'mixed') {
		text += rows(m, API_NAMES, (api) => [`api:${api}`, `scenario:${WARMUP_ONLY ? 'warmup' : 'measure'}`]);
	} else if (MODE === 'ramp') {
		text += `${rows(m, RAMP_RATES.map(stageLabel), (s) => [`stage:${s}`])}\n\n`;
		text += rows(m, API_NAMES, (api) => [`api:${api}`]);
	} else {
		text += rows(m, [__ENV.API], (api) => [`api:${api}`, 'scenario:solo']);
	}
	text += `\ndropped_iterations: ${dropped}\n`;
	text += `pick: ${PICK}, bigTeamRatio: ${BIG_TEAM_RATIO}, heavyCommentRatio: ${HEAVY_COMMENT_RATIO}, pick_failures: ${meta.pickFailures}\n`;
	text += thresholdsLine(m);

	const files = {
		stdout: text,
		[file]: JSON.stringify(out, null, 2),
	};
	// ramp: 단계 구간의 절대 시각. 시작 기준은 setup() 끝 시각(시나리오 시작과 거의 같다).
	// scripts/run-measure.sh가 이 파일로 Hikari CSV를 단계별로 나눠 최대값을 낸다.
	if (MODE === 'ramp' && setupData.startedAtMs) {
		files[`${SUMMARY_DIR}/${runId}-${suffix}-stages.csv`] = rampPlan.scheduleCsv(setupData.startedAtMs);
	}
	return files;
}
