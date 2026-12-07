package kusitms.spin.tikitak.service.notification;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import kusitms.spin.tikitak.domain.member.enums.MemberStatus;
import kusitms.spin.tikitak.domain.notification.dto.NotificationPayload;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberStatus;
import kusitms.spin.tikitak.domain.team.enums.TeamStatus;
import kusitms.spin.tikitak.global.config.AsyncConfig;
import kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties;
import kusitms.spin.tikitak.global.time.KstDateProvider;
import kusitms.spin.tikitak.repository.notification.MemberDeviceTokenRepository;
import kusitms.spin.tikitak.repository.notification.projection.DeviceTokenRow;
import kusitms.spin.tikitak.repository.team.TeamMemberRepository;
import kusitms.spin.tikitak.service.notification.NotificationBatchRunService.Claim;
import kusitms.spin.tikitak.service.notification.NotificationPersistService.DeviceTokenTarget;
import kusitms.spin.tikitak.service.notification.NotificationService.PushOnlyResult;
import kusitms.spin.tikitak.service.notification.NotificationService.PushTarget;
import kusitms.spin.tikitak.service.notification.push.PushRateLimiter;
import kusitms.spin.tikitak.service.notification.push.PushSender;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/**
 * 활성 팀에 활성 멤버십이 있는 활성 회원 전체에게 오늘의 질문 공개 푸시를 회원당 한 번 보낸다. 알림은 저장하지 않는다.
 * 회원을 id 키셋 청크로 읽고, 청크마다 디바이스 토큰을 IN 조회 1회로 가져온다.
 * 청크 안에서 회원 순서대로 토큰을 모아 {@link PushSender#MAX_TOKENS_PER_SEND}개 이하 묶음을 만들고, 묶음마다
 * {@link NotificationService#sendPushOnly}를 한 번 부른다. 한 회원의 토큰은 한 묶음에만 넣는다(다음 회원을 넣으면 상한을 넘을 때 그 전까지를 보낸다).
 * 회원 한 명의 토큰이 상한을 넘으면 그 회원만 담긴 묶음이 발송기에서 예외를 받아 그 회원이 failure로 세진다(따로 처리하지 않음).
 * {@code sends} 지표는 회원 단위로 센다: 묶음이 성공하면 묶음 회원 수만큼 success, 예외가 나면 묶음 회원 전부 failure이고 다음 묶음을 계속 보낸다.
 * 토큰이 없는 회원은 발송 없이 success다. 발송 호출 수는 {@code push.calls} 지표로 묶음마다 1씩 센다(예외가 나도 센다. 재시도 호출은 세지 않는다).
 * <p>
 * 발송 속도와 재시도: 실행마다 {@link PushRateLimiter}를 새로 만들고, 묶음을 보내기 전에 토큰 수만큼 {@link PushRateLimiter#acquire}한다.
 * 결과에 재시도할 수 있는 토큰이 있으면 그 토큰만 최대 {@code maxRetries}회 다시 보낸다. 직전 결과에 429가 섞였으면 limiter 전체를
 * Retry-After(없으면 {@code quotaDefaultWait}) 동안 멈추고, 아니면(5xx) 그 작업 스레드에서 {@code 첫 대기 × 2^k}만큼 쉰다.
 * 429 멈춤은 {@code quotaMaxWait}(기본 120초)를 넘지 않게 자른다. 재시도를 다 썼을 때 마지막 결과가 429였어도 limiter를 같은 방식으로
 * 멈춘다(다시 보내지는 않음). 다른 청크가 한도 초과 직후 바로 보내지 않게 하려는 것이다.
 * 재시도 중 발송이 예외를 던지면 첫 시도의 예외와 같이 그 묶음 회원 전부 failure이고 재시도를 멈춘다.
 * 재시도를 다 써도 남은 토큰은 {@code push.retry.exhausted}로 세고 warn 로그만 남긴다(회원 success/failure는 바뀌지 않음).
 * 기다리는 중 인터럽트되면 인터럽트 플래그를 되살린다. 첫 발송 전이면 그 묶음을 보내지 않고 회원을 failure로 세고, 재시도 중이면 남은 토큰을
 * 소진으로 세고 재시도를 멈춘다(첫 호출은 끝났으므로 회원은 success). 플래그가 남아 있어 같은 스레드의 다음 대기도 바로 인터럽트로 끝난다.
 * <p>
 * 키셋 페이지 조회는 배치 스레드에서 순서대로 한다. 청크마다 "토큰 조회 + 묶음 발송"을 작업 하나로 만들어 전용 executor에 넘기고,
 * 세마포어로 진행 중인 청크를 병렬도 이하로 막는다. 청크 사이 발송 순서는 정해지지 않고, 청크 안 묶음 순서는 그대로다.
 * 모든 청크 작업이 끝난 뒤 반환한다. 페이지 조회 실패·제출 거부는 제출을 멈추고 넘긴 작업을 모두 기다린 뒤 원래 예외를 던진다.
 * 작업 밖으로 빠져나온 예외(작업 안 {@code catch (Exception)}에 안 걸리는 {@code Error} 등)는 모든 작업을 기다린 뒤 처음 것을 그대로 던진다.
 * 작업 밖으로 빠져나온 예외나 limiter 대기 인터럽트로 끝난 청크가 생기면, 배치 스레드는 다음 페이지를 읽기 전과 세마포어를 얻은 뒤에
 * 이를 확인해 새 청크 제출을 멈춘다(이미 넘긴 작업은 기다린다). 끝 처리(예외 전파·{@code FAILED})는 그대로다.
 * <p>
 * 진행 기록과 재개: 시작할 때 {@link NotificationBatchRunService}로 오늘(KST) 행을 선점한다(규칙은 그 클래스 javadoc).
 * 선점하지 못하면 발송 없이 끝내고, 선점 INSERT·SELECT 예외는 그대로 전파한다(발송 안 함). 재개면 커서 다음 회원부터 키셋으로 읽는다.
 * 제출 순서대로 청크를 두고, 청크 작업이 끝날 때마다 앞에서부터 연속으로 끝난 청크의 마지막 회원 id까지 커서와 heartbeat를
 * 동기화해 UPDATE한다(작업 스레드, 발송 뒤). 커서 UPDATE 실패는 error 로그만 남기고 발송을 계속한다.
 * 작업 밖으로 빠져나온 예외로 끝난 청크는 끝난 것으로 치지 않는다(재개 때 다시 보냄). 토큰 조회 실패·묶음 실패로 failure를 센 청크는 끝난 것이다.
 * limiter 대기(첫 acquire, 재시도 대기)에서 인터럽트를 한 번이라도 만난 청크도 끝난 것으로 치지 않는다(회원 집계는 그대로).
 * 정상 종료면 {@code COMPLETED}로 바꾸되, 인터럽트된 청크가 있었으면 예외 없이 {@code FAILED}로 바꿔 재개 대상이 되게 한다.
 * 선점 뒤 대상 수 조회·페이지 조회·제출 실패나 작업에서 빠져나온 예외로 끝나면 {@code FAILED}로 바꾼 뒤 같은 예외 객체를 던진다.
 * 두 UPDATE의 실패는 error 로그만 남긴다(원래 흐름 유지).
 * 커서·종료 UPDATE는 선점 때 확정한 재개 횟수를 실행 토큰으로 조건에 넣는다. 0행이면(다른 실행이 선점) warn 로그를 남기고 그 뒤로는
 * 이 실행이 진행 기록을 쓰지 않는다. 발송은 멈추지 않는다.
 * {@link #resumeDailyQuestionOpenedNotifications}가 {@value #RESUME_INTERVAL_MINUTES}분마다 오늘 행만 같은 선점 규칙으로 이어 보낸다.
 * <p>
 * 트랜잭션을 걸지 않는다(sendPushOnly의 NOT_SUPPORTED가 바깥 트랜잭션을 중단만 해서 배치 내내 커넥션을 잡게 됨).
 * 조회는 리포지토리 기본 readOnly 트랜잭션으로, 진행 기록 쓰기는 {@link NotificationBatchRunService}의 트랜잭션으로 각각 짧게 끝난다.
 */
