// 장소 검색(카카오) 지연·실패가 다른 조회 API에 주는 영향 측정 (#250)
//
// 두 시나리오를 동시에 돌린다(계약 "측정 설계").
//   fixed  read-api-baseline.js mixed와 같은 8종·비중을 FIXED_RATE RPS로 고정(constant-arrival-rate), 전 구간
//   place  장소 검색만 PLACE_RATES 단계로 올린다(ramping-arrival-rate). 단계 STAGE_DURATION 유지, 단계 사이 TRANSITION 선형 전환
// 두 시나리오의 요청 모두에 장소 검색 단계 태그(stage: p001, p002, ..., 전환 구간은 transition)를 붙여 단계별로 판정한다.
// threshold는 모두 항상 통과하는 조건이라 k6 종료 코드로 측정이 끊기지 않는다. 판정은 요약(lib/place/summary.js)으로 한다.
//
// 보통은 scripts/run-place-isolation-measure.sh <조건>이 run-measure.sh를 거쳐 실행한다(README 13).
// 직접 실행(저장소 루트에서. 가짜 카카오 서버와 앱이 떠 있어야 한다):
//   JWT_SECRET=... FIXED_RATE=30 CONDITION=C1 k6 run loadtest/k6/place-search-isolation.js
//
// env
//   JWT_SECRET      (필수) 앱과 같은 HS256 키
//   FIXED_RATE      (필수) fixed RPS. 이 PC에서 잰 상한의 60%(계약 결정 5). 기본값을 두지 않는다
//   CONDITION       요약 파일 이름에 쓰는 조건 이름(기본 manual). 래퍼가 C0·C1·D100 등을 넘긴다
//   PLACE_RATES     place 단계 RPS 목록(기본 1,2,5,10,20,40). 빈 값이면 단계 계획이 없다: place 없음, fixed는 FIXED_DURATION
//   PLACE_OFF       1이면 place 시나리오를 만들지 않는다(C0). 단계 계획은 그대로라 fixed 길이와 stage 태그가 C1 이후와 같다
//   STAGE_DURATION  단계 유지 시간(기본 2m), TRANSITION 단계 사이 전환 시간(기본 10s)
//   FIXED_DURATION  단계 계획이 없을 때만 쓰는 fixed 시간(기본 5m). 계획이 있으면 fixed 길이 = place 전체 길이
//   MAX_VUS_FIXED   fixed maxVUs(기본 300), MAX_VUS_PLACE place maxVUs(기본 400. 40 RPS × 5초 대기 ≈ 200 VU의 2배)
//   BASE_URL, MANAGEMENT_URL, RUN_ID, SUMMARY_DIR, TARGETS, COMMENT_FEEDS, PICK, BIG_TEAM_RATIO, HEAVY_COMMENT_RATIO
//                   read-api-baseline.js와 같다
//   LOG_ERRORS      fixed 요청은 read-api-baseline.js와 같다(0이면 끈다). place 요청은 1일 때만 200이 아닌 응답을 로그로 남긴다
//
// 결과: <SUMMARY_DIR>/<RUN_ID>-place-<CONDITION>-k6-summary.json (meta, judgement, state, metrics)과 -stages.csv(단계 구간 절대 시각)

import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { parseDuration, parseIntList, parsePositiveInt, trimUrl } from './lib/common/env.js';
import { createPicker, readPickOptions } from './lib/read/picker.js';
import { buildPlaceSearchRequest, PLACE_POINTS, PLACE_QUERIES, PLACE_RADII } from './lib/place/search.js';
import { classifyPlaceResponse } from './lib/place/response.js';
import { buildPlaceThresholds, judgeStages, placeSummaryText } from './lib/place/summary.js';
import { createReadApis } from './lib/read/apis.js';
import { executeReadApi } from './lib/read/request.js';
import { createStagePlan } from './lib/common/stages.js';
import { counterValue, thresholdsLine, timestamp } from './lib/common/summary.js';
import { loadTargets, targetProblems } from './lib/read/targets.js';
import { requireJwtSecret, tokenFor } from './lib/common/token.js';

