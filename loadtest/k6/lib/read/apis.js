// 조회 API 요청 유형(APIS 표)과 요청 만들기 (#250에서 read-api-baseline.js에서 옮김)
// 요청 구성·비중은 #217·#232와 같다. 바꾸면 read-api-baseline.js의 결과와 비교할 수 없게 된다.
import { pick, randInt } from './picker.js';

// baseUrl: API 주소, pickMode: 'team' | 'member', heavyCommentRatio: 0~1
// picker: lib/read/picker.js createPicker()의 반환값, targets: lib/read/targets.js loadTargets()의 반환값
export function createReadApis({ baseUrl, pickMode, heavyCommentRatio, picker, targets }) {
	const { pickTeam, pickTarget, teamOf } = picker;
	const { heavyFeeds, deepCursors } = targets;

	function req(path, team, memberId, name) {
		return { url: `${baseUrl}${path}`, teamId: team ? team.teamId : null, memberId, name };
	}

	function buildMapPins() {
		const { team, memberId } = pickTarget(null);
		return req(`/api/v1/teams/${team.teamId}/map/pins`, team, memberId, '/teams/{teamId}/map/pins');
	}

	function buildFeedByPlace() {
		let target;
		if (pickMode === 'team') {
			// #217과 같다: 장소 없는 팀이면 최대 10번 팀을 다시 고른다.
			let team = pickTeam();
			for (let i = 0; i < 10 && team.placeIds.length === 0; i++) {
				team = pickTeam();
			}
			target = { team, memberId: pick(team.memberIds) };
		} else {
			target = pickTarget((t) => t.placeIds.length > 0);
			if (target === null) {
				return null;
			}
		}
		const { team, memberId } = target;
		// 장소의 피드 수에 비례해 고른다.
		const r = Math.random() * team.placeCum[team.placeCum.length - 1];
		let lo = 0;
		let hi = team.placeCum.length - 1;
		while (lo < hi) {
			const mid = (lo + hi) >> 1;
			if (team.placeCum[mid] > r) {
				hi = mid;
			} else {
				lo = mid + 1;
			}
		}
		const placeId = team.placeIds[lo];
		return req(`/api/v1/teams/${team.teamId}/feeds?placeId=${encodeURIComponent(placeId)}`, team, memberId,
			'/teams/{teamId}/feeds?placeId');
	}

	function buildFeedFirst() {
		const { team, memberId } = pickTarget(null);
		return req(`/api/v1/teams/${team.teamId}/feeds`, team, memberId, '/teams/{teamId}/feeds');
	}

	// 깊은 페이지는 팀의 속성이라 두 PICK 모두 커서를 먼저 고르고 그 팀 회원으로 요청한다.
	// (스트레스 시드: 큰 팀의 1만·5만·9만 번째 피드 다음 페이지. growth: 피드 수 상위 팀의 deep_positions번째, 30_targets.sql)
	function buildFeedDeep() {
		const c = deepCursors[randInt(deepCursors.length)];
		const team = teamOf(c.teamRef);
		return req(`/api/v1/teams/${team.teamId}/feeds?cursor=${encodeURIComponent(c.cursor)}`, team, pick(team.memberIds),
			'/teams/{teamId}/feeds?cursor');
	}

	function buildBestAttendance() {
		const { team, memberId } = pickTarget(null);
		return req(`/api/v1/teams/${team.teamId}/home/best-attendance`, team, memberId,
			'/teams/{teamId}/home/best-attendance');
	}

	function buildComments() {
		let team;
		let memberId;
		let feedId;
		if (Math.random() < heavyCommentRatio) {
			// 댓글 많은 피드는 피드를 먼저 고르고 그 팀 회원으로 요청한다.
			const f = heavyFeeds[randInt(heavyFeeds.length)];
			team = teamOf(f.teamRef);
			feedId = f.feedId;
			memberId = pick(team.memberIds);
		} else {
			const target = pickTarget((t) => t.recentFeedIds.length > 0);
			if (target === null) {
				return null;
			}
			team = target.team;
			memberId = target.memberId;
			feedId = pick(team.recentFeedIds);
		}
		return req(`/api/v1/teams/${team.teamId}/feeds/${feedId}/comments`, team, memberId,
			'/teams/{teamId}/feeds/{feedId}/comments');
	}

	// 알림은 teamId 없이 회원 전체 알림을 조회한다. PICK=member면 알림 0건 회원도 같은 확률로 고른다.
	function buildNotifications() {
		const { memberId } = pickTarget(null);
		return req('/api/v1/me/notifications', null, memberId, '/me/notifications');
	}

	function buildUnreadCount() {
		const { memberId } = pickTarget(null);
		return req('/api/v1/me/notifications/unread-count', null, memberId, '/me/notifications/unread-count');
	}

	// -----------------------------------------------------------------------
	// 요청 유형. weight 합은 100이다(지도 중심, #217 계약 "k6 시나리오").
	// -----------------------------------------------------------------------
	const APIS = {
		map_pins: { weight: 20, build: buildMapPins },
		feed_by_place: { weight: 20, build: buildFeedByPlace },
		feed_first: { weight: 15, build: buildFeedFirst },
		feed_deep: { weight: 5, build: buildFeedDeep },
		best_attendance: { weight: 5, build: buildBestAttendance },
		comments: { weight: 10, build: buildComments },
		notifications: { weight: 10, build: buildNotifications },
		unread_count: { weight: 15, build: buildUnreadCount },
	};
	const API_NAMES = Object.keys(APIS);

	const CUM_WEIGHTS = (() => {
		let sum = 0;
		return API_NAMES.map((name) => {
			sum += APIS[name].weight;
			return [name, sum];
		});
	})();

	// 비중대로 API 하나를 고른다(mixed·ramp·place의 fixed)
	function pickWeighted() {
		const r = Math.random() * CUM_WEIGHTS[CUM_WEIGHTS.length - 1][1];
		for (const [name, cum] of CUM_WEIGHTS) {
			if (r < cum) {
				return name;
			}
		}
		return API_NAMES[API_NAMES.length - 1];
	}

	return { APIS, API_NAMES, pickWeighted };
}