@Component
@Slf4j
public class DailyQuestionOpenedNotificationBatchService {

	public static final String BATCH_DURATION_METRIC = "notification.batch.duration";
	/** 키셋 회원 페이지 조회 1회(배치 스레드). */
	public static final String MEMBER_PAGE_DURATION_METRIC = "notification.batch.member.page.duration";
	/** 청크 하나의 토큰 IN 조회(작업 스레드). 병렬이면 sum이 벽시계 시간을 넘을 수 있다. */
	public static final String RECIPIENT_QUERY_DURATION_METRIC = "notification.batch.recipient.query.duration";
	/** 청크 하나의 발송 루프(작업 스레드). 병렬이면 sum이 벽시계 시간을 넘을 수 있다. */
	public static final String SEND_DURATION_METRIC = "notification.batch.send.duration";
	public static final String RECIPIENTS_METRIC = "notification.batch.recipients";
	public static final String SENDS_METRIC = "notification.batch.sends";
	public static final String PUSH_CALLS_METRIC = "notification.batch.push.calls";
	/** 재시도로 다시 보낸 토큰 수. {@code reason}은 직전 결과에 429가 있었으면 quota, 아니면 server. */
	public static final String PUSH_RETRY_METRIC = "notification.batch.push.retry";
	/** 재시도를 다 쓰고도(또는 인터럽트로 멈춰) 끝내 다시 보내지 못한 토큰 수. */
	public static final String PUSH_RETRY_EXHAUSTED_METRIC = "notification.batch.push.retry.exhausted";
	/** {@link PushRateLimiter#acquire} 한 번의 대기 시간(작업 스레드). 멈춤(pause) 대기도 여기에 들어간다. */
	public static final String RATE_WAIT_DURATION_METRIC = "notification.batch.rate.wait.duration";

