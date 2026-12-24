// 가짜 카카오 API 포트가 보내는 고정 응답 본문(정상 15건, 에러, 404).
// 필드 이름은 PlaceService의 KakaoKeywordSearchResponse / KakaoMeta / KakaoDocument와 같다.

export const OK_BODY = Buffer.from(JSON.stringify(buildOkResponse()));

export const NOT_FOUND_BODY = Buffer.from(JSON.stringify({ errorType: 'NotFound', message: 'fake kakao: unknown path' }));

function buildOkResponse() {
	const documents = [];
	for (let i = 1; i <= 15; i++) {
		documents.push({
			id: String(1000000 + i),
			place_name: `가짜 카페 ${i}호점`,
			category_name: '음식점 > 카페',
			category_group_code: 'CE7',
			category_group_name: '카페',
			phone: `02-000-${String(i).padStart(4, '0')}`,
			address_name: `서울 중구 가짜동 ${i}`,
			road_address_name: `서울 중구 가짜로 ${i}`,
			// x = 경도, y = 위도 (카카오와 같이 문자열)
			x: (126.978 + i * 0.001).toFixed(6),
			y: (37.5665 + i * 0.001).toFixed(6),
			place_url: `http://place.map.kakao.com/${1000000 + i}`,
			distance: String(i * 100),
		});
	}
	return {
		meta: {
			total_count: 45,
			pageable_count: 45,
			is_end: false,
			same_name: { region: [], keyword: '가짜', selected_region: '' },
		},
		documents,
	};
}

export function errorBody(status) {
	return Buffer.from(JSON.stringify({
		errorType: status >= 500 ? 'InternalServerError' : 'BadRequest',
		message: `fake kakao status mode (${status})`,
	}));
}