const BASE_URL = trimUrl(__ENV.BASE_URL, 'http://localhost:8080');
const MANAGEMENT_URL = trimUrl(__ENV.MANAGEMENT_URL, 'http://localhost:8081');
const SUMMARY_DIR = trimUrl(__ENV.SUMMARY_DIR, 'loadtest/results/raw');
const CONDITION = __ENV.CONDITION || 'manual';
const FIXED_RATE = parsePositiveInt('FIXED_RATE');
const MAX_VUS_FIXED = parsePositiveInt('MAX_VUS_FIXED', 300);
const MAX_VUS_PLACE = parsePositiveInt('MAX_VUS_PLACE', 400);
const { pick: PICK, bigTeamRatio: BIG_TEAM_RATIO, heavyCommentRatio: HEAVY_COMMENT_RATIO } = readPickOptions();

// ---------------------------------------------------------------------------
// 단계 계획
// ---------------------------------------------------------------------------
const PLACE_RATES_RAW = __ENV.PLACE_RATES === undefined ? '1,2,5,10,20,40' : __ENV.PLACE_RATES.trim();
// parseIntList는 "1.5"를 1로 바꾸므로 원문 항목이 양의 정수 형식인지 먼저 본다
if (PLACE_RATES_RAW !== '' && !PLACE_RATES_RAW.split(',').every((v) => /^[1-9][0-9]*$/.test(v.trim()))) {
	throw new Error(`PLACE_RATES는 양의 정수 목록이어야 한다. 받은 값: ${__ENV.PLACE_RATES}`);
}
const PLACE_RATES = PLACE_RATES_RAW === '' ? [] : parseIntList(PLACE_RATES_RAW);
if (PLACE_RATES.some((r) => !Number.isInteger(r) || r < 1)) {
	throw new Error(`PLACE_RATES는 양의 정수 목록이어야 한다. 받은 값: ${__ENV.PLACE_RATES}`);
}
const plan = PLACE_RATES.length === 0 ? null : createStagePlan({
	rates: PLACE_RATES,
	stageSeconds: parseDuration(__ENV.STAGE_DURATION || '2m'),
	transitionSeconds: parseDuration(__ENV.TRANSITION || '10s'),
	prefix: 'p',
});
const PLACE_ON = plan !== null && __ENV.PLACE_OFF !== '1';
const STAGE_LABELS = plan ? plan.labels() : [];
const rateOf = (stage) => PLACE_RATES[STAGE_LABELS.indexOf(stage)];

// ---------------------------------------------------------------------------
// 입력 데이터와 요청 유형 (read-api-baseline.js와 같은 lib)
// ---------------------------------------------------------------------------
const TARGETS_PATH = __ENV.TARGETS || './data/targets.json';
const COMMENT_FEEDS_PATH = __ENV.COMMENT_FEEDS || './data/comment-feeds.json';
const targets = loadTargets({ targetsPath: TARGETS_PATH, commentFeedsPath: COMMENT_FEEDS_PATH, pick: PICK, readFile: (p) => open(p) });
const picker = createPicker({ pickMode: PICK, bigTeamRatio: BIG_TEAM_RATIO, targets });
const readApis = createReadApis({ baseUrl: BASE_URL, pickMode: PICK, heavyCommentRatio: HEAVY_COMMENT_RATIO, picker, targets });
const { APIS, API_NAMES } = readApis;

// 장소 검색 응답 분포(태그: stage, outcome, status, code)와 outcome별 응답 시간
const placeOutcomes = new Counter('place_outcomes');
const placeDuration = new Trend('place_duration', true);

// ---------------------------------------------------------------------------
// 시나리오
// ---------------------------------------------------------------------------
function buildScenarios() {
	const scenarios = {
		fixed: {
			executor: 'constant-arrival-rate',
			exec: 'fixedLoad',
			rate: FIXED_RATE,
			timeUnit: '1s',
			duration: plan ? `${plan.totalSeconds}s` : (__ENV.FIXED_DURATION || '5m'),
			preAllocatedVUs: Math.min(50, MAX_VUS_FIXED),
			maxVUs: MAX_VUS_FIXED,
		},
	};
	if (PLACE_ON) {
		scenarios.place = {
			executor: 'ramping-arrival-rate',
			exec: 'placeSearch',
			startRate: PLACE_RATES[0],
			timeUnit: '1s',
			stages: plan.executorStages(),
			preAllocatedVUs: Math.min(50, MAX_VUS_PLACE),
			maxVUs: MAX_VUS_PLACE,
		};
	}
	return scenarios;
}

export const options = {
	scenarios: buildScenarios(),
	thresholds: buildPlaceThresholds({ apiNames: API_NAMES, stageLabels: STAGE_LABELS, placeOn: PLACE_ON }),
	summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
	setupTimeout: '2m',
	discardResponseBodies: false,
	insecureSkipTLSVerify: false,
};