	/** 재개 스케줄러 주기(분). 이전 실행이 끝난 뒤부터 잰다. */
	public static final long RESUME_INTERVAL_MINUTES = 5;

	private static final String TITLE = "오늘의 질문이 도착했어요";
	private static final String BODY = "팀원들과 오늘의 질문에 답해 보세요.";

	private static final NotificationType TYPE = NotificationType.DAILY_QUESTION_OPENED;
	private static final String TYPE_TAG = "type";
	private static final String RESULT_TAG = "result";
	private static final String REASON_TAG = "reason";

	/**
	 * 회원 id는 IDENTITY(1부터)이므로 첫 페이지는 0 다음부터 읽는다.
	 */
	private static final long FIRST_AFTER_MEMBER_ID = 0L;

	private final TeamMemberRepository teamMemberRepository;
	private final MemberDeviceTokenRepository deviceTokenRepository;
	private final NotificationService notificationService;
	private final DailyQuestionOpenedNotificationProperties properties;
	private final MeterRegistry meterRegistry;
	private final Executor chunkExecutor;
	private final Clock clock;
	private final RateLimiterFactory rateLimiterFactory;
	private final PushRateLimiter.Sleeper backoffSleeper;
	private final NotificationBatchRunService batchRunService;
	private final KstDateProvider kstDateProvider;

	/**
	 * {@code lombok.config}가 없어 {@code @RequiredArgsConstructor}가 필드의 {@code @Qualifier}를 생성자로 복사하지 않으므로 직접 쓴다.
	 * 시스템 시계와 {@code Thread::sleep}으로 limiter를 만들고 재시도 백오프도 {@code Thread::sleep}으로 쉰다.
	 */
	@Autowired
	public DailyQuestionOpenedNotificationBatchService(
			TeamMemberRepository teamMemberRepository,
			MemberDeviceTokenRepository deviceTokenRepository,
			NotificationService notificationService,
			DailyQuestionOpenedNotificationProperties properties,
			MeterRegistry meterRegistry,
			@Qualifier(AsyncConfig.DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR) Executor chunkExecutor,
			NotificationBatchRunService batchRunService,
			KstDateProvider kstDateProvider
	) {
		this(teamMemberRepository, deviceTokenRepository, notificationService, properties, meterRegistry, chunkExecutor,
				Clock.systemUTC(),
				(ratePerSecond, rampUpSeconds) -> new PushRateLimiter(ratePerSecond, rampUpSeconds, Clock.systemUTC(),
						Thread::sleep),
				Thread::sleep, batchRunService, kstDateProvider);
	}

	/**
	 * 테스트에서 limiter 생성과 재시도 백오프 sleep을 바꿔 끼우려고 둔다. {@code clock}은 limiter 대기 시간 지표에만 쓴다.
	 */
	DailyQuestionOpenedNotificationBatchService(
			TeamMemberRepository teamMemberRepository,
			MemberDeviceTokenRepository deviceTokenRepository,
			NotificationService notificationService,
			DailyQuestionOpenedNotificationProperties properties,
			MeterRegistry meterRegistry,
			Executor chunkExecutor,
			Clock clock,
			RateLimiterFactory rateLimiterFactory,
			PushRateLimiter.Sleeper backoffSleeper,
			NotificationBatchRunService batchRunService,
			KstDateProvider kstDateProvider
	) {
		this.teamMemberRepository = teamMemberRepository;
		this.deviceTokenRepository = deviceTokenRepository;
		this.notificationService = notificationService;
		this.properties = properties;
		this.meterRegistry = meterRegistry;
		this.chunkExecutor = chunkExecutor;
		this.clock = clock;
		this.rateLimiterFactory = rateLimiterFactory;
		this.backoffSleeper = backoffSleeper;
		this.batchRunService = batchRunService;
		this.kstDateProvider = kstDateProvider;
	}

	@Scheduled(
			cron = "#{@'" + DailyQuestionOpenedNotificationProperties.BEAN_NAME + "'.cron()}",
			zone = KstDateProvider.KST_ZONE_ID
	)
	public void sendDailyQuestionOpenedNotifications() {
		if (!notificationService.isPushAvailable()) {
			log.warn("FCM이 설정되지 않아 오늘의 질문 도착 알림 배치를 건너뜁니다. type={}", TYPE);
			return;
		}
		Claim claim = batchRunService.claimOrStart(TYPE, kstDateProvider.today());
		if (!claim.claimed()) {
			logSkipped(claim, false);
			return;
		}
		run(claim);
	}

