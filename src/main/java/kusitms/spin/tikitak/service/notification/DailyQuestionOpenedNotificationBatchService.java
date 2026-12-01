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
import kusitms.spin.tikitak.service.notification.NotificationPersistService.DeviceTokenTarget;
import kusitms.spin.tikitak.service.notification.NotificationService.PushTarget;
import kusitms.spin.tikitak.service.notification.push.PushSender;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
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
 * 토큰이 없는 회원은 발송 없이 success다. 발송 호출 수는 {@code push.calls} 지표로 묶음마다 1씩 센다(예외가 나도 센다).
 * <p>
 * 키셋 페이지 조회는 배치 스레드에서 순서대로 한다. 청크마다 "토큰 조회 + 묶음 발송"을 작업 하나로 만들어 전용 executor에 넘기고,
 * 세마포어로 진행 중인 청크를 병렬도 이하로 막는다. 청크 사이 발송 순서는 정해지지 않고, 청크 안 묶음 순서는 그대로다.
 * 모든 청크 작업이 끝난 뒤 반환한다. 페이지 조회 실패·제출 거부는 제출을 멈추고 넘긴 작업을 모두 기다린 뒤 원래 예외를 던진다.
 * 작업 밖으로 빠져나온 예외(작업 안 {@code catch (Exception)}에 안 걸리는 {@code Error} 등)는 모든 작업을 기다린 뒤 처음 것을 그대로 던진다.
 * <p>
 * 트랜잭션을 걸지 않는다(sendPushOnly의 NOT_SUPPORTED가 바깥 트랜잭션을 중단만 해서 배치 내내 커넥션을 잡게 됨).
 * 조회는 리포지토리 기본 readOnly 트랜잭션으로 각각 짧게 끝난다.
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

	private static final String TITLE = "오늘의 질문이 도착했어요";
	private static final String BODY = "팀원들과 오늘의 질문에 답해 보세요.";

	private static final NotificationType TYPE = NotificationType.DAILY_QUESTION_OPENED;
	private static final String TYPE_TAG = "type";
	private static final String RESULT_TAG = "result";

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

	/**
	 * {@code lombok.config}가 없어 {@code @RequiredArgsConstructor}가 필드의 {@code @Qualifier}를 생성자로 복사하지 않으므로 직접 쓴다.
	 */
	public DailyQuestionOpenedNotificationBatchService(
			TeamMemberRepository teamMemberRepository,
			MemberDeviceTokenRepository deviceTokenRepository,
			NotificationService notificationService,
			DailyQuestionOpenedNotificationProperties properties,
			MeterRegistry meterRegistry,
			@Qualifier(AsyncConfig.DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR) Executor chunkExecutor
	) {
		this.teamMemberRepository = teamMemberRepository;
		this.deviceTokenRepository = deviceTokenRepository;
		this.notificationService = notificationService;
		this.properties = properties;
		this.meterRegistry = meterRegistry;
		this.chunkExecutor = chunkExecutor;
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

		Timer.Sample batchSample = Timer.start(meterRegistry);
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
		log.info("Daily question opened notification batch started. recipientCount={}, parallelism={}",
				recipientCount, parallelism);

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
				new LongAdder(),
				new LongAdder(),
				new AtomicReference<>()
		);
		int chunkSize = properties.chunkSize();
		Semaphore permits = new Semaphore(parallelism);
		List<CompletableFuture<Void>> chunkFutures = new ArrayList<>();

		try {
			long afterMemberId = FIRST_AFTER_MEMBER_ID;
			while (true) {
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
				boolean submitted = false;
				try {
					CompletableFuture<Void> future = CompletableFuture.runAsync(
							() -> runChunk(memberIds, chunkAfterMemberId, run, permits), chunkExecutor);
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

		long elapsedNanos = batchSample.stop(timer(BATCH_DURATION_METRIC));

		log.info("Daily question opened notification batch completed. recipientCount={}, successCount={}, failureCount={}, elapsedMs={}",
				recipientCount, run.successCount().sum(), run.failureCount().sum(), Duration.ofNanos(elapsedNanos).toMillis());
	}

	/**
	 * 청크 작업 하나. 작업 밖으로 빠져나온 예외는 처음 것만 기록해 배치 스레드가 모든 작업을 기다린 뒤 그대로 던지게 한다.
	 * 끝나면 세마포어를 놓는다.
	 */
	private void runChunk(List<Long> memberIds, long chunkAfterMemberId, BatchRun run, Semaphore permits) {
		try {
			processChunk(memberIds, chunkAfterMemberId, run);
		} catch (RuntimeException | Error e) {
			run.chunkFailure().compareAndSet(null, e);
			log.error("Daily question opened notification chunk task failed. afterMemberId={}, chunkMemberCount={}",
					chunkAfterMemberId, memberIds.size(), e);
		} finally {
			permits.release();
		}
	}

	private void processChunk(List<Long> memberIds, long chunkAfterMemberId, BatchRun run) {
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
				sendBundleAndCount(bundleTargets, bundleMemberIds, run);
				bundleTargets = new ArrayList<>();
				bundleMemberIds = new ArrayList<>();
			}
			for (DeviceTokenTarget deviceToken : deviceTokens) {
				bundleTargets.add(new PushTarget(memberId, deviceToken.id(), deviceToken.fcmToken()));
			}
			bundleMemberIds.add(memberId);
		}
		if (!bundleTargets.isEmpty()) {
			sendBundleAndCount(bundleTargets, bundleMemberIds, run);
		}
		sendSample.stop(run.sendTimer());
	}

	private void sendBundleAndCount(List<PushTarget> targets, List<Long> memberIds, BatchRun run) {
		if (sendBundle(targets, memberIds, run.payload(), run.pushCallCounter())) {
			run.success(memberIds.size());
		} else {
			run.failure(memberIds.size());
		}
	}

	/**
	 * 묶음 하나를 한 번에 보낸다. 예외는 삼키고 로그만 남긴다.
	 *
	 * @return 예외 없이 끝났으면 true
	 */
	private boolean sendBundle(List<PushTarget> targets, List<Long> memberIds, NotificationPayload payload,
			Counter pushCallCounter) {
		pushCallCounter.increment();
		try {
			notificationService.sendPushOnly(targets, payload);
			return true;
		} catch (Exception e) {
			log.error("Failed to send daily question opened notification bundle. memberCount={}, firstMemberId={}, "
					+ "lastMemberId={}, tokenCount={}", memberIds.size(), memberIds.get(0),
					memberIds.get(memberIds.size() - 1), targets.size(), e);
			return false;
		}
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
			LongAdder successCount,
			LongAdder failureCount,
			AtomicReference<Throwable> chunkFailure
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
}
