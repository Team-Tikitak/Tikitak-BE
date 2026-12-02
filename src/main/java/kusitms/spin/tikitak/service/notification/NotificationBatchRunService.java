package kusitms.spin.tikitak.service.notification;

import kusitms.spin.tikitak.domain.notification.entity.NotificationBatchRun;
import kusitms.spin.tikitak.domain.notification.enums.NotificationBatchRunStatus;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.repository.notification.NotificationBatchRunRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * 알림 배치 진행 기록({@code notification_batch_run})의 선점·커서·종료를 각각 짧은 트랜잭션으로 쓴다. 발송 호출을 감싸지 않는다
 * (docs/decisions/2026-11-05-external-call-outside-transaction.md).
 * <p>
 * 선점 규칙: 행이 없으면 넣고 커서 0부터 시작한다. 있으면
 * <ul>
 *     <li>{@code COMPLETED}: 건너뛴다(같은 날 중복 방지)</li>
 *     <li>{@code RUNNING}이고 heartbeat가 {@link #STALE_RUNNING_AFTER} 이내: 건너뛴다(다른 실행이 진행 중)</li>
 *     <li>{@code RUNNING}이고 그보다 오래 멈춤, 또는 {@code FAILED}이고 재개 횟수가 {@link #MAX_FAILED_RESUMES} 미만:
 *     읽은 상태·heartbeat 조건부 UPDATE로 선점해 커서부터 이어 보낸다. 영향 행이 0이면 건너뛴다(다른 쪽이 먼저 선점)</li>
 *     <li>그 밖({@code FAILED}이고 재개 횟수 소진): 건너뛴다</li>
 * </ul>
 * 선점한 실행은 {@link Claim#resumeCount()}를 실행 토큰으로 들고, 커서·종료 UPDATE는 {@code status = RUNNING}이고
 * {@code resume_count}가 그 값일 때만 쓴다. 다른 실행이 선점하면 resume_count가 올라가 0행이 된다.
 * <p>
 * 시각은 주입한 {@link Clock}(운영은 시스템 기본 zone)으로 만들고, DB {@code TIMESTAMP} 정밀도에 맞춰 마이크로초로 자른다.
 * heartbeat 비교 값이 DB에서 읽은 값과 같아지게 하기 위해서다. 정체 판정({@link #STALE_RUNNING_AFTER})은 DB 시각이 아니라 앱 시계 기준이다.
 */
@Service
public class NotificationBatchRunService {

	/**
	 * heartbeat가 이 시간보다 오래 갱신되지 않은 {@code RUNNING}은 멈춘 실행으로 보고 선점한다.
	 * 30분인 이유: 429 정지 상한 120초에서 청크 하나의 최악 대기가 묶음 3개 × 재시도 전 3회 + 앞 묶음 소진 뒤 2회 = 11회,
	 * 약 1,320초(22분)라 살아 있는 실행을 선점하지 않게 그보다 길게 둔다(2026-12-01 사람 결정, 10분에서 바꿈).
	 */
	public static final Duration STALE_RUNNING_AFTER = Duration.ofMinutes(30);

	/** {@code FAILED} 행을 이어 보내는 최대 횟수({@code resume_count} 기준). */
	public static final int MAX_FAILED_RESUMES = 3;

	private final NotificationBatchRunRepository repository;
	private final Clock clock;

	@Autowired
	public NotificationBatchRunService(NotificationBatchRunRepository repository) {
		this(repository, Clock.systemDefaultZone());
	}

	/**
	 * 테스트에서 시계를 바꿔 끼우려고 둔다. 다른 테이블의 {@code TIMESTAMP}처럼 시계 zone의 벽시계 시각으로 쓴다.
	 */
	NotificationBatchRunService(NotificationBatchRunRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	/**
	 * 정시 실행용. 오늘 행이 없으면 넣고 처음부터 시작하고, 있으면 선점 규칙을 따른다.
	 * INSERT·SELECT 예외는 그대로 전파한다(발송하지 않음).
	 */
	@Transactional
	public Claim claimOrStart(NotificationType type, LocalDate runDate) {
		LocalDateTime now = now();
		if (repository.insertIfAbsent(type.name(), runDate, NotificationBatchRunStatus.RUNNING.name(), now) == 1) {
			NotificationBatchRun run = repository.findByTypeAndRunDate(type, runDate).orElseThrow();
			return Claim.started(run.getId());
		}
		return claimExisting(repository.findByTypeAndRunDate(type, runDate), now);
	}

	/**
	 * 재개 스케줄러용. 오늘 행이 없으면 아무것도 하지 않고(놓친 날을 새로 시작하지 않음), 있으면 선점 규칙을 따른다.
	 */
	@Transactional
	public Claim claimForResume(NotificationType type, LocalDate runDate) {
		return claimExisting(repository.findByTypeAndRunDate(type, runDate), now());
	}

	/**
	 * 선점한 실행이 아직 행을 쥐고 있을 때만 커서와 heartbeat를 옮긴다({@code status = RUNNING}이고 {@code resume_count}가
	 * 선점 때 확정한 값). {@code claimedResumeCount}는 {@link Claim#resumeCount()}다.
	 *
	 * @return 옮겼으면 true. 행이 없거나 다른 실행이 선점했으면 false
	 */
	@Transactional
	public boolean advanceCursor(Long runId, int claimedResumeCount, long lastCompletedMemberId) {
		return repository.advanceCursor(runId, NotificationBatchRunStatus.RUNNING, claimedResumeCount,
				lastCompletedMemberId, now()) == 1;
	}

	/**
	 * @return 바꿨으면 true. 행이 없거나 다른 실행이 선점했으면 false
	 */
	@Transactional
	public boolean markCompleted(Long runId, int claimedResumeCount) {
		LocalDateTime now = now();
		return repository.finish(runId, NotificationBatchRunStatus.RUNNING, claimedResumeCount,
				NotificationBatchRunStatus.COMPLETED, now, now) == 1;
	}

	/**
	 * @return 바꿨으면 true. 행이 없거나 다른 실행이 선점했으면 false
	 */
	@Transactional
	public boolean markFailed(Long runId, int claimedResumeCount) {
		return repository.finish(runId, NotificationBatchRunStatus.RUNNING, claimedResumeCount,
				NotificationBatchRunStatus.FAILED, now(), null) == 1;
	}

	private Claim claimExisting(Optional<NotificationBatchRun> found, LocalDateTime now) {
		if (found.isEmpty()) {
			return Claim.skipped(Outcome.NO_RUN);
		}
		NotificationBatchRun run = found.get();
		Outcome skip = skipOutcome(run, now);
		if (skip != null) {
			return Claim.skipped(skip, run);
		}
		int updated = repository.claim(run.getId(), run.getStatus(), run.getHeartbeatAt(),
				NotificationBatchRunStatus.RUNNING, now);
		if (updated == 0) {
			return Claim.skipped(Outcome.LOST_RACE, run);
		}
		return Claim.resumed(run);
	}

	/**
	 * @return 건너뛸 이유. 선점을 시도해야 하면 null
	 */
	private static Outcome skipOutcome(NotificationBatchRun run, LocalDateTime now) {
		return switch (run.getStatus()) {
			case COMPLETED -> Outcome.ALREADY_COMPLETED;
			case RUNNING -> run.getHeartbeatAt().isBefore(now.minus(STALE_RUNNING_AFTER)) ? null : Outcome.RUNNING_ELSEWHERE;
			case FAILED -> run.getResumeCount() < MAX_FAILED_RESUMES ? null : Outcome.FAILED_RESUMES_EXHAUSTED;
		};
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
	}

	public enum Outcome {
		/** 행을 새로 넣었다. 커서 0부터 시작한다. */
		STARTED,
		/** 멈춘 {@code RUNNING}이나 {@code FAILED}를 선점했다. 커서부터 이어 보낸다. */
		RESUMED,
		/** 재개 스케줄러: 오늘 행이 없다. */
		NO_RUN,
		ALREADY_COMPLETED,
		RUNNING_ELSEWHERE,
		/** 조건부 선점 UPDATE의 영향 행이 0(다른 쪽이 먼저 선점했거나 상태가 바뀜). */
		LOST_RACE,
		FAILED_RESUMES_EXHAUSTED
	}

	/**
	 * 선점 결과. 선점하지 못했으면 {@code runId}는 행이 있을 때만 값이 있고 커서·재개 횟수는 읽은 값이다(로그용).
	 *
	 * @param resumeFromMemberId 이 회원 id 다음부터 읽는다
	 * @param resumeCount        이번 실행을 포함한 재개 횟수(새로 시작하면 0). 선점했으면 DB 값과 같고, 커서·종료 UPDATE의 실행 토큰이다
	 */
	public record Claim(Outcome outcome, Long runId, long resumeFromMemberId, int resumeCount) {

		public boolean claimed() {
			return outcome == Outcome.STARTED || outcome == Outcome.RESUMED;
		}

		static Claim started(Long runId) {
			return new Claim(Outcome.STARTED, runId, 0L, 0);
		}

		static Claim resumed(NotificationBatchRun run) {
			return new Claim(Outcome.RESUMED, run.getId(), run.getLastCompletedMemberId(), run.getResumeCount() + 1);
		}

		static Claim skipped(Outcome outcome) {
			return new Claim(outcome, null, 0L, 0);
		}

		static Claim skipped(Outcome outcome, NotificationBatchRun run) {
			return new Claim(outcome, run.getId(), run.getLastCompletedMemberId(), run.getResumeCount());
		}
	}
}
