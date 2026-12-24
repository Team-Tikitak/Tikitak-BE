// place-search-isolation.js의 판정용 하위 지표(threshold)와 요약 (#250)
//
// threshold는 판정용이 아니라 handleSummary에 단계별 하위 지표가 나오게 하려고 건다. 모두 항상 통과하는 조건이라
// k6 종료 코드로 측정이 끊기지 않는다. 판정은 아래 judgeStages()가 요약에서 한다(계약 "측정 설계").
//   고정 부하 API 중 하나라도 p95 > 300ms 또는 실패율 >= 1%면 그 단계 불합격.
//   실패율에는 대상 선택 실패(pick_failures: 요청을 보내지 못한 것)를 넣는다. HTTP 실패만 세면 보내지 못한 요청이 빠진다.
//   기준을 넘은 API가 없어도 표본(HTTP 요청 + 선택 실패)이 0인 API가 하나라도 있으면 NO_DATA다(8종을 모두 확인한 게 아니다).
//   fixed의 dropped_iterations는 태그에 단계가 없어 요약에는 전체 수만 있다. 단계별 수는 run-place-isolation-measure.sh가
//   k6 원시 CSV(-k6-metrics.csv.gz)와 -stages.csv로 -dropped-by-stage.csv를 만든다.
import { PLACE_OUTCOMES } from './response.js';
import { counterValue, findMetricByTags, fmt, pad, rows } from '../common/summary.js';

export const P95_LIMIT_MS = 300;
export const FAIL_RATE_LIMIT = 0.01;

// apiNames: 고정 부하 API 이름, stageLabels: 유지 단계 태그 목록(계획이 없으면 []), placeOn: place 시나리오가 있는지
export function buildPlaceThresholds({ apiNames, stageLabels, placeOn }) {
	const th = {};
	const fixedScopes = [[], ...stageLabels.map((s) => [`stage:${s}`])];
	for (const scope of fixedScopes) {
		for (const api of apiNames) {
			const tags = ['scenario:fixed', ...scope, `api:${api}`].join(',');
			th[`http_req_duration{${tags}}`] = ['max>=0'];
			th[`http_req_failed{${tags}}`] = ['rate>=0'];
			th[`checks{${tags}}`] = ['rate>=0'];
			if (scope.length > 0) {
				th[`pick_failures{${[...scope, `api:${api}`].join(',')}}`] = ['count>=0'];
			}
		}
	}
	th['dropped_iterations{scenario:fixed}'] = ['count>=0'];
	if (placeOn) {
		th['http_req_duration{scenario:place}'] = ['max>=0'];
		th['http_req_failed{scenario:place}'] = ['rate>=0'];
		th['dropped_iterations{scenario:place}'] = ['count>=0'];
		for (const s of stageLabels) {
			th[`http_req_duration{scenario:place,stage:${s}}`] = ['max>=0'];
			th[`http_req_failed{scenario:place,stage:${s}}`] = ['rate>=0'];
			for (const o of PLACE_OUTCOMES) {
				th[`place_outcomes{stage:${s},outcome:${o}}`] = ['count>=0'];
				th[`place_duration{stage:${s},outcome:${o}}`] = ['max>=0'];
			}
		}
	}
	return th;
}

// 단계별 판정. rateOf(stage) → 그 단계 장소 검색 RPS
// 반환: { stages: [{ stage, placeRate, verdict: PASS|FAIL|NO_DATA, reasons, missing, apis: { api: { count, pickFailures, p95, failRate } } }], firstFail }
export function judgeStages(metrics, apiNames, stageLabels, rateOf) {
	const stages = [];
	let firstFail = null;
	for (const s of stageLabels) {
		const apis = {};
		const reasons = [];
		const missing = [];
		for (const api of apiNames) {
			const tags = ['scenario:fixed', `stage:${s}`, `api:${api}`];
			const d = findMetricByTags(metrics, 'http_req_duration', tags);
			const f = findMetricByTags(metrics, 'http_req_failed', tags);
			const pf = findMetricByTags(metrics, 'pick_failures', [`stage:${s}`, `api:${api}`]);
			const count = d ? d.values.count : 0;
			const pickFailures = pf ? pf.values.count : 0;
			const attempts = count + pickFailures;
			const p95 = d && count > 0 ? d.values['p(95)'] : null;
			const httpFails = f && count > 0 ? f.values.rate * count : 0;
			const failRate = attempts > 0 ? (httpFails + pickFailures) / attempts : null;
			apis[api] = { count, pickFailures, p95, failRate };
			if (attempts === 0) {
				missing.push(api);
				continue;
			}
			if (p95 !== null && p95 > P95_LIMIT_MS) {
				reasons.push(`${api} p95 ${fmt(p95)}ms > ${P95_LIMIT_MS}`);
			}
			if (failRate >= FAIL_RATE_LIMIT) {
				reasons.push(`${api} fail ${fmt(failRate * 100)}% >= ${FAIL_RATE_LIMIT * 100}`
					+ (pickFailures > 0 ? ` (대상 선택 실패 ${pickFailures})` : ''));
			}
		}
		let verdict = 'PASS';
		if (reasons.length > 0) {
			verdict = 'FAIL';
		} else if (missing.length > 0) {
			verdict = 'NO_DATA';
			reasons.push(`표본 없음: ${missing.join(', ')}`);
		}
		if (verdict === 'FAIL' && firstFail === null) {
			firstFail = { stage: s, placeRate: rateOf(s) };
		}
		stages.push({ stage: s, placeRate: rateOf(s), verdict, reasons, missing, apis });
	}
	return { criteria: { p95LimitMs: P95_LIMIT_MS, failRateLimit: FAIL_RATE_LIMIT, droppedPerStage: 'see -dropped-by-stage.csv' }, stages, firstFail };
}

