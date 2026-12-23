// 제어 포트: /__control(설정 조회·변경), /__stats(통계 조회·reset) 라우팅과 설정 전환 직렬화.

import http from 'node:http';
import { validate } from './mode-config.mjs';
import { pathnameOf, readBody, reply } from './http-util.mjs';

// configStore·stats·api: 진입점에서 만든 설정 보관 객체, 통계 객체, API 서버
export function createControlServer({ configStore, stats, api }) {
	const statsView = () => stats.view({ config: configStore.current, apiListening: api.listening });

	let applying = Promise.resolve();
	function applyConfig(next) {
		// 전환을 직렬화한다(닫는 중에 다시 여는 경합 방지)
		applying = applying.catch(() => {}).then(async () => {
			if (next.mode === 'refuse') {
				configStore.set(next);
				await api.close();
			} else {
				await api.open();
				configStore.set(next);
			}
			console.log(`[fake-kakao] ${new Date().toISOString()} mode=${JSON.stringify(configStore.current)}`);
		});
		return applying;
	}

	const server = http.createServer((req, res) => {
		const pathname = pathnameOf(req);
		if (pathname === '/__control' && req.method === 'GET') return reply(res, 200, configStore.current);
		if (pathname === '/__stats' && req.method === 'GET') return reply(res, 200, statsView());
		if (pathname === '/__stats/reset' && req.method === 'POST') {
			stats.reset();
			return reply(res, 200, statsView());
		}
		if (pathname === '/__control' && req.method === 'POST') {
			readBody(req, (err, raw) => {
				if (err) return reply(res, 400, { error: err.message });
				let parsed;
				try {
					parsed = JSON.parse(raw);
				} catch {
					return reply(res, 400, { error: 'body is not JSON' });
				}
				const next = validate(parsed);
				if (next.error) return reply(res, 400, { error: next.error });
				applyConfig(next.config)
					.then(() => reply(res, 200, configStore.current))
					.catch((e) => reply(res, 500, { error: `apply failed: ${e.message}`, config: configStore.current }));
			});
			return;
		}
		reply(res, 404, { error: 'unknown control path' });
	});

	return {
		listen(port, host) {
			return new Promise((resolve, reject) => {
				server.once('error', reject);
				server.listen(port, host, resolve);
			});
		},
		shutdown() {
			server.close();
			server.closeAllConnections();
		},
	};
}
