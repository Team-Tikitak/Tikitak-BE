// 조회 API 요청 1건 보내고 확인하기 (#250에서 read-api-baseline.js의 default 함수 본문을 옮김)
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { MAX_PICK_ATTEMPTS } from './picker.js';
import { tokenFor } from '../common/token.js';

// 요청 대상을 못 고른 횟수(PICK=member, MAX_PICK_ATTEMPTS번 실패). summary에 0도 보이도록 항상 출력한다.
const pickFailures = new Counter('pick_failures');

// api: APIS 키, readApis: lib/read/apis.js createReadApis()의 반환값, pickMode: 'team' | 'member'
// extraTags(): 요청 태그에 더할 태그(예: { stage }). 대상을 고른 뒤에 부른다
export function executeReadApi(api, readApis, pickMode, extraTags) {
	const r = readApis.APIS[api].build();
	if (r === null) {
		// PICK=member에서 MAX_PICK_ATTEMPTS번 안에 대상이 있는 팀을 못 찾았다. 요청하지 않고 에러로 센다.
		const failTags = { api, ...extraTags() };
		pickFailures.add(1, failTags);
		check(null, { 'target picked': () => false }, failTags);
		if (__ENV.LOG_ERRORS !== '0') {
			console.warn(`${api} 대상 팀을 ${MAX_PICK_ATTEMPTS}번 안에 못 골랐다(PICK=${pickMode})`);
		}
		return;
	}
	const tags = { api, name: r.name, ...extraTags() };
	const res = http.get(r.url, {
		headers: { Authorization: `Bearer ${tokenFor(r.memberId)}` },
		tags,
	});
	let body = null;
	try {
		body = res.json();
	} catch (e) {
		body = null;
	}
	const checks = {
		'status 200': () => res.status === 200,
		'success true': () => body !== null && body.success === true,
	};
	if (api === 'feed_by_place') {
		checks['place feed >= 1'] = () => body !== null && !!body.data && Array.isArray(body.data.items) && body.data.items.length >= 1;
	}
	check(res, checks, tags);
	if (res.status !== 200 && __ENV.LOG_ERRORS !== '0') {
		console.warn(`${api} ${res.status} ${r.url} member=${r.memberId} body=${String(res.body).slice(0, 200)}`);
	}
}
