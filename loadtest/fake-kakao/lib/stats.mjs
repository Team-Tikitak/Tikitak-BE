// 모드별 요청 통계와 진행 중 요청 추적. reset 때 진행 중 요청을 새 통계로 옮긴다(rebind).

import { MODES } from './mode-config.mjs';

function newStats() {
	const byMode = {};
	for (const m of MODES) {
		byMode[m] = { received: 0, completed: 0, inFlight: 0, clientAborted: 0, serverAborted: 0 };
	}
	return { startedAt: new Date().toISOString(), byMode, notFound: 0 };
}

export function createStats() {
	let current = newStats();
	const pending = new Set(); // 아직 끝나지 않은 keyword 요청(통계 reset 때 새 통계로 옮긴다)

	// 요청 하나를 받은 순간의 모드에 센다. 반환한 tracker로 끝을 알린다
	function begin(mode) {
		// serverAbort: refuse 전환으로 서버가 끊었는지(markServerAbort가 켠다). clientAborted와 구분한다
		const bucket = { stats: current.byMode[mode], serverAbort: false };
		bucket.stats.received++;
		bucket.stats.inFlight++;

		let settled = false;
		const settle = (kind) => {
			if (settled) return;
			settled = true;
			bucket.stats.inFlight--;
			bucket.stats[kind]++;
		};
		// reset 뒤에 끝나는 요청은 새 통계에 센다(inFlight가 음수가 되지 않게 새 통계로 옮긴다)
		bucket.rebind = () => {
			if (settled) return;
			bucket.stats.inFlight--;
			bucket.stats = current.byMode[mode];
			bucket.stats.inFlight++;
		};
		pending.add(bucket);

		return {
			// 응답을 끝까지 보냈다
			completed: () => settle('completed'),
			// 연결이 닫혔다. 응답을 끝까지 못 보냈으면 누가 끊었는지에 따라 센다
			closed: (writableFinished) => {
				pending.delete(bucket);
				if (!writableFinished) settle(bucket.serverAbort ? 'serverAborted' : 'clientAborted');
			},
		};
	}

	return {
		begin,
		notFound() {
			current.notFound++;
		},
		// 진행 중 요청을 모두 "서버가 끊음"으로 표시한다(refuse 전환 직전에 부른다)
		markServerAbort() {
			for (const b of pending) b.serverAbort = true;
		},
		reset() {
			current = newStats();
			for (const b of pending) b.rebind();
		},
		// GET /__stats 응답. extra(config, apiListening)를 통계 뒤에 붙인다
		view(extra) {
			return { ...current, ...extra };
		},
	};
}
