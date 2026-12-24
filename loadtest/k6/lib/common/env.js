// k6 env 값 파싱 유틸 (#250에서 read-api-baseline.js에서 옮김)
// 모듈 최상위에서 부르므로 init 단계에서 실행된다. 잘못된 값은 init에서 예외로 멈춘다.

// 주소 끝의 / 를 뗀다. 값이 없으면 fallback
export function trimUrl(value, fallback) {
	return (value || fallback).replace(/\/+$/, '');
}

// 0~1 사이 비율. 값이 없거나 빈 문자열이면 defaultValue
export function parseRatio(name, defaultValue) {
	const rawValue = __ENV[name];
	if (rawValue === undefined || rawValue === '') {
		return defaultValue;
	}
	const v = Number(rawValue);
	if (!Number.isFinite(v) || v < 0 || v > 1) {
		throw new Error(`${name}는 0~1 사이 숫자여야 한다. 받은 값: ${rawValue}`);
	}
	return v;
}

// 30s, 2m, 1m30s, 1h → 초
export function parseDuration(s) {
	const m = /^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?$/.exec(String(s).trim());
	if (!m || s === '') {
		throw new Error(`duration 형식이 아니다: ${s} (예: 30s, 2m, 1m30s)`);
	}
	return (parseInt(m[1] || '0', 10) * 3600) + (parseInt(m[2] || '0', 10) * 60) + parseInt(m[3] || '0', 10);
}

// "25,50,100" → [25, 50, 100] (검사하지 않는다. 호출하는 쪽이 필요하면 검사한다)
export function parseIntList(s) {
	return s.split(',').map((v) => parseInt(v.trim(), 10));
}

// 양의 정수 env. 없으면 defaultValue(undefined면 필수)
export function parsePositiveInt(name, defaultValue) {
	const rawValue = __ENV[name];
	if (rawValue === undefined || rawValue === '') {
		if (defaultValue === undefined) {
			throw new Error(`${name} env가 필요하다(양의 정수)`);
		}
		return defaultValue;
	}
	if (!/^\d+$/.test(rawValue.trim()) || parseInt(rawValue, 10) < 1) {
		throw new Error(`${name}는 양의 정수여야 한다. 받은 값: ${rawValue}`);
	}
	return parseInt(rawValue, 10);
}
