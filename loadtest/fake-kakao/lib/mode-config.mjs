// 모드 목록, 제어 요청 body 검증, 현재 설정 보관.
// 설정 객체는 바꿀 때마다 새로 만들어 통째로 교체한다(부분 수정하지 않는다).

export const MODES = ['ok', 'delay', 'status', 'hang', 'refuse'];
export const MAX_DELAY_MS = 600000;

// 현재 설정을 가진 객체. 시작은 ok
export function createConfigStore() {
	let current = { mode: 'ok', delayMs: null, status: null };
	return {
		get current() {
			return current;
		},
		set(next) {
			current = next;
		},
	};
}

// 제어 요청 body → { config } 또는 { error }
export function validate(body) {
	if (body === null || typeof body !== 'object' || Array.isArray(body)) return { error: 'body must be a JSON object' };
	const { mode } = body;
	if (!MODES.includes(mode)) return { error: `mode must be one of ${MODES.join('|')}` };
	if (mode === 'delay') {
		const d = body.delayMs;
		if (!Number.isInteger(d) || d < 0 || d > MAX_DELAY_MS) return { error: `delayMs must be an integer 0..${MAX_DELAY_MS}` };
		return { config: { mode, delayMs: d, status: null } };
	}
	if (mode === 'status') {
		const st = body.status === undefined ? 500 : body.status;
		if (!Number.isInteger(st) || st < 200 || st > 599) return { error: 'status must be an integer 200..599' };
		return { config: { mode, delayMs: null, status: st } };
	}
	return { config: { mode, delayMs: null, status: null } };
}