export function setup() {
	requireJwtSecret();
	// 장소 검색도 팀을 골라 회원을 정하므로 팀을 고르는 API가 있는 것으로 검사한다(fixed가 이미 그렇다)
	const problems = targetProblems({
		apis: API_NAMES.filter((n) => APIS[n].weight > 0), pick: PICK, bigTeamRatio: BIG_TEAM_RATIO, heavyCommentRatio: HEAVY_COMMENT_RATIO, targets,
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
// 요청
// ---------------------------------------------------------------------------
const stageTags = plan ? () => ({ stage: plan.current() }) : () => ({});

export function fixedLoad() {
	executeReadApi(readApis.pickWeighted(), readApis, PICK, stageTags);
}

export function placeSearch() {
	const stage = plan.current();
	const { memberId } = picker.pickTarget(null);
	const r = buildPlaceSearchRequest(BASE_URL);
	const tags = { api: 'place_search', name: r.name, stage };
	const res = http.get(r.url, {
		headers: { Authorization: `Bearer ${tokenFor(memberId)}` },
		tags,
	});
	const c = classifyPlaceResponse(res);
	placeOutcomes.add(1, { stage, outcome: c.outcome, status: String(c.status), code: c.code || '-' });
	placeDuration.add(res.timings.duration, { stage, outcome: c.outcome });
	check(res, { 'place ok': () => c.outcome === 'ok' }, tags);
	if (c.outcome !== 'ok' && __ENV.LOG_ERRORS === '1') {
		console.warn(`place_search ${c.status} ${c.code || '-'} ${Math.round(res.timings.duration)}ms ${r.url}`);
	}
}

// ---------------------------------------------------------------------------
// 요약
// ---------------------------------------------------------------------------
export function handleSummary(data) {
	const runId = __ENV.RUN_ID || timestamp();
	const prefix = `${SUMMARY_DIR}/${runId}-place-${CONDITION}`;
	const file = `${prefix}-k6-summary.json`;
	const setupData = data.setup_data || {};
	const m = data.metrics;
	const judgement = judgeStages(m, API_NAMES, STAGE_LABELS, rateOf);
	const meta = {
		script: 'place-search-isolation',
		condition: CONDITION,
		baseUrl: BASE_URL,
		managementUrl: MANAGEMENT_URL,
		fixedRate: FIXED_RATE,
		placeOn: PLACE_ON,
		placeRates: PLACE_RATES,
		scenarios: options.scenarios,
		stageSchedule: plan ? plan.schedule() : null,
		setupFinishedAt: setupData.startedAt || null,
		setupFinishedAtMs: setupData.startedAtMs || null,
		weights: Object.fromEntries(API_NAMES.map((n) => [n, APIS[n].weight])),
		placeRequest: { queries: PLACE_QUERIES, points: PLACE_POINTS, radii: PLACE_RADII },
		tokenSigning: 'per-vu-lazy',
		tokensSigned: counterValue(m, 'tokens_signed'),
		pick: PICK,
		bigTeamRatio: BIG_TEAM_RATIO,
		heavyCommentRatio: HEAVY_COMMENT_RATIO,
		pickFailures: counterValue(m, 'pick_failures'),
		targets: { path: TARGETS_PATH },
	};
	const out = { meta, judgement, state: data.state, metrics: data.metrics };

	let text = placeSummaryText({
		metrics: m, file, condition: CONDITION, fixedRate: FIXED_RATE, placeOn: PLACE_ON,
		apiNames: API_NAMES, stageLabels: STAGE_LABELS, rateOf, judgement,
	});
	text += `pick: ${PICK}, bigTeamRatio: ${BIG_TEAM_RATIO}, heavyCommentRatio: ${HEAVY_COMMENT_RATIO}, pick_failures: ${meta.pickFailures}\n`;
	text += thresholdsLine(m);

	const files = {
		stdout: text,
		[file]: JSON.stringify(out, null, 2),
	};
	// 단계 구간의 절대 시각. run-measure.sh(MODE=place)가 Hikari CSV를 단계별로 나누고, 래퍼가 단계별 dropped를 센다.
	if (plan && setupData.startedAtMs) {
		files[`${prefix}-stages.csv`] = plan.scheduleCsv(setupData.startedAtMs);
	}
	return files;
}
