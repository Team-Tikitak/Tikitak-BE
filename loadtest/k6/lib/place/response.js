// 장소 검색 응답 판정 (#250)
//
// 앱 응답 형식: 성공 CommonResponse {"success":true,"status":200,"data":{...}}, 실패 ErrorResponse {"success":false,"status":500,"code":"PLACE001",...}
// 카카오 쪽 실패(5xx, 응답 없음, 연결 거부)는 모두 PLACE001(500)로 온다. 원인은 응답 시간과 앱 로그로 나눈다(계약 "남은 리스크").

// outcome 값. summary 하위 지표를 미리 만들려고 목록을 고정한다
//   ok             200이고 success=true
//   place001       code=PLACE001 (카카오 호출 실패)
//   other_code     그 밖의 code가 있는 에러 응답(예: AUTH009, COMMON 검증 실패)
//   no_code        200이 아닌데 body에서 code를 못 읽음(앱 밖의 에러 페이지 등)
//   bad_body       200인데 success=true가 아님
//   network_error  k6가 응답을 받지 못함(status 0: 연결 실패, k6 요청 타임아웃 등)
export const PLACE_OUTCOMES = ['ok', 'place001', 'other_code', 'no_code', 'bad_body', 'network_error'];

function parseBody(res) {
	try {
		return res.json();
	} catch (e) {
		return null;
	}
}

// 반환: { status, code, outcome }. code는 body의 code 문자열 또는 null
export function classifyPlaceResponse(res) {
	const status = res.status;
	if (status === 0) {
		return { status, code: null, outcome: 'network_error' };
	}
	const body = parseBody(res);
	const code = body !== null && typeof body === 'object' && typeof body.code === 'string' ? body.code : null;
	if (status === 200) {
		return { status, code, outcome: body !== null && body.success === true ? 'ok' : 'bad_body' };
	}
	if (code === 'PLACE001') {
		return { status, code, outcome: 'place001' };
	}
	return { status, code, outcome: code !== null ? 'other_code' : 'no_code' };
}