// 장소 검색 단계별 표: 요청 수, 응답 시간 분포, 실패율, outcome별 수
function placeTable(metrics, stageLabels) {
	const lines = [];
	lines.push(`${pad('stage', 10)}${pad('count', 8)}${pad('avg', 9)}${pad('med', 9)}${pad('p95', 9)}${pad('p99', 9)}${pad('max', 9)}${pad('fail%', 8)}outcomes`);
	for (const s of stageLabels) {
		const d = findMetricByTags(metrics, 'http_req_duration', ['scenario:place', `stage:${s}`]);
		const f = findMetricByTags(metrics, 'http_req_failed', ['scenario:place', `stage:${s}`]);
		const outcomes = PLACE_OUTCOMES.map((o) => {
			const c = findMetricByTags(metrics, 'place_outcomes', [`stage:${s}`, `outcome:${o}`]);
			return [o, c ? c.values.count : 0];
		}).filter(([, n]) => n > 0).map(([o, n]) => `${o}=${n}`).join(' ');
		const v = d ? d.values : {};
		lines.push(`${pad(s, 10)}${pad(v.count || 0, 8)}${pad(fmt(v.avg), 9)}${pad(fmt(v.med), 9)}${pad(fmt(v['p(95)']), 9)}${pad(fmt(v['p(99)']), 9)}`
			+ `${pad(fmt(v.max), 9)}${pad(f ? fmt(f.values.rate * 100) : '-', 8)}${outcomes || '-'}`);
	}
	return lines.join('\n');
}

// outcome별 응답 시간(같은 PLACE001이라도 즉시 실패와 5초 타임아웃을 나눠 보려고)
function placeDurationByOutcome(metrics, stageLabels) {
	const lines = [];
	lines.push(`${pad('stage', 10)}${pad('outcome', 15)}${pad('count', 8)}${pad('med', 9)}${pad('p95', 9)}max`);
	for (const s of stageLabels) {
		for (const o of PLACE_OUTCOMES) {
			const d = findMetricByTags(metrics, 'place_duration', [`stage:${s}`, `outcome:${o}`]);
			if (!d || !d.values.count) {
				continue;
			}
			const v = d.values;
			lines.push(`${pad(s, 10)}${pad(o, 15)}${pad(v.count, 8)}${pad(fmt(v.med), 9)}${pad(fmt(v['p(95)']), 9)}${fmt(v.max)}`);
		}
	}
	return lines.join('\n');
}

// stdout 요약
export function placeSummaryText({ metrics, file, condition, fixedRate, placeOn, apiNames, stageLabels, rateOf, judgement }) {
	let text = `\n[place ${condition}] summary -> ${file}\n`;
	text += `fixed: mixed 비중 ${fixedRate} RPS, place: ${placeOn ? stageLabels.map(rateOf).join(' -> ') + ' RPS' : 'off'}\n`;
	for (const s of stageLabels) {
		text += `\n== fixed @ ${s} (장소 검색 ${rateOf(s)} RPS${placeOn ? '' : ', place off'}) ==\n`;
		text += rows(metrics, apiNames, (api) => ['scenario:fixed', `stage:${s}`, `api:${api}`], findMetricByTags);
		text += '\n';
	}
	text += '\n== fixed 전체 ==\n';
	text += rows(metrics, apiNames, (api) => ['scenario:fixed', `api:${api}`], findMetricByTags);
	text += '\n';
	if (stageLabels.length > 0) {
		text += `\n== 판정 (고정 부하 API 중 하나라도 p95 > ${P95_LIMIT_MS}ms 또는 실패율 >= ${FAIL_RATE_LIMIT * 100}%면 FAIL. 단계별 dropped는 -dropped-by-stage.csv) ==\n`;
		for (const st of judgement.stages) {
			text += `${pad(st.stage, 10)}${pad(st.verdict, 9)}${st.reasons.join('; ')}\n`;
		}
		text += judgement.firstFail
			? `처음 불합격: ${judgement.firstFail.stage} (장소 검색 ${judgement.firstFail.placeRate} RPS)\n`
			: '처음 불합격: 없음\n';
	}
	if (placeOn) {
		text += '\n== 장소 검색 단계별 ==\n';
		text += placeTable(metrics, stageLabels);
		text += '\n\n== 장소 검색 outcome별 응답 시간 ==\n';
		text += placeDurationByOutcome(metrics, stageLabels);
		text += '\n';
	}
	text += `\ndropped_iterations: fixed ${counterValue(metrics, 'dropped_iterations{scenario:fixed}')}, place ${placeOn ? counterValue(metrics, 'dropped_iterations{scenario:place}') : '-'}`
		+ ` (전체 ${counterValue(metrics, 'dropped_iterations')})\n`;
	return text;
}
