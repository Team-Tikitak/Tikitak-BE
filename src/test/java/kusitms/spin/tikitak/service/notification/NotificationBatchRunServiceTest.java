package kusitms.spin.tikitak.service.notification;

import kusitms.spin.tikitak.domain.notification.entity.NotificationBatchRun;
import kusitms.spin.tikitak.domain.notification.enums.NotificationBatchRunStatus;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.repository.notification.NotificationBatchRunRepository;
import kusitms.spin.tikitak.service.notification.NotificationBatchRunService.Claim;
import kusitms.spin.tikitak.service.notification.NotificationBatchRunService.Outcome;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class NotificationBatchRunServiceTest extends UnitTest {

	private static final NotificationType TYPE = NotificationType.DAILY_QUESTION_OPENED;
	private static final LocalDate RUN_DATE = LocalDate.of(2030, 1, 2);
	private static final long RUN_ID = 7L;

	/** 나노초까지 있는 시계. DB TIMESTAMP 정밀도(마이크로초)로 잘라 쓰는지 본다. */
	private static final Clock CLOCK = Clock.fixed(Instant.parse("2030-01-02T03:04:05.123456789Z"), ZoneOffset.UTC);
	private static final LocalDateTime NOW = LocalDateTime.of(2030, 1, 2, 3, 4, 5, 123_456_000);

	@Mock
	private NotificationBatchRunRepository repository;

	@Test
	@DisplayName("행을 새로 넣으면 그 행 id로 커서 0, 재개 0회 시작이며, 시각은 마이크로초로 자른다")
	void startsNewRunWhenInserted() {
		given(repository.insertIfAbsent("DAILY_QUESTION_OPENED", RUN_DATE, "RUNNING", NOW)).willReturn(1);
		given(repository.findByTypeAndRunDate(TYPE, RUN_DATE))
				.willReturn(Optional.of(run(NotificationBatchRunStatus.RUNNING, 0L, 0, NOW)));

		Claim claim = service().claimOrStart(TYPE, RUN_DATE);

		assertThat(claim).isEqualTo(new Claim(Outcome.STARTED, RUN_ID, 0L, 0));
		assertThat(claim.claimed()).isTrue();
		verify(repository, never()).claim(any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("COMPLETED 행이면 선점하지 않는다")
	void skipsCompletedRun() {
		givenExisting(run(NotificationBatchRunStatus.COMPLETED, 900L, 1, NOW.minusHours(1)));

		Claim claim = service().claimOrStart(TYPE, RUN_DATE);

		assertThat(claim.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
		assertThat(claim.claimed()).isFalse();
		verify(repository, never()).claim(any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("RUNNING heartbeat가 정확히 30분 전이면 진행 중으로 보고, 1마이크로초라도 더 오래되면 선점한다")
	void treatsRunningAsStaleOnlyAfterThirtyMinutes() {
		LocalDateTime boundary = NOW.minusMinutes(30);
		givenExisting(run(NotificationBatchRunStatus.RUNNING, 400L, 0, boundary));

		assertThat(service().claimOrStart(TYPE, RUN_DATE).outcome()).isEqualTo(Outcome.RUNNING_ELSEWHERE);
		verify(repository, never()).claim(any(), any(), any(), any(), any());

		LocalDateTime stale = boundary.minusNanos(1_000);
		given(repository.findByTypeAndRunDate(TYPE, RUN_DATE))
				.willReturn(Optional.of(run(NotificationBatchRunStatus.RUNNING, 400L, 0, stale)));
		given(repository.claim(RUN_ID, NotificationBatchRunStatus.RUNNING, stale, NotificationBatchRunStatus.RUNNING,
				NOW)).willReturn(1);

		assertThat(service().claimOrStart(TYPE, RUN_DATE)).isEqualTo(new Claim(Outcome.RESUMED, RUN_ID, 400L, 1));
	}

	@Test
	@DisplayName("FAILED는 resume_count가 3 미만이면 선점하고(재개 횟수 +1), 3이면 소진으로 건너뛴다")
	void resumesFailedRunUntilResumeLimit() {
		LocalDateTime failedAt = NOW.minusMinutes(1);
		givenExisting(run(NotificationBatchRunStatus.FAILED, 300L, 2, failedAt));
		given(repository.claim(RUN_ID, NotificationBatchRunStatus.FAILED, failedAt, NotificationBatchRunStatus.RUNNING,
				NOW)).willReturn(1);

		assertThat(service().claimOrStart(TYPE, RUN_DATE)).isEqualTo(new Claim(Outcome.RESUMED, RUN_ID, 300L, 3));

		given(repository.findByTypeAndRunDate(TYPE, RUN_DATE))
				.willReturn(Optional.of(run(NotificationBatchRunStatus.FAILED, 300L, 3, failedAt)));

		Claim exhausted = service().claimOrStart(TYPE, RUN_DATE);

		assertThat(exhausted.outcome()).isEqualTo(Outcome.FAILED_RESUMES_EXHAUSTED);
		assertThat(exhausted.claimed()).isFalse();
	}

	@Test
	@DisplayName("조건부 선점 UPDATE의 영향 행이 0이면 선점하지 못한다")
	void losesRaceWhenClaimUpdatesNoRow() {
		LocalDateTime stale = NOW.minusHours(1);
		givenExisting(run(NotificationBatchRunStatus.RUNNING, 400L, 0, stale));
		given(repository.claim(RUN_ID, NotificationBatchRunStatus.RUNNING, stale, NotificationBatchRunStatus.RUNNING,
				NOW)).willReturn(0);

		Claim claim = service().claimOrStart(TYPE, RUN_DATE);

		assertThat(claim.outcome()).isEqualTo(Outcome.LOST_RACE);
		assertThat(claim.claimed()).isFalse();
	}

	@Test
	@DisplayName("재개용 선점은 행을 넣지 않고, 오늘 행이 없으면 NO_RUN이다")
	void resumeClaimDoesNotInsertAndReturnsNoRunWhenMissing() {
		given(repository.findByTypeAndRunDate(TYPE, RUN_DATE)).willReturn(Optional.empty());

		Claim claim = service().claimForResume(TYPE, RUN_DATE);

		assertThat(claim.outcome()).isEqualTo(Outcome.NO_RUN);
		assertThat(claim.claimed()).isFalse();
		verify(repository, never()).insertIfAbsent(anyString(), any(), anyString(), any());
	}

	@Test
	@DisplayName("커서·완료·실패 UPDATE는 RUNNING이고 resume_count가 실행 토큰일 때만 주입한 시계 시각으로 쓰고, 실패면 completed_at을 비운다")
	void writesCursorAndFinishWithClockTimeAndRunToken() {
		given(repository.advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 2, 1234L, NOW)).willReturn(1);
		given(repository.finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 2, NotificationBatchRunStatus.COMPLETED,
				NOW, NOW)).willReturn(1);
		given(repository.finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 2, NotificationBatchRunStatus.FAILED,
				NOW, null)).willReturn(1);

		assertThat(service().advanceCursor(RUN_ID, 2, 1234L)).isTrue();
		assertThat(service().markCompleted(RUN_ID, 2)).isTrue();
		assertThat(service().markFailed(RUN_ID, 2)).isTrue();
	}

	@Test
	@DisplayName("커서·종료 UPDATE가 0행이면(다른 실행이 선점했거나 행이 없음) 예외 없이 false다")
	void returnsFalseWhenUpdateAffectsNoRow() {
		assertThat(service().advanceCursor(RUN_ID, 0, 1L)).isFalse();
		assertThat(service().markCompleted(RUN_ID, 0)).isFalse();
		assertThat(service().markFailed(RUN_ID, 0)).isFalse();
	}

	private NotificationBatchRunService service() {
		return new NotificationBatchRunService(repository, CLOCK);
	}

	private void givenExisting(NotificationBatchRun existing) {
		given(repository.insertIfAbsent("DAILY_QUESTION_OPENED", RUN_DATE, "RUNNING", NOW)).willReturn(0);
		given(repository.findByTypeAndRunDate(TYPE, RUN_DATE)).willReturn(Optional.of(existing));
	}

	private static NotificationBatchRun run(NotificationBatchRunStatus status, long lastCompletedMemberId,
			int resumeCount, LocalDateTime heartbeatAt) {
		return NotificationBatchRun.builder()
				.id(RUN_ID)
				.type(TYPE)
				.runDate(RUN_DATE)
				.status(status)
				.lastCompletedMemberId(lastCompletedMemberId)
				.resumeCount(resumeCount)
				.startedAt(NOW.minusHours(2))
				.heartbeatAt(heartbeatAt)
				.build();
	}
}
