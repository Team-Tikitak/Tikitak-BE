// 장소 검색 1건 확인 (#250, 실제 카카오 보호)
//
// scripts/run-place-isolation-measure.sh가 측정 k6 전에 부른다. 래퍼는 이 요청 전후로 가짜 카카오의 received가
// 1 늘었는지 본다. 앱이 가짜 서버가 아니라 다른 주소(실제 카카오 등)를 부르면 거기서 측정을 멈춘다.
// 토큰 서명·요청 만들기·응답 판정은 측정 스크립트와 같은 lib를 쓴다(복사하지 않는다).
//
//   JWT_SECRET=... k6 run --quiet loadtest/k6/place-search-probe.js
// env: JWT_SECRET(필수), BASE_URL(기본 http://localhost:8080), PROBE_MEMBER_ID(토큰 sub, 기본 1. 장소 검색은 회원을 조회하지 않는다)
// 종료 코드: 응답이 200·success=true면 0, 아니면 99(threshold 실패)

import http from 'k6/http';
import { check } from 'k6';
import { trimUrl } from './lib/common/env.js';
import { buildPlaceSearchRequest } from './lib/place/search.js';
import { classifyPlaceResponse } from './lib/place/response.js';
import { requireJwtSecret, tokenFor } from './lib/common/token.js';

const BASE_URL = trimUrl(__ENV.BASE_URL, 'http://localhost:8080');
const MEMBER_ID = __ENV.PROBE_MEMBER_ID || '1';

export const options = {
	vus: 1,
	iterations: 1,
	thresholds: { checks: ['rate==1'] },
};

export function setup() {
	requireJwtSecret();
}

export default function () {
	const r = buildPlaceSearchRequest(BASE_URL);
	const res = http.get(r.url, {
		headers: { Authorization: `Bearer ${tokenFor(MEMBER_ID)}` },
		tags: { api: 'place_search_probe', name: r.name },
	});
	const c = classifyPlaceResponse(res);
	check(res, { 'place ok': () => c.outcome === 'ok' });
	console.log(`place probe status=${c.status} code=${c.code || '-'} outcome=${c.outcome} durationMs=${Math.round(res.timings.duration)} url=${r.url}`);
}

export function handleSummary() {
	return { stdout: '' };
}
