package kusitms.spin.tikitak.repository.notification;

import kusitms.spin.tikitak.domain.notification.entity.NotificationBatchRun;
import kusitms.spin.tikitak.domain.notification.enums.NotificationBatchRunStatus;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 쓰기 메서드는 모두 호출하는 쪽 트랜잭션이 필요하다({@code NotificationBatchRunService}).
 */
public interface NotificationBatchRunRepository extends JpaRepository<NotificationBatchRun, Long> {

	/**
	 * (type, runDate) 행이 없으면 커서 0, 재개 0회로 넣는다. 이미 있으면 아무것도 하지 않는다.
	 *
	 * @return 넣었으면 1, 이미 있으면 0
	 */
	@Modifying
	@Query(value = """
			INSERT INTO notification_batch_run
				(type, run_date, status, last_completed_member_id, resume_count, started_at, heartbeat_at)
			VALUES (:type, :runDate, :status, 0, 0, :now, :now)
			ON CONFLICT (type, run_date) DO NOTHING
			""", nativeQuery = true)
	int insertIfAbsent(
			@Param("type") String type,
			@Param("runDate") LocalDate runDate,
			@Param("status") String status,
			@Param("now") LocalDateTime now
	);

	Optional<NotificationBatchRun> findByTypeAndRunDate(NotificationType type, LocalDate runDate);

	/**
	 * 읽은 뒤 아무도 바꾸지 않았을 때만(상태와 heartbeat가 읽은 값 그대로일 때만) 선점한다.
	 * 재개 횟수를 1 올리고 상태를 {@code newStatus}로, heartbeat를 {@code now}로 바꾼다. 커서는 그대로 둔다.
	 *
	 * @return 선점했으면 1, 다른 쪽이 먼저 바꿨으면 0
	 */
	@Modifying
	@Query("""
			update NotificationBatchRun r
			set r.status = :newStatus, r.resumeCount = r.resumeCount + 1, r.heartbeatAt = :now
			where r.id = :id and r.status = :expectedStatus and r.heartbeatAt = :expectedHeartbeatAt
			""")
	int claim(
			@Param("id") Long id,
			@Param("expectedStatus") NotificationBatchRunStatus expectedStatus,
			@Param("expectedHeartbeatAt") LocalDateTime expectedHeartbeatAt,
			@Param("newStatus") NotificationBatchRunStatus newStatus,
			@Param("now") LocalDateTime now
	);

	/**
	 * 선점한 실행이 아직 행을 쥐고 있을 때만(상태가 {@code runningStatus}이고 재개 횟수가 선점 때 확정한 값일 때만) 커서와 heartbeat를 옮긴다.
	 *
	 * @return 옮겼으면 1, 행이 없거나 다른 실행이 선점했으면 0
	 */
	@Modifying
	@Query("""
			update NotificationBatchRun r
			set r.lastCompletedMemberId = :lastCompletedMemberId, r.heartbeatAt = :now
			where r.id = :id and r.status = :runningStatus and r.resumeCount = :claimedResumeCount
			""")
	int advanceCursor(
			@Param("id") Long id,
			@Param("runningStatus") NotificationBatchRunStatus runningStatus,
			@Param("claimedResumeCount") int claimedResumeCount,
			@Param("lastCompletedMemberId") long lastCompletedMemberId,
			@Param("now") LocalDateTime now
	);

	/**
	 * 선점한 실행이 아직 행을 쥐고 있을 때만 상태와 heartbeat를 바꾼다. {@code completedAt}은 완료일 때만 값을 넣는다(실패면 null).
	 *
	 * @return 바꿨으면 1, 행이 없거나 다른 실행이 선점했으면 0
	 */
	@Modifying
	@Query("""
			update NotificationBatchRun r
			set r.status = :status, r.heartbeatAt = :now, r.completedAt = :completedAt
			where r.id = :id and r.status = :runningStatus and r.resumeCount = :claimedResumeCount
			""")
	int finish(
			@Param("id") Long id,
			@Param("runningStatus") NotificationBatchRunStatus runningStatus,
			@Param("claimedResumeCount") int claimedResumeCount,
			@Param("status") NotificationBatchRunStatus status,
			@Param("now") LocalDateTime now,
			@Param("completedAt") LocalDateTime completedAt
	);
}
