package kusitms.spin.tikitak.repository.notification;

import kusitms.spin.tikitak.domain.notification.entity.NotificationBatchRun;
import kusitms.spin.tikitak.domain.notification.enums.NotificationBatchRunStatus;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationBatchRunRepositoryIntegrationTest extends IntegrationTest {

	private static final String TYPE = NotificationType.DAILY_QUESTION_OPENED.name();
	private static final LocalDate RUN_DATE = LocalDate.of(2030, 1, 2);
	private static final LocalDateTime NOW = LocalDateTime.of(2030, 1, 2, 0, 0, 1, 123_456_000);

	@Autowired
	private NotificationBatchRunRepository repository;

	@Test
	@DisplayName("V27 마이그레이션이 적용돼 있다")
	void v27MigrationIsApplied() {
		Object applied = entityManager().createNativeQuery(
				"SELECT COUNT(*) FROM flyway_schema_history WHERE version = '27' AND success")
				.getSingleResult();

		assertThat(((Number)applied).longValue()).isEqualTo(1L);
	}

	@Test
	@DisplayName("같은 (type, run_date)의 두 번째 INSERT는 ON CONFLICT DO NOTHING으로 0행이고, 첫 행의 기본값은 커서 0·재개 0회다")
	void secondInsertForSameTypeAndDateAffectsNoRow() {
		assertThat(repository.insertIfAbsent(TYPE, RUN_DATE, "RUNNING", NOW)).isEqualTo(1);
		assertThat(repository.insertIfAbsent(TYPE, RUN_DATE, "RUNNING", NOW.plusMinutes(1))).isZero();
		// 날짜나 type이 다르면 다른 행이다.
		assertThat(repository.insertIfAbsent(TYPE, RUN_DATE.plusDays(1), "RUNNING", NOW)).isEqualTo(1);
		assertThat(repository.insertIfAbsent(NotificationType.FEED_UPLOADED.name(), RUN_DATE, "RUNNING", NOW))
				.isEqualTo(1);
		flushAndClear();

		NotificationBatchRun run = repository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, RUN_DATE)
				.orElseThrow();
		assertThat(run.getStatus()).isEqualTo(NotificationBatchRunStatus.RUNNING);
		assertThat(run.getLastCompletedMemberId()).isZero();
		assertThat(run.getResumeCount()).isZero();
		assertThat(run.getStartedAt()).isEqualTo(NOW);
		assertThat(run.getHeartbeatAt()).isEqualTo(NOW);
		assertThat(run.getCompletedAt()).isNull();
		assertThat(repository.count()).isEqualTo(3L);
	}

	@Test
	@DisplayName("조건부 선점 UPDATE는 heartbeat_at이나 상태가 읽은 값과 다르면 0행이고, 같으면 재개 횟수를 올리고 커서는 그대로 둔다")
	void claimAffectsNoRowWhenHeartbeatOrStatusDiffers() {
		repository.insertIfAbsent(TYPE, RUN_DATE, "RUNNING", NOW);
		NotificationBatchRun run = repository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, RUN_DATE)
				.orElseThrow();
		repository.advanceCursor(run.getId(), NotificationBatchRunStatus.RUNNING, 0, 500L, NOW);
		LocalDateTime later = NOW.plusMinutes(11);

		assertThat(repository.claim(run.getId(), NotificationBatchRunStatus.RUNNING, NOW.minusNanos(1_000),
				NotificationBatchRunStatus.RUNNING, later)).isZero();
		assertThat(repository.claim(run.getId(), NotificationBatchRunStatus.FAILED, NOW,
				NotificationBatchRunStatus.RUNNING, later)).isZero();
		assertThat(repository.claim(run.getId(), NotificationBatchRunStatus.RUNNING, NOW,
				NotificationBatchRunStatus.RUNNING, later)).isEqualTo(1);
		// 먼저 선점한 쪽이 heartbeat를 바꿨으므로 같은 읽은 값으로 다시 선점하면 0행이다.
		assertThat(repository.claim(run.getId(), NotificationBatchRunStatus.RUNNING, NOW,
				NotificationBatchRunStatus.RUNNING, later.plusSeconds(1))).isZero();
		flushAndClear();

		NotificationBatchRun claimed = repository.findById(run.getId()).orElseThrow();
		assertThat(claimed.getResumeCount()).isEqualTo(1);
		assertThat(claimed.getHeartbeatAt()).isEqualTo(later);
		assertThat(claimed.getLastCompletedMemberId()).isEqualTo(500L);
		assertThat(claimed.getStartedAt()).isEqualTo(NOW);
	}

	@Test
	@DisplayName("선점 토큰: resume_count가 선점 때 값과 다르면(다른 실행이 선점) advanceCursor와 finish는 0행이고 행은 그대로다")
	void advanceCursorAndFinishAffectNoRowWhenResumeCountDiffers() {
		repository.insertIfAbsent(TYPE, RUN_DATE, "RUNNING", NOW);
		Long id = repository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, RUN_DATE)
				.orElseThrow().getId();
		// 다른 인스턴스가 멈춘 실행을 선점해 resume_count가 1이 된다.
		assertThat(repository.claim(id, NotificationBatchRunStatus.RUNNING, NOW, NotificationBatchRunStatus.RUNNING,
				NOW.plusMinutes(11))).isEqualTo(1);

		// 원래 실행(토큰 0)의 쓰기는 모두 0행이다.
		assertThat(repository.advanceCursor(id, NotificationBatchRunStatus.RUNNING, 0, 900L, NOW.plusMinutes(12)))
				.isZero();
		assertThat(repository.finish(id, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED,
				NOW.plusMinutes(12), NOW.plusMinutes(12))).isZero();
		assertThat(repository.finish(id, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED,
				NOW.plusMinutes(12), null)).isZero();
		// 선점한 실행(토큰 1)은 쓸 수 있다.
		assertThat(repository.advanceCursor(id, NotificationBatchRunStatus.RUNNING, 1, 200L, NOW.plusMinutes(13)))
				.isEqualTo(1);
		flushAndClear();

		NotificationBatchRun run = repository.findById(id).orElseThrow();
		assertThat(run.getStatus()).isEqualTo(NotificationBatchRunStatus.RUNNING);
		assertThat(run.getResumeCount()).isEqualTo(1);
		assertThat(run.getLastCompletedMemberId()).isEqualTo(200L);
		assertThat(run.getHeartbeatAt()).isEqualTo(NOW.plusMinutes(13));
		assertThat(run.getCompletedAt()).isNull();
	}

	@Test
	@DisplayName("finish는 실패면 상태와 heartbeat만 바꾸고, 재개한 실행이 완료하면 completed_at을 채우며, 이미 끝난 행은 다시 바꾸지 않는다")
	void finishWritesStatusHeartbeatAndCompletedAt() {
		repository.insertIfAbsent(TYPE, RUN_DATE, "RUNNING", NOW);
		Long id = repository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, RUN_DATE)
				.orElseThrow().getId();
		LocalDateTime failedAt = NOW.plusMinutes(1);

		assertThat(repository.finish(id, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED,
				failedAt, null)).isEqualTo(1);
		flushAndClear();
		NotificationBatchRun failed = repository.findById(id).orElseThrow();
		assertThat(failed.getStatus()).isEqualTo(NotificationBatchRunStatus.FAILED);
		assertThat(failed.getHeartbeatAt()).isEqualTo(failedAt);
		assertThat(failed.getCompletedAt()).isNull();
		// RUNNING이 아니면(이미 FAILED) 같은 토큰이어도 0행이다.
		assertThat(repository.finish(id, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED,
				failedAt, failedAt)).isZero();

		// FAILED를 선점해 재개(resume_count 1)한 실행이 완료로 바꾼다.
		assertThat(repository.claim(id, NotificationBatchRunStatus.FAILED, failedAt, NotificationBatchRunStatus.RUNNING,
				NOW.plusMinutes(2))).isEqualTo(1);
		LocalDateTime completedAt = NOW.plusMinutes(3);
		assertThat(repository.finish(id, NotificationBatchRunStatus.RUNNING, 1, NotificationBatchRunStatus.COMPLETED,
				completedAt, completedAt)).isEqualTo(1);
		flushAndClear();
		NotificationBatchRun completed = repository.findById(id).orElseThrow();
		assertThat(completed.getStatus()).isEqualTo(NotificationBatchRunStatus.COMPLETED);
		assertThat(completed.getCompletedAt()).isEqualTo(completedAt);
		assertThat(repository.finish(id + 1000, NotificationBatchRunStatus.RUNNING, 1,
				NotificationBatchRunStatus.FAILED, completedAt, null)).isZero();
	}
}
