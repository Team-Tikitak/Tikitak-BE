// 요청 대상(팀·회원) 고르기 (#250에서 read-api-baseline.js에서 옮김)
import { parseRatio } from '../common/env.js';

export const MAX_PICK_ATTEMPTS = 20; // PICK=member에서 API 대상이 있는 팀을 찾을 때까지 회원을 다시 고르는 최대 횟수

// PICK, BIG_TEAM_RATIO, HEAVY_COMMENT_RATIO env를 읽고 검사한다(init 단계).
export function readPickOptions() {
	const pick = (__ENV.PICK || 'team').toLowerCase();
	if (pick !== 'team' && pick !== 'member') {
		throw new Error(`알 수 없는 PICK: ${__ENV.PICK} (team | member)`);
	}
	// 스트레스 시드 기본값: 요청의 30%는 큰 팀
	const bigTeamRatio = parseRatio('BIG_TEAM_RATIO', 0.3);
	// 댓글 요청 중 댓글 많은 피드(스트레스 시드는 500~2,000개) 비율. 나머지는 팀 최신 피드 20개 중 하나
	const heavyCommentRatio = parseRatio('HEAVY_COMMENT_RATIO', 0.2);
	if (pick === 'member' && bigTeamRatio > 0) {
		throw new Error(`PICK=member는 회원을 균등하게 고르므로 큰 팀 비율을 쓰지 않는다. BIG_TEAM_RATIO=0으로 둔다(받은 값: ${bigTeamRatio})`);
	}
	return { pick, bigTeamRatio, heavyCommentRatio };
}

export function randInt(n) {
	return Math.floor(Math.random() * n);
}

export function pick(arr) {
	return arr[randInt(arr.length)];
}

// targets: lib/read/targets.js loadTargets()의 반환값
export function createPicker({ pickMode, bigTeamRatio, targets }) {
	const { bigTeams, normalTeams, members } = targets;

	// PICK=team: BIG_TEAM_RATIO(기본 30%)는 큰 팀, 나머지는 일반 팀. 팀 안에서 회원은 무작위.
	function pickTeam() {
		return Math.random() < bigTeamRatio ? bigTeams[randInt(bigTeams.length)] : normalTeams[randInt(normalTeams.length)];
	}

	function teamOf(ref) {
		return ref.big ? bigTeams[ref.index] : normalTeams[ref.index];
	}

	// 팀과 그 팀 회원 하나를 고른다. hasTarget(team)이 false면 그 팀에는 이 API의 대상이 없다.
	//   PICK=team  : 팀을 고르고 그 팀 회원 중 하나. hasTarget은 보지 않는다(#217과 같다)
	//   PICK=member: 회원 전체에서 균등하게 하나, 소속 팀 중 하나. hasTarget이 false면 회원부터 다시 고르고,
	//                MAX_PICK_ATTEMPTS번 안에 못 찾으면 null(요청하지 않고 에러로 센다)
	function pickTarget(hasTarget) {
		if (pickMode === 'team') {
			const team = pickTeam();
			return { team, memberId: pick(team.memberIds) };
		}
		for (let i = 0; i < MAX_PICK_ATTEMPTS; i++) {
			const m = members[randInt(members.length)];
			const team = teamOf(pick(m.teamRefs));
			if (!hasTarget || hasTarget(team)) {
				return { team, memberId: m.memberId };
			}
		}
		return null;
	}

	return { pickTeam, teamOf, pickTarget };
}
