// 가짜 카카오 API 포트: 현재 모드대로 keyword 검색에 응답하고, refuse 때 리스너를 닫는다(open/close).

import http from 'node:http';
import { NOT_FOUND_BODY, OK_BODY, errorBody } from './responses.mjs';
import { pathnameOf, sendJson } from './http-util.mjs';

export const KEYWORD_PATH = '/v2/local/search/keyword.json';

// configStore: mode-config.mjs의 createConfigStore(), stats: stats.mjs의 createStats()
export function createApiServer({ host, port, configStore, stats }) {
	const sockets = new Set();
	let listening = false;

	const server = http.createServer({ requestTimeout: 0, headersTimeout: 0 }, handleRequest);
	// 타임아웃 설정 근거 (Node 22 기본값이 hang·긴 delay를 서버 쪽에서 끊지 않게 한다)
	// - requestTimeout(기본 300000ms): 요청 전체를 받는 시간의 상한(Node 문서). 본문 없는 GET은 바로 다 받으므로 hang에
	//   걸리지 않을 것으로 보지만, 버전별 동작 차이로 408이 섞이지 않게 0(끔)으로 둔다.
	// - headersTimeout(기본 60000ms): 헤더를 다 받기까지의 상한. 같은 이유로 0(끔).
	// - timeout(소켓 무활동, 기본 0): 명시적으로 0. hang 중 소켓이 조용해도 끊지 않는다.
	// - keepAliveTimeout(기본 5000ms): 응답 뒤 다음 요청을 기다리는 시간. 진행 중 요청에는 적용되지 않지만, 5초로 두면
	//   클라이언트 풀(Java HttpClient 유휴 유지가 더 김)이 서버가 막 닫은 연결에 요청을 보내 실패하는 경합이 생겨
	//   측정에 가짜 실패가 섞일 수 있다. 0 = 서버가 유휴 연결을 닫지 않음(닫기는 클라이언트에 맡긴다).
	server.requestTimeout = 0;
	server.headersTimeout = 0;
	server.timeout = 0;
	server.keepAliveTimeout = 0;
	server.on('connection', (socket) => {
		sockets.add(socket);
		socket.on('close', () => sockets.delete(socket));
	});

	// h2c 업그레이드 요청: 'upgrade' 리스너가 없으면 Node 22는 Upgrade 헤더가 있는 요청을 일반 'request'로 넘긴다
	// (Node 22.16 + curl -H 'Upgrade: h2c' 등 Java와 같은 헤더, JDK 21 HttpClient로 확인). 그래서 리스너를 달지 않는다.
	// 리스너를 달면 그 요청은 'request'로 오지 않고 직접 처리해야 한다.

	function handleRequest(req, res) {
		if (req.method !== 'GET' || pathnameOf(req) !== KEYWORD_PATH) {
			stats.notFound();
			sendJson(res, 404, NOT_FOUND_BODY);
			return;
		}

		const config = configStore.current;
		const tracker = stats.begin(config.mode);
		let timer = null;
		const clearTimer = () => {
			if (timer) clearTimeout(timer);
		};

		res.on('finish', () => {
			clearTimer();
			tracker.completed();
		});
		res.on('close', () => {
			clearTimer();
			tracker.closed(res.writableFinished);
		});

		switch (config.mode) {
			case 'ok':
				sendJson(res, 200, OK_BODY);
				break;
			case 'delay':
				timer = setTimeout(() => sendJson(res, 200, OK_BODY), config.delayMs);
				break;
			case 'status':
				sendJson(res, config.status, errorBody(config.status));
				break;
			case 'hang':
				// 응답하지 않는다. 클라이언트가 끊으면 'close'에서 clientAborted로 센다.
				break;
			default:
				// refuse 중에는 리스너가 닫혀 있어 여기 오지 않는다. 전환 직전에 받은 요청이면 연결을 끊는다.
				req.socket.destroy();
		}
	}

	function open() {
		return new Promise((resolve, reject) => {
			if (listening) return resolve();
			const onError = (err) => {
				server.off('listening', onListening);
				reject(err);
			};
			const onListening = () => {
				server.off('error', onError);
				listening = true;
				resolve();
			};
			server.once('error', onError);
			server.once('listening', onListening);
			server.listen(port, host);
		});
	}

	// refuse: 리스너를 닫고 열린 연결(keep-alive·진행 중 요청 포함)을 끊는다. 진행 중 요청은 serverAborted로 센다
	function close() {
		return new Promise((resolve) => {
			if (!listening) return resolve();
			listening = false;
			server.close(() => resolve());
			stats.markServerAbort();
			for (const socket of sockets) socket.destroy();
		});
	}

	// 프로세스 종료용. 통계 표시 없이 리스너와 연결을 닫는다
	function shutdown() {
		server.close();
		for (const socket of sockets) socket.destroy();
	}

	return {
		open,
		close,
		shutdown,
		get listening() {
			return listening;
		},
	};
}
