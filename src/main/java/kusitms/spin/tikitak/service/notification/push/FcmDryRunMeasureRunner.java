package kusitms.spin.tikitak.service.notification.push;

import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import com.google.firebase.messaging.SendResponse;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.global.config.FcmDryRunConfig;
import kusitms.spin.tikitak.global.config.FcmDryRunProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 실제 FCM에 {@code sendEach(messages, dryRun=true)}로 묶음을 보내 묶음당 시간과 초당 처리량을 잰다(#252).
 * {@code fcm-dryrun.run-on-startup=true}일 때만 기동 직후 별도 스레드 하나에서 한 번 실행한다.
 * <ul>
 *   <li>dryRun은 코드에 {@code true}로 고정한다. {@link FcmPushSender}·{@code NotificationService}를 거치지 않으므로
 *   결과가 DB 토큰 정리 등에 쓰이지 않는다.</li>
 *   <li>{@link PushSender}를 구현하지 않는다(발송 경로의 빈 선택에 끼지 않음).</li>
 *   <li>단계: warmup(가짜 1묶음) → measure(가짜 {@code bundles}묶음, 동시 {@code concurrency}) →
 *   compare(실제 토큰이 있을 때만, 가짜 1 → 실제 1 → 가짜 1. index 1이 실제 토큰 묶음) →
 *   probe({@code probe-count} > 0일 때만, 가짜 토큰 1개짜리 묶음을 순차로).</li>
 *   <li>{@code real-token-measure=true}면 measure·probe 단계를 실제 토큰으로 보낸다. warmup은 첫 호출 비용을 따로 보려고
 *   가짜 그대로, compare는 그대로다. 묶음·단계 로그의 {@code token=} 칸이 토큰 종류(fake|real, compare 요약은 mixed)다.</li>
 *   <li>한도 브레이크: 어느 묶음 응답이든 {@link MessagingErrorCode#QUOTA_EXCEEDED}가 1건 이상이면 이후 새 {@code sendEach}를
 *   부르지 않는다. 동시 풀에서 아직 시작하지 않은 묶음은 호출 전에 건너뛰고(로그·집계 제외), 이미 보내는 중인 묶음은 끝까지 기다린다.
 *   그 단계 요약은 실제로 보낸 묶음만으로 남기고, 이후 단계는 실행하지 않으며, finished 대신 stopped warn 로그를 남긴다.</li>
 *   <li>처리량은 단계 메시지 수 ÷ 그 단계의 첫 묶음 시작부터 마지막 묶음 끝까지의 벽시계 시간이다.</li>
 *   <li>실제 토큰은 로그에 앞 6자·뒤 4자만 남긴다. 메시지 객체와 토큰별 오류 메시지는 로그에 남기지 않는다.</li>
 * </ul>
 */
@Slf4j
@Component
@Profile(FcmDryRunConfig.PROFILE)
public class FcmDryRunMeasureRunner implements ApplicationRunner {

	/** dry run 고정. 설정으로 바꿀 수 없다. */
	static final boolean DRY_RUN = true;

	static final String PHASE_WARMUP = "warmup";
	static final String PHASE_MEASURE = "measure";
	static final String PHASE_COMPARE = "compare";
	static final String PHASE_PROBE = "probe";

	static final String TOKEN_FAKE = "fake";
	static final String TOKEN_REAL = "real";
	/** compare 단계 요약의 토큰 종류(가짜·실제 묶음이 섞임). 묶음 줄에는 묶음마다 fake/real을 쓴다. */
	static final String TOKEN_MIXED = "mixed";

	static final String UNKNOWN_ERROR_CODE = "UNKNOWN";

	/** 질문 도착 알림 배치({@code DailyQuestionOpenedNotificationBatchService})와 같은 문구. 배치의 상수가 private이라 옮겨 적는다. */
	static final String TITLE = "오늘의 질문이 도착했어요";
	static final String BODY = "팀원들과 오늘의 질문에 답해 보세요.";
	static final String TYPE_KEY = "type";

	private static final String TOKEN_ALPHABET =
			"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
	private static final int TOKEN_HEAD_LENGTH = 22;
	private static final String TOKEN_INFIX = ":APA91b";
	private static final int TOKEN_TAIL_LENGTH = 134;

	private static final String MEASURE_THREAD_NAME = "fcm-dryrun-measure";
	private static final String SEND_THREAD_PREFIX = "fcm-dryrun-send-";
	/** 단계가 예외로 끝날 때 이미 보내는 중인 묶음이 끝나기를 기다리는 최대 시간. */
	static final long SEND_POOL_TERMINATION_TIMEOUT_SECONDS = 30;

	private final FcmDryRunProperties properties;
	private final Optional<FirebaseMessaging> firebaseMessaging;
	private final Executor launcher;

	@Autowired
	public FcmDryRunMeasureRunner(FcmDryRunProperties properties, Optional<FirebaseMessaging> firebaseMessaging) {
		this(properties, firebaseMessaging, FcmDryRunMeasureRunner::startMeasureThread);
	}

	/**
	 * @param launcher 측정 전체를 실행할 곳. 운영 코드는 새 스레드 하나, 테스트는 호출 스레드에서 바로 실행한다
	 */
	FcmDryRunMeasureRunner(FcmDryRunProperties properties, Optional<FirebaseMessaging> firebaseMessaging,
			Executor launcher) {
		this.properties = properties;
		this.firebaseMessaging = firebaseMessaging;
		this.launcher = launcher;
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!properties.runOnStartup()) {
			log.info("FCM dry run measurement is not run on startup.");
			return;
		}
		if (firebaseMessaging.isEmpty()) {
			log.warn("FCM dry run measurement skipped: FirebaseMessaging bean is not available.");
			return;
		}
		FirebaseMessaging messaging = firebaseMessaging.get();
		launcher.execute(() -> measure(messaging));
	}

	void measure(FirebaseMessaging messaging) {
		log.info("FCM dry run measurement started dryRun={} bundles={} bundleSize={} concurrency={} probeCount={} "
						+ "realToken={} realTokenMeasure={}",
				DRY_RUN, properties.bundles(), properties.bundleSize(), properties.concurrency(),
				properties.probeCount(), FcmDryRunProperties.mask(properties.realToken()),
				properties.realTokenMeasure());
		QuotaBreak quota = new QuotaBreak();
		try {
			int bundleSize = properties.bundleSize();
			boolean realMeasure = properties.realTokenMeasure();

			runPhase(messaging, PHASE_WARMUP, TOKEN_FAKE, List.of(fakeBundle(bundleSize)), 1, quota);
			if (quota.logStoppedIfTripped()) {
				return;
			}

			List<Bundle> measureBundles = new ArrayList<>(properties.bundles());
			for (int i = 0; i < properties.bundles(); i++) {
				measureBundles.add(realMeasure ? realBundle(bundleSize) : fakeBundle(bundleSize));
			}
			runPhase(messaging, PHASE_MEASURE, tokenKind(realMeasure), measureBundles, properties.concurrency(), quota);
			if (quota.logStoppedIfTripped()) {
				return;
			}

			if (properties.hasRealToken()) {
				runPhase(messaging, PHASE_COMPARE, TOKEN_MIXED,
						List.of(fakeBundle(bundleSize), realBundle(bundleSize), fakeBundle(bundleSize)), 1, quota);
				if (quota.logStoppedIfTripped()) {
					return;
				}
			}

			if (properties.probeCount() > 0) {
				List<Bundle> probeBundles = new ArrayList<>(properties.probeCount());
				for (int i = 0; i < properties.probeCount(); i++) {
					probeBundles.add(realMeasure ? realBundle(1) : fakeBundle(1));
				}
				runPhase(messaging, PHASE_PROBE, tokenKind(realMeasure), probeBundles, 1, quota);
				if (quota.logStoppedIfTripped()) {
					return;
				}
			}
			log.info("FCM dry run measurement finished.");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			log.error("FCM dry run measurement failed", e);
		} catch (Exception e) {
			log.error("FCM dry run measurement failed", e);
		}
	}

	/**
	 * 묶음을 보내고 묶음마다, 단계 끝에 한 번 로그를 남긴다. 메시지는 호출 전에 모두 만들어 두므로 시간에 들어가지 않는다.
	 * measure 단계는 {@code concurrency}개 스레드의 전용 고정 풀에서 보내고(1이어도 풀 사용), 다른 단계는 호출 스레드에서 순서대로 보낸다.
	 * 풀은 단계가 끝나면 닫고, 예외로 끝나면 보내는 중인 묶음이 끝나기를 최대 30초 기다린다. 한도 브레이크가 걸린 뒤 시작하려던 묶음은 보내지 않고 로그·집계에서 뺀다.
	 *
	 * @param summaryToken 단계 요약 줄의 토큰 종류(fake|real|mixed)
	 */
	private void runPhase(FirebaseMessaging messaging, String phase, String summaryToken, List<Bundle> bundles,
			int concurrency, QuotaBreak quota) throws Exception {
		long phaseStart = System.nanoTime();
		List<BundleTiming> timings = new ArrayList<>(bundles.size());
		if (!PHASE_MEASURE.equals(phase)) {
			for (int i = 0; i < bundles.size(); i++) {
				BundleTiming timing = sendBundle(messaging, phase, i, bundles.get(i), concurrency, phaseStart, quota);
				if (timing == null) {
					break;
				}
				timings.add(timing);
			}
		} else {
			ExecutorService pool = Executors.newFixedThreadPool(concurrency, sendThreadFactory());
			try {
				List<Future<BundleTiming>> futures = new ArrayList<>(bundles.size());
				for (int i = 0; i < bundles.size(); i++) {
					int index = i;
					futures.add(pool.submit(() -> sendBundle(messaging, phase, index, bundles.get(index), concurrency,
							phaseStart, quota)));
				}
				for (Future<BundleTiming> future : futures) {
					BundleTiming timing = unwrap(future);
					if (timing != null) {
						timings.add(timing);
					}
				}
			} finally {
				pool.shutdownNow();
				awaitSendPoolTermination(pool, phase);
			}
		}
		logPhaseSummary(phase, summaryToken, timings);
	}

	/**
	 * 풀을 닫은 뒤 이미 보내는 중인 묶음이 끝나기를 최대 {@link #SEND_POOL_TERMINATION_TIMEOUT_SECONDS}초 기다린다.
	 * 단계가 예외로 끝날 때 failed 로그가 실행 중 묶음보다 먼저 남지 않게 한다. 원래 예외를 덮지 않도록 여기서는 던지지 않는다.
	 */
	private static void awaitSendPoolTermination(ExecutorService pool, String phase) {
		try {
			if (!pool.awaitTermination(SEND_POOL_TERMINATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				log.warn("FCM dry run send pool did not terminate within {}s phase={}",
						SEND_POOL_TERMINATION_TIMEOUT_SECONDS, phase);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * @return 보낸 묶음의 시간. 한도 브레이크가 이미 걸려 있어 보내지 않았으면 null
	 */
	private BundleTiming sendBundle(FirebaseMessaging messaging, String phase, int index, Bundle bundle,
			int concurrency, long phaseStart, QuotaBreak quota) throws FirebaseMessagingException {
		if (quota.tripped()) {
			return null;
		}
		List<Message> messages = bundle.messages();
		long start = System.nanoTime();
		BatchResponse response = messaging.sendEach(messages, DRY_RUN);
		long end = System.nanoTime();

		int success = 0;
		int failure = 0;
		Map<String, Integer> errors = new TreeMap<>();
		for (SendResponse sendResponse : response.getResponses()) {
			if (sendResponse.isSuccessful()) {
				success++;
				continue;
			}
			failure++;
			errors.merge(errorCodeName(sendResponse.getException()), 1, Integer::sum);
		}
		log.info("FCM dry run bundle phase={} token={} index={} size={} concurrency={} offsetMs={} elapsedMs={} "
						+ "success={} failure={} errors={}",
				phase, bundle.tokenKind(), index, messages.size(), concurrency, toMillis(start - phaseStart),
				toMillis(end - start), success, failure, formatErrors(errors));
		if (errors.containsKey(MessagingErrorCode.QUOTA_EXCEEDED.name())) {
			quota.trip(phase, index);
		}
		return new BundleTiming(start, end, messages.size());
	}

	private static void logPhaseSummary(String phase, String token, List<BundleTiming> timings) {
		long firstStart = timings.stream().mapToLong(BundleTiming::startNanos).min().orElse(0L);
		long lastEnd = timings.stream().mapToLong(BundleTiming::endNanos).max().orElse(0L);
		long wallNanos = Math.max(lastEnd - firstStart, 0L);
		int messages = timings.stream().mapToInt(BundleTiming::size).sum();
		log.info("FCM dry run phase summary phase={} token={} bundles={} messages={} wallMs={} throughputPerSec={}",
				phase, token, timings.size(), messages, toMillis(wallNanos), throughputPerSec(messages, wallNanos));
	}

	/**
	 * @return 초당 메시지 수(소수 1자리). 벽시계 시간이 0이면(mock 등) 0.0
	 */
	static String throughputPerSec(int messages, long wallNanos) {
		double perSec = wallNanos <= 0 ? 0.0 : messages * (double)TimeUnit.SECONDS.toNanos(1) / wallNanos;
		return String.format(Locale.ROOT, "%.1f", perSec);
	}

	/** 오류 코드별 개수를 {@code {CODE=n,CODE=n}}(코드 이름순, 쉼표 뒤 공백 없음)으로 쓴다. 없으면 {@code {}}. */
	static String formatErrors(Map<String, Integer> errors) {
		return errors.entrySet().stream()
				.map(entry -> entry.getKey() + "=" + entry.getValue())
				.collect(Collectors.joining(",", "{", "}"));
	}

	private static String errorCodeName(FirebaseMessagingException exception) {
		MessagingErrorCode code = exception == null ? null : exception.getMessagingErrorCode();
		return code == null ? UNKNOWN_ERROR_CODE : code.name();
	}

	private static Bundle fakeBundle(int size) {
		List<Message> messages = new ArrayList<>(size);
		for (int i = 0; i < size; i++) {
			messages.add(toMessage(fakeToken()));
		}
		return new Bundle(TOKEN_FAKE, List.copyOf(messages));
	}

	/** 실제 토큰 하나를 {@code size}번 담은 묶음. */
	private Bundle realBundle(int size) {
		return new Bundle(TOKEN_REAL, List.copyOf(Collections.nCopies(size, toMessage(properties.realToken()))));
	}

	private static String tokenKind(boolean real) {
		return real ? TOKEN_REAL : TOKEN_FAKE;
	}

	/** 질문 도착 알림 배치와 같은 모양(notification title/body, data type)의 메시지. */
	static Message toMessage(String token) {
		return Message.builder()
				.setToken(token)
				.setNotification(Notification.builder()
						.setTitle(TITLE)
						.setBody(BODY)
						.build())
				.putData(TYPE_KEY, NotificationType.DAILY_QUESTION_OPENED.name())
				.build();
	}

	/** 실제 FCM 등록 토큰 모양({@code <22자>:APA91b<134자>}, 영숫자·{@code -}·{@code _})의 무작위 토큰. */
	static String fakeToken() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		StringBuilder token = new StringBuilder(TOKEN_HEAD_LENGTH + TOKEN_INFIX.length() + TOKEN_TAIL_LENGTH);
		appendRandom(token, random, TOKEN_HEAD_LENGTH);
		token.append(TOKEN_INFIX);
		appendRandom(token, random, TOKEN_TAIL_LENGTH);
		return token.toString();
	}

	private static void appendRandom(StringBuilder builder, ThreadLocalRandom random, int length) {
		for (int i = 0; i < length; i++) {
			builder.append(TOKEN_ALPHABET.charAt(random.nextInt(TOKEN_ALPHABET.length())));
		}
	}

	private static BundleTiming unwrap(Future<BundleTiming> future) throws Exception {
		try {
			return future.get();
		} catch (ExecutionException e) {
			if (e.getCause() instanceof Exception cause) {
				throw cause;
			}
			throw e;
		}
	}

	private static long toMillis(long nanos) {
		return TimeUnit.NANOSECONDS.toMillis(nanos);
	}

	private static ThreadFactory sendThreadFactory() {
		AtomicInteger sequence = new AtomicInteger();
		return task -> {
			Thread thread = new Thread(task, SEND_THREAD_PREFIX + sequence.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		};
	}

	private static void startMeasureThread(Runnable task) {
		Thread thread = new Thread(task, MEASURE_THREAD_NAME);
		thread.setDaemon(true);
		thread.start();
	}

	private record BundleTiming(long startNanos, long endNanos, int size) {
	}

	/** 보낼 메시지와 토큰 종류(fake|real). */
	private record Bundle(String tokenKind, List<Message> messages) {
	}

	/**
	 * 한 번의 측정 실행 동안의 한도 브레이크 상태. 처음 {@code QUOTA_EXCEEDED}를 받은 묶음의 단계·index를 남긴다.
	 * 동시 풀 스레드가 함께 보므로 플래그는 원자적으로 바꾼다.
	 */
	private static final class QuotaBreak {

		private final AtomicBoolean tripped = new AtomicBoolean();
		private volatile String phase;
		private volatile int index;

		boolean tripped() {
			return tripped.get();
		}

		void trip(String phase, int index) {
			if (tripped.compareAndSet(false, true)) {
				this.phase = phase;
				this.index = index;
			}
		}

		/**
		 * 단계가 끝난 뒤(진행 중이던 묶음이 모두 끝나고 요약까지 남긴 뒤) 부른다.
		 *
		 * @return 브레이크가 걸렸으면 stopped 로그를 남기고 true
		 */
		boolean logStoppedIfTripped() {
			if (!tripped.get()) {
				return false;
			}
			log.warn("FCM dry run measurement stopped: QUOTA_EXCEEDED phase={} index={}", phase, index);
			return true;
		}
	}
}
