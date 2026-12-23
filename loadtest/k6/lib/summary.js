// handleSummary 공용 유틸: 지표 찾기, 표 출력, 실행 시각 (#250에서 read-api-baseline.js에서 옮김)

export function pad(v, n) {
	return String(v).padEnd(n);
}

export function fmt(v) {
	return v === undefined || v === null ? '-' : Number(v).toFixed(1);
}

// base{...} 지표 중 mustInclude 문자열을 모두 포함하는 첫 키(read-api-baseline.js가 쓰는 방식. 부분 문자열 비교)
export function findMetric(metrics, base, mustInclude) {
	for (const key of Object.keys(metrics)) {
		if (!key.startsWith(`${base}{`)) {
			continue;
		}
		if (mustInclude.every((part) => key.includes(part))) {
			return metrics[key];
		}
	}
	return null;
}

// base{...} 지표 중 태그 집합이 tags와 정확히 같은 키. 태그 순서는 보지 않는다.
// 같은 태그로 시작하는 더 좁은 하위 지표(예: stage가 더 붙은 것)와 섞이지 않게 할 때 쓴다.
export function findMetricByTags(metrics, base, tags) {
	const want = [...tags].sort().join(',');
	for (const key of Object.keys(metrics)) {
		if (!key.startsWith(`${base}{`) || !key.endsWith('}')) {
			continue;
		}
		const got = key.slice(base.length + 1, -1).split(',').sort().join(',');
		if (got === want) {
			return metrics[key];
		}
	}
	return null;
}

// count·avg·p95·p99·max·실패율·check 표. finder 기본값은 findMetric(read-api-baseline.js와 같은 출력)
export function rows(metrics, labels, filtersFor, finder = findMetric) {
	const lines = [];
	lines.push(`${pad('key', 18)}${pad('count', 9)}${pad('avg', 9)}${pad('p95', 9)}${pad('p99', 9)}${pad('max', 9)}${pad('fail%', 8)}checks%`);
	for (const label of labels) {
		const f = filtersFor(label);
		const d = finder(metrics, 'http_req_duration', f);
		const fail = finder(metrics, 'http_req_failed', f);
		const chk = finder(metrics, 'checks', f);
		if (!d) {
			continue;
		}
		const v = d.values;
		lines.push(`${pad(label, 18)}${pad(v.count, 9)}${pad(fmt(v.avg), 9)}${pad(fmt(v['p(95)']), 9)}${pad(fmt(v['p(99)']), 9)}`
			+ `${pad(fmt(v.max), 9)}${pad(fail ? fmt(fail.values.rate * 100) : '-', 8)}${chk ? fmt(chk.values.rate * 100) : '-'}`);
	}
	return lines.join('\n');
}

// 요약 파일 이름용 실행 시각(KST yyyyMMdd-HHmmss). RUN_ID env가 없을 때 쓴다
export function timestamp() {
	const d = new Date(Date.now() + (9 * 3600 * 1000)); // KST
	return d.toISOString().replace(/[-:]/g, '').replace('T', '-').slice(0, 15);
}

// 'thresholds: all passed' 또는 실패한 지표 목록 줄
export function thresholdsLine(metrics) {
	const failed = Object.entries(metrics).filter(([, v]) => v.thresholds && Object.values(v.thresholds).some((t) => !t.ok)).map(([k]) => k);
	return failed.length === 0 ? 'thresholds: all passed\n' : `thresholds failed:\n  ${failed.join('\n  ')}\n`;
}

export function counterValue(metrics, name) {
	return metrics[name] ? metrics[name].values.count : 0;
}
