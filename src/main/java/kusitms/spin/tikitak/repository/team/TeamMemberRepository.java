package kusitms.spin.tikitak.repository.team;

import kusitms.spin.tikitak.domain.member.enums.MemberStatus;
import kusitms.spin.tikitak.domain.team.entity.TeamMember;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberRole;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberStatus;
import kusitms.spin.tikitak.domain.team.enums.TeamStatus;
import kusitms.spin.tikitak.repository.dailyquestion.DailyQuestionTeamMemberRepository;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TeamMemberRepository extends JpaRepository<TeamMember, Long>, DailyQuestionTeamMemberRepository {

	@Query("""
			select count(tm) > 0
			from TeamMember tm
			join tm.team t
			where tm.member.id = :memberId
				and tm.role = :role
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	boolean existsActiveOwnerTeam(
			@Param("memberId") Long memberId,
			@Param("role") TeamMemberRole role,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	@Query("""
			select count(tm) > 0
			from TeamMember tm
			join tm.team t
			where t.id = :teamId
				and tm.member.id = :memberId
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	boolean existsByTeamIdAndMemberIdAndStatusAndTeamStatus(
			@Param("teamId") Long teamId,
			@Param("memberId") Long memberId,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	@Query("""
			select count(tm) > 0
			from TeamMember tm
			join tm.team t
			where tm.member.id = :memberId
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	boolean existsActiveMembership(
			@Param("memberId") Long memberId,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	Optional<TeamMember> findByMemberIdAndTeamId(Long memberId, Long teamId);

	@Query("""
			select tm
			from TeamMember tm
			where tm.member.id = :memberId
				and tm.profileImgUrl is not null
			""")
	List<TeamMember> findProfileImageTargetsByMemberId(@Param("memberId") Long memberId);

	@Query("""
			select tm
			from TeamMember tm
			join fetch tm.team t
			join fetch tm.member m
			where tm.member.id = :memberId
				and t.id = :teamId
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	Optional<TeamMember> findActiveByMemberIdAndTeamId(
			@Param("memberId") Long memberId,
			@Param("teamId") Long teamId,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	@Query("""
			select tm
			from TeamMember tm
			join fetch tm.member m
			join tm.team t
			where t.id = :teamId
				and tm.id in :teamMemberIds
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	List<TeamMember> findActiveByTeamIdAndIds(
			@Param("teamId") Long teamId,
			@Param("teamMemberIds") Collection<Long> teamMemberIds,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	@Query("""
			select tm
			from TeamMember tm
			join fetch tm.member m
			where tm.id in :teamMemberIds
			""")
	List<TeamMember> findByIdsWithMember(@Param("teamMemberIds") Collection<Long> teamMemberIds);

	@Query("""
			select tm
			from TeamMember tm
			join fetch tm.team t
			where tm.member.id = :memberId
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	List<TeamMember> findActiveTeamMemberships(
			@Param("memberId") Long memberId,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	@Query("""
			select tm.team.id, count(tm)
			from TeamMember tm
			where tm.team.id in :teamIds
				and tm.status = :memberStatus
			group by tm.team.id
			""")
	List<Object[]> countActiveMembersByTeamIds(
			@Param("teamIds") Collection<Long> teamIds,
			@Param("memberStatus") TeamMemberStatus memberStatus
	);

	@Query(value = """
			select tm.team_id, count(f.id)
			from team_member tm
			join team t on t.id = tm.team_id
			left join feed f on f.team_id = tm.team_id
				and f.created_at > tm.last_activity_checked_at
				and f.team_member_id <> tm.id
				and f.deleted_at is null
			where tm.member_id = :memberId
				and tm.status = :memberStatus
				and t.status = :teamStatus
				and (:selectedTeamId is null or tm.team_id <> :selectedTeamId)
			group by tm.team_id
			""", nativeQuery = true)
	List<Object[]> countNewActivitiesByMemberTeams(
			@Param("memberId") Long memberId,
			@Param("selectedTeamId") Long selectedTeamId,
			@Param("memberStatus") String memberStatus,
			@Param("teamStatus") String teamStatus
	);

	@Query("""
			select tm
			from TeamMember tm
			join tm.team t
			where tm.member.id = :memberId
				and tm.team.id in :teamIds
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	List<TeamMember> findActiveByMemberIdAndTeamIds(
			@Param("memberId") Long memberId,
			@Param("teamIds") Collection<Long> teamIds,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	@Query("""
			select count(tm)
			from TeamMember tm
			where tm.team.id = :teamId
				and tm.status = :memberStatus
			""")
	long countByTeamIdAndStatus(
			@Param("teamId") Long teamId,
			@Param("memberStatus") TeamMemberStatus memberStatus
	);

	@Query("""
			select tm.member.id
			from TeamMember tm
			join tm.team t
			where t.id = :teamId
				and tm.id <> :excludeTeamMemberId
				and tm.status = :memberStatus
				and t.status = :teamStatus
			""")
	List<Long> findActiveMemberIdsByTeamIdExcludingTeamMember(
			@Param("teamId") Long teamId,
			@Param("excludeTeamMemberId") Long excludeTeamMemberId,
			@Param("memberStatus") TeamMemberStatus memberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);

	/**
	 * 회원 id 키셋 페이지. {@code afterMemberId}보다 큰 회원 id를 오름차순으로 최대 {@code size}개 준다.
	 * <p>
	 * {@code fk(tm.member) > :afterMemberId}는 {@code m.id > :afterMemberId}와 같은 조건이지만 일부러 함께 둔다.
	 * PostgreSQL은 조인 등식을 따라 범위 조건을 옮기지 않으므로, 이 조건이 없으면
	 * {@code idx_team_member_member_status_team (member_id, status, team_id)}를 처음부터 읽어 뒤 페이지일수록 느려진다.
	 * {@code tm.member.id}로 쓰면 Hibernate가 {@code join tm.member m}을 재사용해 {@code m1_0.id}로 바꾸므로,
	 * {@code team_member.member_id} 컬럼을 가리키는 {@code fk()}를 쓴다.
	 */
	@Query("""
			select distinct m.id
			from TeamMember tm
			join tm.member m
			join tm.team t
			where m.status = :memberStatus
				and tm.status = :teamMemberStatus
				and t.status = :teamStatus
				and m.id > :afterMemberId
				and fk(tm.member) > :afterMemberId
			order by m.id
			limit :size
			""")
	List<Long> findDistinctMemberIdsWithActiveMembership(
			@Param("memberStatus") MemberStatus memberStatus,
			@Param("teamMemberStatus") TeamMemberStatus teamMemberStatus,
			@Param("teamStatus") TeamStatus teamStatus,
			@Param("afterMemberId") Long afterMemberId,
			@Param("size") int size
	);

	@Query("""
			select count(distinct m.id)
			from TeamMember tm
			join tm.member m
			join tm.team t
			where m.status = :memberStatus
				and tm.status = :teamMemberStatus
				and t.status = :teamStatus
			""")
	long countDistinctMemberIdsWithActiveMembership(
			@Param("memberStatus") MemberStatus memberStatus,
			@Param("teamMemberStatus") TeamMemberStatus teamMemberStatus,
			@Param("teamStatus") TeamStatus teamStatus
	);
}