	/**
	 * 오늘 행이 멈춘 {@code RUNNING}이거나 재개 횟수가 남은 {@code FAILED}면 커서부터 이어 보낸다. 오늘 행이 없으면 아무것도 하지 않는다.
	 * 스케줄러 풀이 1이라 같은 인스턴스의 정시 실행과 겹치지 않는다. 할 일이 없는 경우는 주기마다 반복되므로 debug 로그만 남긴다.
	 * FCM이 설정되지 않았으면 로그 없이 끝낸다. 첫 실행도 기동 {@value #RESUME_INTERVAL_MINUTES}분 뒤라 기동 직후 DB를 읽지 않는다
	 * (heartbeat 30분 판정이 있어 첫 실행을 미뤄도 크래시 뒤 재개까지의 최대 지연은 그대로다).
	 */
	@Scheduled(initialDelay = RESUME_INTERVAL_MINUTES, fixedDelay = RESUME_INTERVAL_MINUTES, timeUnit = TimeUnit.MINUTES)
	public void resumeDailyQuestionOpenedNotifications() {
		if (!notificationService.isPushAvailable()) {
			return;
		}
		Claim claim = batchRunService.claimForResume(TYPE, kstDateProvider.today());
		if (!claim.claimed()) {
			logSkipped(claim, true);
			return;
		}
		run(claim);
	}

	/**
	 * 선점한 실행을 보내고 진행 기록을 끝낸다. 보내는 중 빠져나온 예외는 {@code FAILED}로 바꾼 뒤 같은 객체를 던진다.
	 */
	private void run(Claim claim) {
		Timer.Sample batchSample = Timer.start(meterRegistry);
		RunRecord record = new RunRecord(batchRunService, claim.runId(), claim.resumeCount());
		SendOutcome outcome;
		try {
			outcome = sendFrom(claim, record);
		} catch (RuntimeException | Error e) {
			record.finish(false);
			throw e;
		}
		long elapsedNanos = batchSample.stop(timer(BATCH_DURATION_METRIC));
		if (record.interrupted()) {
			record.finish(false);
			log.warn("Daily question opened notification batch finished with chunks interrupted while waiting for the rate "
					+ "limiter; marked FAILED for resume. runId={}, recipientCount={}, successCount={}, failureCount={}, "
					+ "elapsedMs={}", claim.runId(), outcome.recipientCount(), outcome.run().successCount().sum(),
					outcome.run().failureCount().sum(), Duration.ofNanos(elapsedNanos).toMillis());
			return;
		}
		record.finish(true);

		log.info("Daily question opened notification batch completed. recipientCount={}, successCount={}, failureCount={}, elapsedMs={}",
				outcome.recipientCount(), outcome.run().successCount().sum(), outcome.run().failureCount().sum(),
				Duration.ofNanos(elapsedNanos).toMillis());
	}

	private SendOutcome sendFrom(Claim claim, RunRecord record) {
		long recipientCount = teamMemberRepository.countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		);
		DistributionSummary.builder(RECIPIENTS_METRIC)
				.tag(TYPE_TAG, TYPE.name())
				.register(meterRegistry)
				.record(recipientCount);
		int parallelism = properties.parallelism();
		log.info("Daily question opened notification batch started. runId={}, recipientCount={}, parallelism={}, "
				+ "ratePerSecond={}, rampUpSeconds={}, resumedFromMemberId={}, resumeCount={}", claim.runId(),
				recipientCount, parallelism, properties.ratePerSecond(), properties.rampUpSeconds(),
				claim.resumeFromMemberId(), claim.resumeCount());

		Timer pageTimer = timer(MEMBER_PAGE_DURATION_METRIC);
		BatchRun run = new BatchRun(
				timer(RECIPIENT_QUERY_DURATION_METRIC),
				timer(SEND_DURATION_METRIC),
				sendCounter("success"),
				sendCounter("failure"),
				Counter.builder(PUSH_CALLS_METRIC)
						.tag(TYPE_TAG, TYPE.name())
						.register(meterRegistry),
				payload(),
				rateLimiterFactory.create(properties.ratePerSecond(), properties.rampUpSeconds()),
				timer(RATE_WAIT_DURATION_METRIC),
				retryCounter("quota"),
				retryCounter("server"),
				Counter.builder(PUSH_RETRY_EXHAUSTED_METRIC)
						.tag(TYPE_TAG, TYPE.name())
						.register(meterRegistry),
				new LongAdder(),
				new LongAdder(),
				new AtomicReference<>(),
				record
		);
		int chunkSize = properties.chunkSize();
		Semaphore permits = new Semaphore(parallelism);
		List<CompletableFuture<Void>> chunkFutures = new ArrayList<>();

