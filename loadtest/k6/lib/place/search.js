// 장소 검색 요청 만들기 (#250)
// GET /api/v1/places/search?query=..&longitude=..&latitude=..&radius=..
// 가짜 카카오 서버는 쿼리를 보지 않고 고정 응답을 주므로 값은 형식만 맞으면 된다. 앱의 검증(@NotBlank query, radius 1~20000)은 통과하게 둔다.

export const PLACE_SEARCH_NAME = '/places/search';

// 고정 검색어 목록(대학생 팀 프로젝트가 기록할 만한 장소)
export const PLACE_QUERIES = ['카페', '스터디카페', '맛집', '도서관', '공원', '편의점', '보드게임카페', '노래방'];

// 중심 좌표(경도 x, 위도 y). 서울 대학가 근처
export const PLACE_POINTS = [
	{ x: '126.9368', y: '37.5585' }, // 신촌
	{ x: '127.0276', y: '37.4979' }, // 강남역
	{ x: '126.9520', y: '37.4812' }, // 서울대입구
	{ x: '127.0738', y: '37.5509' }, // 건대입구
	{ x: '126.9237', y: '37.5563' }, // 홍대입구
];

export const PLACE_RADII = [500, 1000, 2000];

function pickOne(arr) {
	return arr[Math.floor(Math.random() * arr.length)];
}

// 반환: { url, name, query }
export function buildPlaceSearchRequest(baseUrl) {
	const query = pickOne(PLACE_QUERIES);
	const p = pickOne(PLACE_POINTS);
	const radius = pickOne(PLACE_RADII);
	const url = `${baseUrl}/api/v1/places/search?query=${encodeURIComponent(query)}&longitude=${p.x}&latitude=${p.y}&radius=${radius}`;
	return { url, name: PLACE_SEARCH_NAME, query };
}
