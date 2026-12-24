// 가짜 카카오 장소 검색 서버 — #250
//
// 장소 검색(PlaceService)이 실제 카카오 대신 이 서버를 부르게 해서, 카카오가 느리거나 실패할 때 다른 조회 API가
// 받는 영향을 로컬에서 잰다. Node 22 표준 라이브러리만 쓴다(npm 패키지·package.json 없음). 호스트에서 실행한다.
// 앱은 loadtest/.env의 KAKAO_MAP_BASE_URL=http://localhost:58080 으로 이 서버를 부른다.
//
// 실행
//   node loadtest/fake-kakao/server.mjs            # 포그라운드. Ctrl+C(SIGINT)·SIGTERM으로 종료
// env
//   FAKE_KAKAO_HOST          바인드 주소(기본 127.0.0.1)
//   FAKE_KAKAO_PORT          API 포트(기본 58080)
//   FAKE_KAKAO_CONTROL_PORT  제어 포트(기본 58081). API 포트를 닫는 refuse 모드에서도 조건을 되돌릴 수 있게 따로 둔다
//
// API 포트
//   GET /v2/local/search/keyword.json  카카오 키워드 검색 응답 형식(meta + documents 15건)의 고정 JSON. 쿼리·헤더는 보지 않는다
//   그 외 경로·메서드                    404 (아래 통계에는 notFound로만 센다)
//
// 모드(시작은 ok)
//   ok      즉시 200 정상 응답
//   delay   delayMs 뒤 200 정상 응답. 그 사이 클라이언트가 끊으면 clientAborted로 센다
//   status  즉시 status(기본 500) + 카카오 에러 형식 JSON({"errorType","message"})
//   hang    응답하지 않는다. 클라이언트가 끊을 때까지 둔다(서버 쪽 타이머 없음. 앱의 요청 타임아웃 5초로 끝난다)
//   refuse  API 리스너를 닫고 열린 연결(keep-alive·진행 중 요청 포함)도 끊는다 → 새 연결은 즉시 거부된다.
//           다른 모드로 바꾸면 같은 포트로 다시 연다
//
// 제어 포트
//   POST /__control       body {"mode":"ok|delay|status|hang|refuse","delayMs":N,"status":N}
//                         delay는 delayMs(0~600000 정수) 필수, status는 status(200~599 정수) 생략 시 500.
//                         다른 모드에서 준 delayMs·status는 무시한다. 응답은 바뀐 현재 설정. 잘못된 값은 400
//   GET  /__control       현재 설정
//   GET  /__stats         모드별 received(요청을 받은 순간 센다), completed(응답을 끝까지 보냄), inFlight(받았고 아직 안 끝남),
//                         clientAborted(응답 전에 클라이언트가 끊음), serverAborted(refuse 전환으로 서버가 끊음)와
//                         startedAt(서버 시작 또는 마지막 reset 시각), notFound. 요청은 받은 순간의 모드에 센다.
//                         refuse 중에는 요청을 받을 수 없으므로 refuse의 received는 0이 정상이다
//   POST /__stats/reset   통계를 0으로(진행 중 요청은 inFlight로 남아 있다가 끝날 때 새 통계에 반영된다)
//
// 예
//   curl -s -X POST localhost:58081/__control -H 'Content-Type: application/json' -d '{"mode":"delay","delayMs":1000}'
//   curl -s localhost:58081/__stats
//
// Java HttpClient(기본 HTTP/2)는 http:// 요청에 `Upgrade: h2c`, `Connection: Upgrade, HTTP2-Settings`, `HTTP2-Settings`
// 헤더를 붙인다. 이 서버는 101로 업그레이드하지 않고 HTTP/1.1로 응답하며, 클라이언트는 그대로 HTTP/1.1을 쓴다
// (2026-12-23 JDK 21 HttpClient로 확인: version=HTTP_1_1, 200). 'upgrade' 리스너를 달지 않는 이유는 lib/api-server.mjs 주석.
//
// refuse 확인 시 주의: Windows의 Git Bash curl은 닫힌 포트에 약 2초 뒤 실패한다(curl 쪽 동작). 같은 PC에서 Node net.connect는
// 약 15ms, JDK 21 HttpClient는 40ms 안에 ConnectException으로 실패했다(2026-12-23 확인).
// 파일 구성 (의존은 위에서 아래 한 방향. 상태는 진입점에서 만든 객체로 넘긴다)
//   server.mjs              진입점: env 읽기, 모듈 조립, 시작, SIGINT/SIGTERM 종료
//   lib/control-server.mjs  제어 포트 라우팅, 설정 전환 직렬화
//   lib/api-server.mjs      API 포트: 모드별 응답, refuse 때 리스너 닫기/다시 열기
//   lib/stats.mjs           모드별 통계, 진행 중 요청 추적
//   lib/mode-config.mjs     모드 목록, 제어 body 검증, 현재 설정 보관
//   lib/responses.mjs       고정 응답 본문
//   lib/http-util.mjs       JSON 응답, 요청 본문 읽기

import { KEYWORD_PATH, createApiServer } from './lib/api-server.mjs';
import { createControlServer } from './lib/control-server.mjs';
import { createConfigStore } from './lib/mode-config.mjs';
import { createStats } from './lib/stats.mjs';

const HOST = process.env.FAKE_KAKAO_HOST || '127.0.0.1';
const API_PORT = parsePort(process.env.FAKE_KAKAO_PORT, 58080, 'FAKE_KAKAO_PORT');
const CONTROL_PORT = parsePort(process.env.FAKE_KAKAO_CONTROL_PORT, 58081, 'FAKE_KAKAO_CONTROL_PORT');

function parsePort(value, fallback, name) {
	if (value === undefined || value === '') return fallback;
	const n = Number(value);
	if (!Number.isInteger(n) || n < 1 || n > 65535) {
		console.error(`${name}가 포트 번호가 아니다: ${value}`);
		process.exit(2);
	}
	return n;
}

const configStore = createConfigStore();
const stats = createStats();
const api = createApiServer({ host: HOST, port: API_PORT, configStore, stats });
const control = createControlServer({ configStore, stats, api });

let shuttingDown = false;
function shutdown(signal) {
	if (shuttingDown) return;
	shuttingDown = true;
	console.log(`[fake-kakao] ${signal}: 종료한다`);
	control.shutdown();
	api.shutdown();
	// 남은 핸들이 있어도 1초 뒤에는 끝낸다
	setTimeout(() => process.exit(0), 1000).unref();
}
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));

try {
	await api.open();
	await control.listen(CONTROL_PORT, HOST);
} catch (e) {
	console.error(`[fake-kakao] 시작 실패: ${e.message}`);
	process.exit(1);
}
console.log(`[fake-kakao] api http://${HOST}:${API_PORT}${KEYWORD_PATH}  control http://${HOST}:${CONTROL_PORT}/__control  mode=ok`);