		try {
			long afterMemberId = claim.resumeFromMemberId();
			while (true) {
				if (shouldStopSubmitting(run)) {
					break;
				}
				Timer.Sample pageSample = Timer.start(meterRegistry);
				// 회원 페이지 조회 실패는 제출을 멈추고, finally에서 넘긴 청크를 모두 기다린 뒤 전파한다(completed 로그 없음).
				List<Long> memberIds = teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
						MemberStatus.ACTIVE,
						TeamMemberStatus.ACTIVE,
						TeamStatus.ACTIVE,
						afterMemberId,
						chunkSize
				);
				pageSample.stop(pageTimer);
				if (memberIds.isEmpty()) {
					break;
				}
				long chunkAfterMemberId = afterMemberId;
				afterMemberId = memberIds.get(memberIds.size() - 1);

				permits.acquireUninterruptibly();
				// 세마포어를 기다리는 동안 끝난 청크가 실패했을 수 있다. 이 페이지는 넘기지 않는다(커서에 등록하기 전이라 건너뛰지 않음).
				if (shouldStopSubmitting(run)) {
					permits.release();
					break;
				}
				// 작업이 끝나기 전에 순서에 넣어야 커서가 이 청크를 건너뛰지 않는다.
				int chunkIndex = run.record().register(afterMemberId);
				boolean submitted = false;
				try {
					CompletableFuture<Void> future = CompletableFuture.runAsync(
							() -> runChunk(memberIds, chunkAfterMemberId, chunkIndex, run, permits), chunkExecutor);
					submitted = true;
					chunkFutures.add(future);
				} finally {
					// 제출이 거부되면(종료 중 TaskRejectedException 등) 작업이 돌지 않아 스스로 놓지 못한다.
					if (!submitted) {
						permits.release();
					}
				}

				if (memberIds.size() < chunkSize) {
					break;
				}
			}
		} finally {
			awaitAll(chunkFutures);
		}
		rethrowChunkFailure(run.chunkFailure().get());
		return new SendOutcome(recipientCount, run);
	}

	/**
	 * 작업 밖으로 빠져나온 예외나 limiter 대기 인터럽트로 끝난 청크가 있으면 새 청크 제출을 멈춘다. 멈출 때 warn 로그를 남긴다.
	 * 인터럽트는 종료 신호일 가능성이 높고, 빠져나온 예외는 배치가 어차피 실패로 끝나므로 남은 회원을 더 보내지 않는다(재개 대상).
	 */
	private static boolean shouldStopSubmitting(BatchRun run) {
		boolean chunkFailed = run.chunkFailure().get() != null;
		boolean interrupted = run.record().interrupted();
		if (!chunkFailed && !interrupted) {
			return false;
		}
		log.warn("Daily question opened notification batch stops submitting new chunks; waiting for submitted chunks. "
				+ "chunkFailed={}, limiterInterrupted={}", chunkFailed, interrupted);
		return true;
	}

	private static void logSkipped(Claim claim, boolean resumeTrigger) {
		switch (claim.outcome()) {
			case LOST_RACE -> log.info("Daily question opened notification batch skipped; another run claimed it first. "
					+ "runId={}, resumeTrigger={}", claim.runId(), resumeTrigger);
			case FAILED_RESUMES_EXHAUSTED -> {
				if (resumeTrigger) {
					log.debug("Daily question opened notification batch not resumed; resumes exhausted. runId={}, "
							+ "resumeCount={}", claim.runId(), claim.resumeCount());
				} else {
					log.warn("Daily question opened notification batch skipped; FAILED and resumes exhausted. runId={}, "
							+ "lastCompletedMemberId={}, resumeCount={}", claim.runId(), claim.resumeFromMemberId(),
							claim.resumeCount());
				}
			}
			default -> {
				if (resumeTrigger) {
					log.debug("Daily question opened notification batch not resumed. outcome={}, runId={}",
							claim.outcome(), claim.runId());
				} else {
					log.info("Daily question opened notification batch skipped. outcome={}, runId={}",
							claim.outcome(), claim.runId());
				}
			}
		}
	}

	/**
	 * 청크 작업 하나. 정상으로 끝나면 커서를 옮긴다(세마포어를 쥔 채). limiter 대기 중 인터럽트를 만났으면 끝난 것으로 치지 않고
	 * 실행에 표시한다. 작업 밖으로 빠져나온 예외는 처음 것만 기록해 배치 스레드가 모든 작업을 기다린 뒤 그대로 던지게 한다
	 * (그 청크는 끝난 것으로 치지 않음). 끝나면 세마포어를 놓는다.
	 */
	private void runChunk(List<Long> memberIds, long chunkAfterMemberId, int chunkIndex, BatchRun run,
			Semaphore permits) {
		try {
			ChunkState chunk = new ChunkState();
			processChunk(memberIds, chunkAfterMemberId, run, chunk);
			if (chunk.limiterInterrupted) {
				run.record().markInterrupted();
				log.warn("Daily question opened notification chunk was interrupted while waiting for the rate limiter; "
						+ "cursor is not advanced past it. afterMemberId={}, chunkMemberCount={}", chunkAfterMemberId,
						memberIds.size());
			} else {
				run.record().complete(chunkIndex);
			}
		} catch (RuntimeException | Error e) {
			run.chunkFailure().compareAndSet(null, e);
			log.error("Daily question opened notification chunk task failed. afterMemberId={}, chunkMemberCount={}",
					chunkAfterMemberId, memberIds.size(), e);
		} finally {
			permits.release();
		}
	}

	private void processChunk(List<Long> memberIds, long chunkAfterMemberId, BatchRun run, ChunkState chunk) {
		Timer.Sample tokenQuerySample = Timer.start(meterRegistry);
		Map<Long, List<DeviceTokenTarget>> tokensByMemberId;
		try {
			tokensByMemberId = deviceTokensByMemberId(memberIds);
		} catch (Exception e) {
			tokenQuerySample.stop(run.tokenQueryTimer());
			run.failure(memberIds.size());
			log.error("Failed to load device tokens for daily question opened notification chunk. "
					+ "afterMemberId={}, chunkMemberCount={}", chunkAfterMemberId, memberIds.size(), e);
			return;
		}
		tokenQuerySample.stop(run.tokenQueryTimer());

		Timer.Sample sendSample = Timer.start(meterRegistry);
		List<PushTarget> bundleTargets = new ArrayList<>();
		List<Long> bundleMemberIds = new ArrayList<>();
		for (Long memberId : memberIds) {
			List<DeviceTokenTarget> deviceTokens = tokensByMemberId.getOrDefault(memberId, List.of());
			if (deviceTokens.isEmpty()) {
				run.success(1);
				continue;
			}
			if (!bundleTargets.isEmpty()
					&& bundleTargets.size() + deviceTokens.size() > PushSender.MAX_TOKENS_PER_SEND) {
				sendBundleAndCount(bundleTargets, bundleMemberIds, run, chunk);
				bundleTargets = new ArrayList<>();
				bundleMemberIds = new ArrayList<>();
			}
			for (DeviceTokenTarget deviceToken : deviceTokens) {
				bundleTargets.add(new PushTarget(memberId, deviceToken.id(), deviceToken.fcmToken()));
			}
			bundleMemberIds.add(memberId);
		}
		if (!bundleTargets.isEmpty()) {
			sendBundleAndCount(bundleTargets, bundleMemberIds, run, chunk);
		}
		sendSample.stop(run.sendTimer());
	}

	private void sendBundleAndCount(List<PushTarget> targets, List<Long> memberIds, BatchRun run, ChunkState chunk) {
		if (sendBundle(targets, memberIds, run, chunk)) {
			run.success(memberIds.size());
		} else {
			run.failure(memberIds.size());
		}
	}

	/**
	 * 묶음 하나를 limiter 허용을 받은 뒤 한 번에 보내고, 재시도할 수 있는 토큰은 {@link #retry}로 다시 보낸다.
	 * 예외는 삼키고 로그만 남긴다.
	 *
	 * @return 첫 호출이 예외 없이 끝나고 재시도 호출도 예외를 던지지 않았으면 true(재시도 소진, 인터럽트로 멈춘 재시도 포함).
	 *         첫 발송 전 대기가 인터럽트되면 보내지 않고 false
	 */
	private boolean sendBundle(List<PushTarget> targets, List<Long> memberIds, BatchRun run, ChunkState chunk) {
		try {
			acquire(run, targets.size());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			chunk.limiterInterrupted = true;
			log.warn("Interrupted while waiting for rate limiter; daily question opened notification bundle not sent. "
					+ "memberCount={}, firstMemberId={}, lastMemberId={}, tokenCount={}", memberIds.size(),
					memberIds.get(0), memberIds.get(memberIds.size() - 1), targets.size());
			return false;
		}
		run.pushCallCounter().increment();
		PushOnlyResult result;
		try {
			result = notificationService.sendPushOnly(targets, run.payload());
		} catch (Exception e) {
			logBundleFailure(memberIds, targets.size(), e);
			return false;
		}
		return retry(result, memberIds, run, chunk);
	}

	/**
	 * 재시도할 수 있는 토큰만 최대 {@code maxRetries}회 다시 보낸다.
	 * 직전 결과에 429가 섞였으면 limiter 전체를 Retry-After(없으면 기본 대기, 상한으로 자름) 동안 멈추고, 아니면 이 스레드에서 지수 백오프로 쉰다.
	 * 재시도를 다 썼을 때 마지막 결과가 429면 다시 보내지 않고 limiter만 같은 방식으로 멈춘다.
	 *
	 * @return 재시도 호출이 예외를 던졌으면 false, 아니면 true
	 */
	private boolean retry(PushOnlyResult firstResult, List<Long> memberIds, BatchRun run, ChunkState chunk) {
		PushOnlyResult result = firstResult;
		List<PushTarget> pending = result.retryTargets();
		for (int attempt = 0; attempt < properties.maxRetries() && !pending.isEmpty(); attempt++) {
			boolean quota = result.quotaExceeded();
			try {
				if (quota) {
					run.limiter().pauseFor(quotaWait(result));
				} else {
					backoffSleeper.sleep(properties.retryInitialBackoff().multipliedBy(1L << attempt));
				}
				acquire(run, pending.size());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				chunk.limiterInterrupted = true;
				run.retryExhaustedCounter().increment(pending.size());
				log.warn("Interrupted while waiting to retry daily question opened notification tokens; giving up. "
						+ "memberCount={}, firstMemberId={}, lastMemberId={}, pendingTokenCount={}, attempt={}",
						memberIds.size(), memberIds.get(0), memberIds.get(memberIds.size() - 1), pending.size(),
						attempt + 1);
				return true;
			}
			(quota ? run.quotaRetryCounter() : run.serverRetryCounter()).increment(pending.size());
			try {
				result = notificationService.sendPushOnly(pending, run.payload());
			} catch (Exception e) {
				logBundleFailure(memberIds, pending.size(), e);
				return false;
			}
			pending = result.retryTargets();
		}
		if (!pending.isEmpty()) {
			if (result.quotaExceeded()) {
				// 다시 보내지 않아도 한도 초과는 전역 상태라 다른 청크가 바로 보내지 않게 멈춘다.
				run.limiter().pauseFor(quotaWait(result));
			}
			run.retryExhaustedCounter().increment(pending.size());
			log.warn("Retries exhausted for daily question opened notification tokens. memberCount={}, "
					+ "firstMemberId={}, lastMemberId={}, exhaustedTokenCount={}, maxRetries={}", memberIds.size(),
					memberIds.get(0), memberIds.get(memberIds.size() - 1), pending.size(), properties.maxRetries());
		}
		return true;
	}

	/**
	 * 429 결과의 limiter 멈춤 시간. Retry-After가 없으면 기본 대기이고, {@code quotaMaxWait}보다 길면 그 값으로 자른다(warn 로그).
	 */
	private Duration quotaWait(PushOnlyResult result) {
		Duration requested = result.retryAfter() != null ? result.retryAfter() : properties.quotaDefaultWait();
		Duration max = properties.quotaMaxWait();
		if (requested.compareTo(max) <= 0) {
			return requested;
		}
		log.warn("Quota wait for daily question opened notification exceeds the cap; capping. requestedSeconds={}, "
				+ "capSeconds={}, fromRetryAfter={}", requested.toSeconds(), max.toSeconds(), result.retryAfter() != null);
		return max;
	}

	/**
	 * limiter 허용을 기다리고, 기다린 시간을 주입한 시계로 재서 남긴다(인터럽트돼도 남긴다).
	 */
	private void acquire(BatchRun run, int tokens) throws InterruptedException {
		Instant waitStartedAt = clock.instant();
		try {
			run.limiter().acquire(tokens);
		} finally {
			run.rateWaitTimer().record(Duration.between(waitStartedAt, clock.instant()));
		}
	}

	private static void logBundleFailure(List<Long> memberIds, int tokenCount, Exception e) {
		log.error("Failed to send daily question opened notification bundle. memberCount={}, firstMemberId={}, "
				+ "lastMemberId={}, tokenCount={}", memberIds.size(), memberIds.get(0),
				memberIds.get(memberIds.size() - 1), tokenCount, e);
	}

	/**
	 * 넘긴 청크 작업이 모두 끝날 때까지 기다린다. 작업은 {@link #runChunk}에서 {@code RuntimeException}과 {@code Error}를
	 * 잡으므로 future는 정상 완료된다.
	 */
	private static void awaitAll(List<CompletableFuture<Void>> futures) {
		CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
	}

	/**
	 * 작업에서 기록한 처음 예외를 새 객체로 감싸지 않고 그대로 던진다.
	 * {@link #runChunk}가 {@code RuntimeException}과 {@code Error}만 기록하므로 둘 중 하나다.
	 */
	private static void rethrowChunkFailure(Throwable failure) {
		if (failure == null) {
			return;
		}
		if (failure instanceof RuntimeException runtimeException) {
			throw runtimeException;
		}
		throw (Error)failure;
	}

	private Map<Long, List<DeviceTokenTarget>> deviceTokensByMemberId(List<Long> memberIds) {
		return deviceTokenRepository.findTokenRowsByMemberIds(memberIds).stream()
				.collect(Collectors.groupingBy(
						DeviceTokenRow::getMemberId,
						Collectors.mapping(
								row -> new DeviceTokenTarget(row.getId(), row.getFcmToken()),
								Collectors.toList()
						)
				));
	}

	private NotificationPayload payload() {
		return NotificationPayload.builder()
				.type(TYPE)
				.title(TITLE)
				.body(BODY)
				.build();
	}

	private Timer timer(String name) {
		return Timer.builder(name)
				.tag(TYPE_TAG, TYPE.name())
				.register(meterRegistry);
	}

	private Counter retryCounter(String reason) {
		return Counter.builder(PUSH_RETRY_METRIC)
				.tag(TYPE_TAG, TYPE.name())
				.tag(REASON_TAG, reason)
				.register(meterRegistry);
	}

	private Counter sendCounter(String result) {
		return Counter.builder(SENDS_METRIC)
				.tag(TYPE_TAG, TYPE.name())
				.tag(RESULT_TAG, result)
				.register(meterRegistry);
	}

	/**
	 * 배치 1회 동안 청크 작업들이 함께 쓰는 지표와 집계. 모두 여러 스레드에서 써도 안전하다.
	 */
	private record BatchRun(
			Timer tokenQueryTimer,
			Timer sendTimer,
			Counter successCounter,
			Counter failureCounter,
			Counter pushCallCounter,
			NotificationPayload payload,
			PushRateLimiter limiter,
			Timer rateWaitTimer,
			Counter quotaRetryCounter,
			Counter serverRetryCounter,
			Counter retryExhaustedCounter,
			LongAdder successCount,
			LongAdder failureCount,
			AtomicReference<Throwable> chunkFailure,
			RunRecord record
	) {

		void success(int memberCount) {
			successCount.add(memberCount);
			successCounter.increment(memberCount);
		}

		void failure(int memberCount) {
			failureCount.add(memberCount);
			failureCounter.increment(memberCount);
		}
	}

	private record SendOutcome(long recipientCount, BatchRun run) {
	}

	/**
	 * 청크 작업 하나의 상태. 한 작업 스레드만 쓴다.
	 */
	private static final class ChunkState {

		/** limiter 대기(첫 acquire, 재시도 대기) 중 인터럽트를 한 번이라도 만났는지. */
		private boolean limiterInterrupted;
	}

	/**
	 * 선점한 실행 하나의 진행 기록 쓰기. 선점 때 확정한 재개 횟수를 실행 토큰으로 들고 커서·종료 UPDATE에 조건으로 넣는다.
	 * <p>
	 * 커서: 제출 순서대로 청크의 마지막 회원 id를 두고, 앞에서부터 연속으로 끝난 구간의 끝까지만 옮긴다. 등록·완료와 커서 UPDATE를
	 * 한 잠금 안에서 해서 UPDATE가 커서 순서대로 나간다. UPDATE 예외는 error 로그만 남긴다(다음 완료가 더 뒤 커서를 쓴다).
	 * <p>
	 * UPDATE가 0행이면 다른 실행이 선점한 것으로 보고 warn 로그를 남긴 뒤, 이 실행은 더 이상 커서·상태를 쓰지 않는다.
	 */
	private static final class RunRecord {

		private final NotificationBatchRunService batchRunService;
		private final Long runId;
		private final int claimedResumeCount;
		private final List<Long> lastMemberIds = new ArrayList<>();
		private final BitSet completed = new BitSet();
		/** 앞에서부터 연속으로 끝난 청크 수. */
		private int completedPrefix;
		private boolean interrupted;
		private boolean ownershipLost;

		private RunRecord(NotificationBatchRunService batchRunService, Long runId, int claimedResumeCount) {
			this.batchRunService = batchRunService;
			this.runId = runId;
			this.claimedResumeCount = claimedResumeCount;
		}

		/**
		 * @return 제출 순번
		 */
		synchronized int register(long lastMemberId) {
			lastMemberIds.add(lastMemberId);
			return lastMemberIds.size() - 1;
		}

		synchronized void complete(int chunkIndex) {
			completed.set(chunkIndex);
			int before = completedPrefix;
			while (completedPrefix < lastMemberIds.size() && completed.get(completedPrefix)) {
				completedPrefix++;
			}
			if (completedPrefix == before || ownershipLost) {
				return;
			}
			long cursor = lastMemberIds.get(completedPrefix - 1);
			try {
				if (!batchRunService.advanceCursor(runId, claimedResumeCount, cursor)) {
					lose("advance cursor");
				}
			} catch (RuntimeException e) {
				log.error("Failed to advance daily question opened notification batch cursor; continuing. runId={}, "
						+ "lastCompletedMemberId={}", runId, cursor, e);
			}
		}

		synchronized void markInterrupted() {
			interrupted = true;
		}

		synchronized boolean interrupted() {
			return interrupted;
		}

		/**
		 * 상태를 {@code COMPLETED}(completed=true) 또는 {@code FAILED}로 바꾼다. 예외는 error 로그만 남긴다.
		 */
		synchronized void finish(boolean success) {
			String status = success ? "COMPLETED" : "FAILED";
			if (ownershipLost) {
				log.warn("Daily question opened notification batch run was claimed by another run; not marking {}. "
						+ "runId={}, claimedResumeCount={}", status, runId, claimedResumeCount);
				return;
			}
			try {
				boolean updated = success
						? batchRunService.markCompleted(runId, claimedResumeCount)
						: batchRunService.markFailed(runId, claimedResumeCount);
				if (!updated) {
					lose("mark " + status);
				}
			} catch (RuntimeException e) {
				log.error("Failed to mark daily question opened notification batch run {}. runId={}", status, runId, e);
			}
		}

		private void lose(String action) {
			ownershipLost = true;
			log.warn("Daily question opened notification batch run row was not updated on {}; another run claimed it "
					+ "(or the row is gone). This run stops writing progress. runId={}, claimedResumeCount={}", action,
					runId, claimedResumeCount);
		}
	}

	/**
	 * 배치 실행마다 새 {@link PushRateLimiter}를 만든다. 테스트에서 limiter를 mock으로 바꿔 끼우려고 둔다.
	 */
	@FunctionalInterface
	interface RateLimiterFactory {

		PushRateLimiter create(int ratePerSecond, int rampUpSeconds);
	}
}
