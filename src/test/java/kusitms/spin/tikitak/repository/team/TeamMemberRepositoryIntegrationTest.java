package kusitms.spin.tikitak.repository.team;

import kusitms.spin.tikitak.domain.feed.entity.Feed;
import kusitms.spin.tikitak.domain.member.entity.Member;
import kusitms.spin.tikitak.domain.member.enums.MemberStatus;
import kusitms.spin.tikitak.domain.team.entity.Team;
import kusitms.spin.tikitak.domain.team.entity.TeamMember;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberRole;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberStatus;
import kusitms.spin.tikitak.domain.team.enums.TeamStatus;
import kusitms.spin.tikitak.support.IntegrationTest;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "spring.jpa.properties.hibernate.session_factory.statement_inspector="
		+ "kusitms.spin.tikitak.repository.team.TeamMemberRepositoryIntegrationTest$CapturingStatementInspector")
class TeamMemberRepositoryIntegrationTest extends IntegrationTest {

	@Autowired
	private TeamMemberRepository teamMemberRepository;

	@Test
	@DisplayName("checks active owner team membership against member and team status")
	void existsActiveOwnerTeamChecksActiveOwnerMembership() {
		Member owner = persist(member("owner"));
		Member normalMember = persist(member("normal"));
		Team activeTeam = persist(team("active"));
		Team inactiveTeam = persist(team("inactive", TeamStatus.INACTIVE, BASE_TIME.minusDays(1)));
		persist(teamMember(owner, activeTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		persist(teamMember(normalMember, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(owner, inactiveTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		flushAndClear();

		assertThat(teamMemberRepository.existsActiveOwnerTeam(
				owner.getId(),
				TeamMemberRole.OWNER,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		)).isTrue();
		assertThat(teamMemberRepository.existsActiveOwnerTeam(
				normalMember.getId(),
				TeamMemberRole.OWNER,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		)).isFalse();
	}

	@Test
	@DisplayName("finds active team memberships and counts active members by team ids")
	void findsActiveMembershipsAndCountsActiveMembers() {
		Member member = persist(member("member"));
		Member otherMember = persist(member("other"));
		Team activeTeam = persist(team("active"));
		Team otherActiveTeam = persist(team("other-active"));
		Team inactiveTeam = persist(team("inactive", TeamStatus.INACTIVE, BASE_TIME.minusDays(1)));
		persist(teamMember(member, activeTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		persist(teamMember(otherMember, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(member, otherActiveTeam, TeamMemberRole.MEMBER, TeamMemberStatus.LEFT));
		persist(teamMember(member, inactiveTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		flushAndClear();

		List<TeamMember> memberships = teamMemberRepository.findActiveTeamMemberships(
				member.getId(),
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		);
		List<Object[]> counts = teamMemberRepository.countActiveMembersByTeamIds(
				List.of(activeTeam.getId(), otherActiveTeam.getId(), inactiveTeam.getId()),
				TeamMemberStatus.ACTIVE
		);

		assertThat(memberships)
				.extracting(teamMember -> teamMember.getTeam().getId())
				.containsExactly(activeTeam.getId());
		assertThat(counts)
				.anySatisfy(row -> {
					assertThat(row[0]).isEqualTo(activeTeam.getId());
					assertThat(row[1]).isEqualTo(2L);
				})
				.anySatisfy(row -> {
					assertThat(row[0]).isEqualTo(inactiveTeam.getId());
					assertThat(row[1]).isEqualTo(1L);
				});
		assertThat(counts)
				.extracting(row -> row[0])
				.doesNotContain(otherActiveTeam.getId());
	}

	@Test
	@DisplayName("checks membership by team id, member id, member status, and team status")
	void existsByTeamIdAndMemberIdAndStatusAndTeamStatusChecksAllPredicates() {
		Member member = persist(member("member-status"));
		Team team = persist(team("team-status"));
		persist(teamMember(member, team, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		flushAndClear();

		assertThat(teamMemberRepository.existsByTeamIdAndMemberIdAndStatusAndTeamStatus(
				team.getId(),
				member.getId(),
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		)).isTrue();
		assertThat(teamMemberRepository.existsByTeamIdAndMemberIdAndStatusAndTeamStatus(
				team.getId(),
				member.getId(),
				TeamMemberStatus.LEFT,
				TeamStatus.ACTIVE
		)).isFalse();
	}

	@Test
	@DisplayName("팀의 활성 멤버 중 특정 팀원을 제외한 회원 id 목록을 조회한다")
	void findActiveMemberIdsByTeamIdExcludingTeamMemberExcludesGivenTeamMember() {
		Member author = persist(member("author"));
		Member teammate = persist(member("teammate"));
		Member leftMember = persist(member("left"));
		Team activeTeam = persist(team("active"));
		Team inactiveTeam = persist(team("inactive", TeamStatus.INACTIVE, BASE_TIME.minusDays(1)));

		TeamMember authorMembership = persist(teamMember(author, activeTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		persist(teamMember(teammate, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(leftMember, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.LEFT));
		persist(teamMember(author, inactiveTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		flushAndClear();

		List<Long> recipientMemberIds = teamMemberRepository.findActiveMemberIdsByTeamIdExcludingTeamMember(
				activeTeam.getId(),
				authorMembership.getId(),
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		);

		assertThat(recipientMemberIds).containsExactly(teammate.getId());
	}

	@Test
	@DisplayName("활성 팀에 활성 멤버십이 있는 활성 회원 id를 중복 없이 오름차순으로 조회한다")
	void findDistinctMemberIdsWithActiveMembershipFiltersAndDeduplicates() {
		Member twoTeams = persist(member("two-teams"));
		Member single = persist(member("single"));
		Member withdrawn = persist(member("withdrawn", MemberStatus.INACTIVE, null));
		Member inactiveTeamOnly = persist(member("inactive-team-only"));
		Member leftOnly = persist(member("left-only"));
		Member bannedOnly = persist(member("banned-only"));
		Member invitedOnly = persist(member("invited-only"));
		Team activeTeam = persist(team("recipient-active"));
		Team otherActiveTeam = persist(team("recipient-other-active"));
		Team inactiveTeam = persist(team("recipient-inactive", TeamStatus.INACTIVE, BASE_TIME.minusDays(1)));

		persist(teamMember(twoTeams, activeTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		persist(teamMember(twoTeams, otherActiveTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(single, otherActiveTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		persist(teamMember(withdrawn, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(inactiveTeamOnly, inactiveTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		persist(teamMember(leftOnly, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.LEFT));
		persist(teamMember(bannedOnly, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.BANNED));
		persist(teamMember(invitedOnly, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.INVITED));
		flushAndClear();

		List<Long> memberIds = teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE,
				0L,
				100
		);
		long count = teamMemberRepository.countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		);

		assertThat(twoTeams.getId()).isLessThan(single.getId());
		assertThat(memberIds).containsExactly(twoTeams.getId(), single.getId());
		assertThat(count).isEqualTo(2L);
	}

	@Test
	@DisplayName("키셋 페이지는 afterMemberId 다음 회원 id부터 size개를 오름차순·중복 없이 주고, 마지막 뒤는 빈 페이지다")
	void findDistinctMemberIdsWithActiveMembershipReadsKeysetPages() {
		Member first = persist(member("keyset-1"));
		Member withdrawn = persist(member("keyset-withdrawn", MemberStatus.INACTIVE, null));
		Member second = persist(member("keyset-2"));
		Member leftOnly = persist(member("keyset-left-only"));
		Member third = persist(member("keyset-3"));
		Member inactiveTeamOnly = persist(member("keyset-inactive-team-only"));
		Member fourth = persist(member("keyset-4"));
		Member fifth = persist(member("keyset-5"));
		Team activeTeam = persist(team("keyset-active"));
		Team otherActiveTeam = persist(team("keyset-other-active"));
		Team inactiveTeam = persist(team("keyset-inactive", TeamStatus.INACTIVE, BASE_TIME.minusDays(1)));

		// 활성 팀 두 곳에 멤버십이 있는 회원(중복 후보)을 페이지 경계 양쪽에 둔다.
		for (Member member : List.of(first, second, third, fourth, fifth)) {
			persist(teamMember(member, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		}
		persist(teamMember(second, otherActiveTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(third, otherActiveTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(withdrawn, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(leftOnly, activeTeam, TeamMemberRole.MEMBER, TeamMemberStatus.LEFT));
		persist(teamMember(inactiveTeamOnly, inactiveTeam, TeamMemberRole.OWNER, TeamMemberStatus.ACTIVE));
		flushAndClear();

		List<Long> page1 = page(0L, 2);
		List<Long> page2 = page(page1.get(page1.size() - 1), 2);
		List<Long> page3 = page(page2.get(page2.size() - 1), 2);
		List<Long> afterLast = page(page3.get(page3.size() - 1), 2);
		List<Long> fromMiddle = page(withdrawn.getId(), 3);

		assertThat(page1).containsExactly(first.getId(), second.getId());
		assertThat(page2).containsExactly(third.getId(), fourth.getId());
		assertThat(page3).containsExactly(fifth.getId());
		assertThat(afterLast).isEmpty();
		assertThat(fromMiddle).containsExactly(second.getId(), third.getId(), fourth.getId());
		assertThat(teamMemberRepository.countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		)).isEqualTo(5L);
	}

	@Test
	@DisplayName("키셋 페이지 SQL은 team_member.member_id에도 afterMemberId 범위 조건을 건다(회원 id 인덱스 범위 스캔용)")
	void findDistinctMemberIdsWithActiveMembershipPutsRangeConditionOnTeamMemberColumn() {
		CapturingStatementInspector.clear();

		page(0L, 10);

		// m.id 조건만 있으면 PostgreSQL이 team_member 인덱스를 처음부터 읽는다. tm.member.id로 쓰면 Hibernate가 m.id로 바꾼다.
		assertThat(CapturingStatementInspector.statements())
				.filteredOn(sql -> sql.startsWith("select distinct") && sql.contains("fetch first"))
				.singleElement()
				.satisfies(sql -> assertThat(sql).containsPattern("\\btm\\w*\\.member_id\\s*>\\s*\\?"));
	}

	private List<Long> page(Long afterMemberId, int size) {
		return teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE,
				afterMemberId,
				size
		);
	}

	@Test
	@DisplayName("counts new feed activities by inactive selected teams excluding my feeds and deleted feeds")
	void countNewActivitiesByMemberTeams() {
		Member member = persist(member("activity-member", kusitms.spin.tikitak.domain.member.enums.MemberStatus.ACTIVE, null));
		Member other = persist(member("activity-other"));
		Team selectedTeam = persist(team("selected"));
		Team targetTeam = persist(team("target"));
		Team emptyTeam = persist(team("empty"));
		TeamMember selectedMembership = persist(teamMember(member, selectedTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		TeamMember targetMembership = persist(teamMember(member, targetTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		persist(teamMember(member, emptyTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));
		TeamMember otherTargetMembership = persist(teamMember(other, targetTeam, TeamMemberRole.MEMBER, TeamMemberStatus.ACTIVE));

		persistWithCreatedAt(feed(targetTeam, otherTargetMembership, BASE_TIME.plusMinutes(1), null), BASE_TIME.plusMinutes(1));
		persistWithCreatedAt(feed(targetTeam, otherTargetMembership, BASE_TIME.plusMinutes(2), null), BASE_TIME.plusMinutes(2));
		persistWithCreatedAt(feed(targetTeam, targetMembership, BASE_TIME.plusMinutes(3), null), BASE_TIME.plusMinutes(3));
		persistWithCreatedAt(feed(targetTeam, otherTargetMembership, BASE_TIME.minusMinutes(1), null), BASE_TIME.minusMinutes(1));
		persistWithCreatedAt(feed(targetTeam, otherTargetMembership, BASE_TIME.plusMinutes(4), BASE_TIME.plusMinutes(5)), BASE_TIME.plusMinutes(4));
		persistWithCreatedAt(feed(selectedTeam, selectedMembership, BASE_TIME.plusMinutes(1), null), BASE_TIME.plusMinutes(1));
		flushAndClear();

		List<Object[]> counts = teamMemberRepository.countNewActivitiesByMemberTeams(
				member.getId(),
				selectedTeam.getId(),
				TeamMemberStatus.ACTIVE.name(),
				TeamStatus.ACTIVE.name()
		);

		assertThat(counts)
				.anySatisfy(row -> {
					assertThat(row[0]).isEqualTo(targetTeam.getId());
					assertThat(row[1]).isEqualTo(2L);
				})
				.anySatisfy(row -> {
					assertThat(row[0]).isEqualTo(emptyTeam.getId());
					assertThat(row[1]).isEqualTo(0L);
				});
		assertThat(counts)
				.extracting(row -> row[0])
				.doesNotContain(selectedTeam.getId());
	}

	private Feed feed(Team team, TeamMember author, java.time.LocalDateTime createdAt, java.time.LocalDateTime deletedAt) {
		return Feed.builder()
				.team(team)
				.teamMember(author)
				.content("feed")
				.createdAt(createdAt)
				.updatedAt(createdAt)
				.deletedAt(deletedAt)
				.build();
	}

	/**
	 * Hibernate가 만든 SQL을 모은다. 결과가 같은 두 쿼리(조건이 어느 컬럼에 붙는지)를 구분하려고 쓴다.
	 */
	public static class CapturingStatementInspector implements StatementInspector {

		private static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

		static void clear() {
			STATEMENTS.clear();
		}

		static List<String> statements() {
			return List.copyOf(STATEMENTS);
		}

		@Override
		public String inspect(String sql) {
			STATEMENTS.add(sql);
			return sql;
		}
	}
}
