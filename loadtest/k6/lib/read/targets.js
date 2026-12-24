// k6 입력 데이터(targets.json, comment-feeds.json) 로드 (#250에서 read-api-baseline.js에서 옮김)
//
// SharedArray는 init 단계에서만 만들 수 있다. 진입 스크립트의 모듈 최상위에서 loadTargets()를 부른다.
// open()의 상대 경로가 진입 스크립트 기준이 되도록 파일 읽기 함수(readFile)는 진입 스크립트가 넘긴다.
//   const targets = loadTargets({ targetsPath, commentFeedsPath, pick, readFile: (p) => open(p) });
import { SharedArray } from 'k6/data';

function toTeam(t, recent) {
	// 핀 선택은 장소의 피드 수에 비례해 고르므로 누적 가중치를 미리 만든다.
	const placeIds = [];
	const placeCum = [];
	let sum = 0;
	for (const p of t.places) {
		sum += p.feedCount;
		placeIds.push(p.externalPlaceId);
		placeCum.push(sum);
	}
	return {
		teamId: t.teamId,
		memberIds: t.members.map((m) => m.memberId),
		placeIds,
		placeCum,
		recentFeedIds: recent[t.teamId] || [],
	};
}

// 반환: { bigTeams, normalTeams, heavyFeeds, deepCursors, members }
//   members는 pick === 'member'일 때만 채운다(아니면 빈 배열)
export function loadTargets({ targetsPath, commentFeedsPath, pick, readFile }) {
	// SharedArray는 원소를 접근할 때마다 그 원소만 역직렬화하므로 팀 하나를 원소 하나로 둔다.
	let rawCache = null;

	function raw() {
		if (rawCache === null) {
			const targets = JSON.parse(readFile(targetsPath));
			const recent = {};
			for (const row of JSON.parse(readFile(commentFeedsPath))) {
				recent[row.teamId] = row.feedIds;
			}
			rawCache = { targets, recent };
		}
		return rawCache;
	}

	const bigTeams = new SharedArray('bigTeams', () => {
		const { targets, recent } = raw();
		return targets.teams.filter((t) => t.isBig).map((t) => toTeam(t, recent));
	});
	const normalTeams = new SharedArray('normalTeams', () => {
		const { targets, recent } = raw();
		return targets.teams.filter((t) => !t.isBig).map((t) => toTeam(t, recent));
	});
	// 댓글 많은 피드·깊은 커서에는 그 팀이 bigTeams/normalTeams의 몇 번째인지(teamRef)를 미리 붙인다.
	// VU에서 팀을 teamId로 찾으려고 팀 배열 전체를 훑으면 원소마다 역직렬화가 일어나 VU당 수백 ms가 든다.
	function teamRefs() {
		const refs = {};
		const { targets } = raw();
		targets.teams.filter((t) => t.isBig).forEach((t, i) => (refs[t.teamId] = { big: true, index: i }));
		targets.teams.filter((t) => !t.isBig).forEach((t, i) => (refs[t.teamId] = { big: false, index: i }));
		return refs;
	}
	const heavyFeeds = new SharedArray('heavyFeeds', () => {
		const refs = teamRefs();
		return raw().targets.commentHeavyFeeds.map((f) => ({ ...f, teamRef: refs[f.teamId] }));
	});
	const deepCursors = new SharedArray('deepCursors', () => {
		const refs = teamRefs();
		return raw().targets.deepCursors.map((c) => ({ ...c, teamRef: refs[c.teamId] }));
	});
	// PICK=member: 회원마다 소속 팀의 teamRef 목록. targets.json의 팀 배열에서 만든다(memberId 오름차순).
	const members = pick === 'member' ? new SharedArray('members', () => {
		const refs = teamRefs();
		const byMember = {};
		for (const t of raw().targets.teams) {
			for (const m of t.members) {
				(byMember[m.memberId] = byMember[m.memberId] || []).push(refs[t.teamId]);
			}
		}
		return Object.keys(byMember).map(Number).sort((a, b) => a - b).map((id) => ({ memberId: id, teamRefs: byMember[id] }));
	}) : [];

	return { bigTeams, normalTeams, heavyFeeds, deepCursors, members };
}

// 비율이 0보다 큰데 대상 배열이 비어 있으면 요청 중에 undefined 접근으로 깨지므로(코드로 확인, 실행은 안 함) setup()에서 막는다.
//   apis: 이번 실행에서 요청을 만들 API 이름 목록. 팀을 고르는 다른 요청(장소 검색 등)이 있으면 feed_deep이 아닌 이름을 하나 넣는다
export function targetProblems({ apis, pick, bigTeamRatio, heavyCommentRatio, targets }) {
	const { bigTeams, normalTeams, members, heavyFeeds, deepCursors } = targets;
	const problems = [];
	const teamPicking = apis.some((a) => a !== 'feed_deep');
	if (pick === 'team' && teamPicking) {
		if (bigTeamRatio > 0 && bigTeams.length === 0) {
			problems.push(`BIG_TEAM_RATIO=${bigTeamRatio}인데 큰 팀(teams[].isBig=true)이 0개다. 큰 팀이 없는 시드면 BIG_TEAM_RATIO=0으로 둔다`);
		}
		if (bigTeamRatio < 1 && normalTeams.length === 0) {
			problems.push(`BIG_TEAM_RATIO=${bigTeamRatio}(<1)인데 일반 팀(teams[].isBig=false)이 0개다`);
		}
	}
	if (pick === 'member' && teamPicking && members.length === 0) {
		problems.push('PICK=member인데 teams[].members에 회원이 0명이다');
	}
	if (apis.includes('comments') && heavyCommentRatio > 0 && heavyFeeds.length === 0) {
		problems.push(`HEAVY_COMMENT_RATIO=${heavyCommentRatio}인데 commentHeavyFeeds가 0건이다. 댓글 많은 피드가 없는 시드면 HEAVY_COMMENT_RATIO=0으로 둔다`);
	}
	if (apis.includes('feed_deep') && deepCursors.length === 0) {
		problems.push('feed_deep을 요청하는데(solo 대상이거나 mixed·ramp 비중 > 0) deepCursors가 0건이다. 30_targets.sql의 deep_teams·deep_positions를 확인한다');
	}
	return problems;
}
