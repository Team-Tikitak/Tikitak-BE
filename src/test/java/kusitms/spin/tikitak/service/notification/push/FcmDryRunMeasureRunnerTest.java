package kusitms.spin.tikitak.service.notification.push;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import com.google.firebase.messaging.SendResponse;
import kusitms.spin.tikitak.global.config.FcmDryRunProperties;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * mock {@link FirebaseMessaging}으로 측정 실행기를 돌린다. 측정은 호출 스레드에서 바로 실행되도록 launcher를 {@code Runnable::run}으로
 * 넣어서, {@code run()}이 끝난 시점에 모든 호출이 끝나 있다.
 */
class FcmDryRunMeasureRunnerTest extends UnitTest {

	private static final String REAL_TOKEN =
			"realTk_0123456789abcdefghij:APA91bREALREALREALREALREALREALREALREALREALREALREALREALREALREAL_TAIL";
	private static final Pattern FAKE_TOKEN = Pattern.compile("^[A-Za-z0-9_-]{22}:APA91b[A-Za-z0-9_-]{134}$");

	private final FirebaseMessaging firebaseMessaging = mock(FirebaseMessaging.class);
	private final Logger logger = (Logger)LoggerFactory.getLogger(FcmDryRunMeasureRunner.class);
	private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

	@BeforeEach
	void attachAppender() {
		appender.start();
		logger.addAppender(appender);
	}

	@AfterEach
	void detachAppender() {
		logger.detachAppender(appender);
	}

	@Test
	@DisplayName("실제 토큰이 없으면 호출 수는 warmup 1 + bundles + probe-count이고, 모두 dryRun=true 2인자 오버로드다")
	void sendsOnlyDryRunWithoutRealToken() throws Exception {
		givenAllSuccess();

		run(properties(5, 500, 1, 2, null));

		List<List<Message>> calls = captureCalls(1 + 5 + 2);
		assertThat(calls).allSatisfy(messages -> assertThat(messages).hasSizeLessThanOrEqualTo(500));
		assertThat(calls.subList(0, 6)).allSatisfy(messages -> assertThat(messages).hasSize(500));
		assertThat(calls.subList(6, 8)).allSatisfy(messages -> assertThat(messages).hasSize(1));
		assertThat(calls).flatExtracting(messages -> messages)
				.allSatisfy(message -> assertThat(token(message)).matches(FAKE_TOKEN));
		assertThat(phaseSummaries()).containsExactly("warmup", "measure", "probe");
		assertThat(messagesContaining("FCM dry run bundle phase=compare")).isEmpty();
		assertThat(messagesContaining("FCM dry run measurement finished.")).hasSize(1);
		assertThat(messagesContaining("FCM dry run measurement failed")).isEmpty();
	}

	@Test
	@DisplayName("실제 토큰이 있으면 compare 3묶음이 더해지고, 그 토큰만 담은 bundle-size개 묶음이 정확히 1번이다")
	void sendsRealTokenBundleExactlyOnce() throws Exception {
		givenAllSuccess();

		run(properties(3, 200, 1, 1, REAL_TOKEN));

		List<List<Message>> calls = captureCalls(1 + 3 + 3 + 1);
		assertThat(calls).allSatisfy(messages -> assertThat(messages).hasSizeLessThanOrEqualTo(500));
		List<List<Message>> realBundles = calls.stream()
				.filter(messages -> messages.stream().allMatch(message -> REAL_TOKEN.equals(token(message))))
				.toList();
		assertThat(realBundles).singleElement().satisfies(messages -> assertThat(messages).hasSize(200));
		long realTokenMessages = calls.stream()
				.flatMap(List::stream)
				.filter(message -> REAL_TOKEN.equals(token(message)))
				.count();
		assertThat(realTokenMessages).isEqualTo(200);
		// compare는 measure 다음, 가짜 1 → 실제 1 → 가짜 1 순서다
		assertThat(calls.get(5)).isSameAs(realBundles.get(0));
		assertThat(phaseSummaries()).containsExactly("warmup", "measure", "compare", "probe");
		// real-token-measure=false면 compare 가운데 묶음만 real이고, measure·probe는 fake다
		assertThat(messagesContaining("FCM dry run bundle phase=compare token=")).containsExactly(
				messagesContaining("FCM dry run bundle phase=compare token=fake index=0 ").get(0),
				messagesContaining("FCM dry run bundle phase=compare token=real index=1 ").get(0),
				messagesContaining("FCM dry run bundle phase=compare token=fake index=2 ").get(0));
		assertThat(messagesContaining("FCM dry run phase summary phase=compare token=mixed bundles=3 ")).hasSize(1);
		assertThat(messagesContaining("FCM dry run phase summary phase=measure token=fake ")).hasSize(1);
		assertThat(messagesContaining("FCM dry run phase summary phase=probe token=fake ")).hasSize(1);
	}

	@Test
	@DisplayName("real-token-measure=true면 measure·probe 호출 메시지는 모두 실제 토큰이고, warmup은 가짜 토큰이다")
	void sendsRealTokenInMeasureAndProbeWhenRealTokenMeasure() throws Exception {
		givenAllSuccess();

		run(properties(3, 200, 1, 2, REAL_TOKEN, true));

		// warmup 1 + measure 3 + compare 3 + probe 2
		List<List<Message>> calls = captureCalls(1 + 3 + 3 + 2);
		assertThat(calls.get(0)).hasSize(200)
				.allSatisfy(message -> assertThat(token(message)).matches(FAKE_TOKEN));
		assertThat(calls.subList(1, 4)).allSatisfy(messages -> assertThat(messages).hasSize(200)
				.allSatisfy(message -> assertThat(token(message)).isEqualTo(REAL_TOKEN)));
		// compare는 기존대로 가짜 → 실제 → 가짜
		assertThat(calls.get(4)).allSatisfy(message -> assertThat(token(message)).matches(FAKE_TOKEN));
		assertThat(calls.get(5)).allSatisfy(message -> assertThat(token(message)).isEqualTo(REAL_TOKEN));
		assertThat(calls.get(6)).allSatisfy(message -> assertThat(token(message)).matches(FAKE_TOKEN));
		assertThat(calls.subList(7, 9)).allSatisfy(messages -> assertThat(messages).singleElement()
				.satisfies(message -> assertThat(token(message)).isEqualTo(REAL_TOKEN)));

		assertThat(messagesContaining("FCM dry run bundle phase=warmup token=fake index=0 ")).hasSize(1);
		assertThat(messagesContaining("FCM dry run bundle phase=measure ")).hasSize(3)
				.allSatisfy(text -> assertThat(text).startsWith("FCM dry run bundle phase=measure token=real "));
		assertThat(messagesContaining("FCM dry run bundle phase=probe ")).hasSize(2)
				.allSatisfy(text -> assertThat(text).startsWith("FCM dry run bundle phase=probe token=real "));
		assertThat(messagesContaining("FCM dry run phase summary phase=warmup token=fake ")).hasSize(1);
		assertThat(messagesContaining("FCM dry run phase summary phase=measure token=real bundles=3 messages=600 "))
				.hasSize(1);
		assertThat(messagesContaining("FCM dry run phase summary phase=compare token=mixed ")).hasSize(1);
		assertThat(messagesContaining("FCM dry run phase summary phase=probe token=real bundles=2 messages=2 "))
				.hasSize(1);
		assertThat(messagesContaining("FCM dry run measurement started")).singleElement()
				.satisfies(text -> assertThat(text).contains("realTokenMeasure=true"));
		assertThat(messagesContaining("FCM dry run measurement finished.")).hasSize(1);
	}

	@Test
	@DisplayName("순차: QUOTA_EXCEEDED가 온 묶음 뒤로 sendEach를 부르지 않고, 이후 단계 없이 stopped warn 로그로 끝난다")
	void stopsAfterQuotaExceededSequentially() throws Exception {
		AtomicInteger callCount = new AtomicInteger();
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenAnswer(invocation -> {
			List<Message> messages = invocation.getArgument(0);
			// 3번째 호출 = measure index 1
			boolean quota = callCount.getAndIncrement() == 2;
			List<SendResponse> responses = new ArrayList<>();
			for (int i = 0; i < messages.size(); i++) {
				responses.add(quota && i == 0 ? failed(MessagingErrorCode.QUOTA_EXCEEDED) : success());
			}
			return batchResponse(responses);
		});

		run(properties(5, 10, 1, 3, REAL_TOKEN));

		captureCalls(3);
		assertThat(messagesContaining("FCM dry run bundle phase=measure ")).hasSize(2);
		assertThat(messagesContaining("FCM dry run bundle phase=measure token=fake index=1 ")).singleElement()
				.satisfies(text -> assertThat(text).endsWith("errors={QUOTA_EXCEEDED=1}"));
		assertThat(phaseSummaries()).containsExactly("warmup", "measure");
		assertThat(messagesContaining("FCM dry run phase summary phase=measure token=fake bundles=2 messages=20 "))
				.hasSize(1);
		assertThat(messagesContaining("phase=compare")).isEmpty();
		assertThat(messagesContaining("phase=probe")).isEmpty();
		assertThat(eventsContaining("FCM dry run measurement stopped: QUOTA_EXCEEDED")).singleElement()
				.satisfies(event -> {
					assertThat(event.getLevel()).isEqualTo(Level.WARN);
					assertThat(event.getFormattedMessage())
							.isEqualTo("FCM dry run measurement stopped: QUOTA_EXCEEDED phase=measure index=1");
				});
		assertThat(messagesContaining("FCM dry run measurement finished.")).isEmpty();
		assertThat(messagesContaining("FCM dry run measurement failed")).isEmpty();
	}

	@Test
	@DisplayName("동시 4: QUOTA_EXCEEDED 뒤 아직 시작하지 않은 묶음은 보내지 않아 호출 수가 전체보다 적고, stopped 로그로 끝난다")
	void stopsAfterQuotaExceededWithConcurrency() throws Exception {
		int bundles = 20;
		int bundleSize = 5;
		// 응답 mock은 테스트 스레드에서 미리 만들어, 풀 스레드의 응답 시간이 mock 생성 시간에 흔들리지 않게 한다
		List<SendResponse> quotaResponses = new ArrayList<>();
		List<SendResponse> okResponses = new ArrayList<>();
		for (int i = 0; i < bundleSize; i++) {
			quotaResponses.add(failed(MessagingErrorCode.QUOTA_EXCEEDED));
			okResponses.add(success());
		}
		BatchResponse quotaResponse = batchResponse(quotaResponses);
		BatchResponse okResponse = batchResponse(okResponses);
		AtomicInteger callCount = new AtomicInteger();
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenAnswer(invocation -> {
			int call = callCount.getAndIncrement();
			// 0 = warmup 성공, 1 = 처음 시작한 measure 묶음이 바로 QUOTA_EXCEEDED.
			// 나머지는 늦게 끝나게 해서, 플래그가 서기 전에 한 스레드가 다음 묶음을 집어 가지 못하게 한다
			if (call == 1) {
				return quotaResponse;
			}
			if (call > 1) {
				Thread.sleep(200);
			}
			return okResponse;
		});

		run(properties(bundles, bundleSize, 4, 2, REAL_TOKEN));

		List<List<Message>> calls = captureCallsAtLeastOnce();
		int measureCalls = calls.size() - 1;
		assertThat(calls.size()).isLessThan(1 + bundles).isLessThanOrEqualTo(1 + 4);
		assertThat(measureCalls).isPositive();
		assertThat(messagesContaining("FCM dry run bundle phase=measure ")).hasSize(measureCalls);
		assertThat(messagesContaining("FCM dry run phase summary phase=measure token=fake bundles=" + measureCalls
				+ " messages=" + measureCalls * bundleSize + " ")).hasSize(1);
		assertThat(phaseSummaries()).containsExactly("warmup", "measure");
		assertThat(eventsContaining("FCM dry run measurement stopped: QUOTA_EXCEEDED")).singleElement()
				.satisfies(event -> {
					assertThat(event.getLevel()).isEqualTo(Level.WARN);
					assertThat(event.getFormattedMessage()).matches(
							"FCM dry run measurement stopped: QUOTA_EXCEEDED phase=measure index=\\d+");
				});
		assertThat(messagesContaining("FCM dry run measurement finished.")).isEmpty();
		assertThat(messagesContaining("FCM dry run measurement failed")).isEmpty();
	}

	@Test
	@DisplayName("동시 4로 보내도 호출 수와 묶음 크기가 같고, 모두 dryRun=true다")
	void sendsWithConcurrency() throws Exception {
		givenAllSuccess();

		run(properties(8, 500, 4, 0, null));

		List<List<Message>> calls = captureCalls(1 + 8);
		assertThat(calls).allSatisfy(messages -> assertThat(messages).hasSize(500));
		assertThat(messagesContaining("FCM dry run bundle phase=measure"))
				.hasSize(8)
				.allSatisfy(text -> assertThat(text).contains("concurrency=4"));
		assertThat(messagesContaining("FCM dry run phase summary phase=measure token=fake bundles=8 messages=4000 wallMs="))
				.hasSize(1);
	}

	@Test
	@DisplayName("run-on-startup=false면 FCM을 호출하지 않는다")
	void doesNothingWhenNotRunOnStartup() {
		FcmDryRunProperties properties = new FcmDryRunProperties(false, 5, 500, 1, 2, REAL_TOKEN, false);

		new FcmDryRunMeasureRunner(properties, Optional.of(firebaseMessaging), Runnable::run)
				.run(new DefaultApplicationArguments());

		verifyNoInteractions(firebaseMessaging);
		assertThat(messagesContaining("FCM dry run measurement started")).isEmpty();
	}

	@Test
	@DisplayName("FirebaseMessaging 빈이 없으면 warn 로그만 남기고 측정을 시작하지 않는다")
	void doesNothingWithoutFirebaseMessaging() {
		AtomicInteger launched = new AtomicInteger();

		new FcmDryRunMeasureRunner(properties(5, 500, 1, 2, REAL_TOKEN), Optional.empty(), task -> {
			launched.incrementAndGet();
			task.run();
		}).run(new DefaultApplicationArguments());

		assertThat(launched).hasValue(0);
		verifyNoInteractions(firebaseMessaging);
		assertThat(messagesContaining("FCM dry run measurement skipped")).hasSize(1);
	}

	@Test
	@DisplayName("로그는 계약 형식을 따르고, 실패 결과는 MessagingErrorCode별로(코드 없으면 UNKNOWN) 센다")
	void logsBundleAndSummaryInContractFormat() throws Exception {
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenAnswer(invocation -> {
			List<Message> messages = invocation.getArgument(0);
			List<SendResponse> responses = new ArrayList<>();
			for (int i = 0; i < messages.size(); i++) {
				responses.add(switch (i) {
					case 0 -> failed(MessagingErrorCode.INVALID_ARGUMENT);
					case 1, 2 -> failed(null);
					default -> success();
				});
			}
			return batchResponse(responses);
		});

		run(properties(2, 10, 1, 0, null));

		assertThat(messagesContaining("FCM dry run bundle phase=warmup")).singleElement().satisfies(text ->
				assertThat(text).matches("FCM dry run bundle phase=warmup token=fake index=0 size=10 concurrency=1 offsetMs=\\d+ "
						+ "elapsedMs=\\d+ success=7 failure=3 errors=\\{INVALID_ARGUMENT=1,UNKNOWN=2}"));
		assertThat(messagesContaining("FCM dry run bundle phase=measure token=fake index=1 size=10 concurrency=1 ")).hasSize(1);
		assertThat(messagesContaining("FCM dry run phase summary phase=measure")).singleElement().satisfies(text ->
				assertThat(text).matches("FCM dry run phase summary phase=measure token=fake bundles=2 messages=20 wallMs=\\d+ "
						+ "throughputPerSec=\\d+\\.\\d"));
	}

	@Test
	@DisplayName("어떤 로그에도 실제 토큰 전체가 없고, 시작 로그에는 앞 6자·뒤 4자로 가린 값이 있다")
	void neverLogsFullRealToken() throws Exception {
		givenAllSuccess();

		run(properties(2, 5, 1, 1, REAL_TOKEN));

		assertThat(appender.list).isNotEmpty();
		assertThat(appender.list).allSatisfy(event -> {
			assertThat(event.getFormattedMessage()).doesNotContain(REAL_TOKEN);
			for (IThrowableProxy proxy = event.getThrowableProxy(); proxy != null; proxy = proxy.getCause()) {
				assertThat(String.valueOf(proxy.getMessage())).doesNotContain(REAL_TOKEN);
			}
		});
		assertThat(messagesContaining("FCM dry run measurement started")).singleElement()
				.satisfies(text -> assertThat(text).contains("realToken=realTk…TAIL").contains("dryRun=true"));
	}

	@Test
	@DisplayName("호출 전체가 예외로 실패하면 failed 로그를 남기고 끝나며, 이후 단계는 보내지 않는다")
	void logsFailedAndStopsWhenCallThrows() throws Exception {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenThrow(exception);

		run(properties(5, 500, 4, 2, REAL_TOKEN));

		verify(firebaseMessaging, times(1)).sendEach(anyList(), eq(true));
		assertThat(messagesContaining("FCM dry run measurement failed")).hasSize(1);
		assertThat(messagesContaining("FCM dry run measurement finished.")).isEmpty();
	}

	@Test
	@DisplayName("measure 단계(전용 풀)에서 예외가 나도 failed 로그를 남기고 끝난다")
	void logsFailedWhenPooledCallThrows() throws Exception {
		BatchResponse ok = batchResponse(List.of(success()));
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenReturn(ok).thenThrow(exception);

		run(properties(3, 1, 2, 0, null));

		assertThat(messagesContaining("FCM dry run measurement failed")).hasSize(1);
		assertThat(messagesContaining("FCM dry run measurement finished.")).isEmpty();
		assertThat(phaseSummaries()).containsExactly("warmup");
	}

	@Test
	@Timeout(20)
	@DisplayName("measure 단계(전용 풀)에서 한 묶음이 예외를 던지면, 보내는 중인 다른 묶음이 끝난 뒤에 failed 로그를 남긴다")
	void waitsForRunningBundlesBeforeLoggingFailed() throws Exception {
		BatchResponse ok = batchResponse(List.of(success()));
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		CountDownLatch slowStarted = new CountDownLatch(1);
		// 풀 스레드는 submit 순서대로 만들어지고 각자 첫 작업을 받으므로 send-1 = index 0, send-2 = index 1이다.
		// index 0이 예외를 던져야 future를 index 순서로 기다리는 부분이 느린 묶음을 대신 기다려 주지 않는다
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenAnswer(invocation -> {
			String thread = Thread.currentThread().getName();
			if (thread.equals("fcm-dryrun-send-1")) {
				assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
				throw exception;
			}
			if (thread.equals("fcm-dryrun-send-2")) {
				slowStarted.countDown();
				// 풀이 닫힐 때(shutdownNow의 인터럽트)까지 보내는 중으로 머문 뒤 조금 더 끈다. 인터럽트에 끝나지 않는다
				holdUntilInterruptedThenSleep(10_000, 200);
			}
			return ok;
		});

		run(properties(2, 1, 2, 0, null));

		captureCalls(1 + 2);
		List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
		int slowBundle = indexOfFirst(messages, "FCM dry run bundle phase=measure token=fake index=1 ");
		int failed = indexOfFirst(messages, "FCM dry run measurement failed");
		assertThat(slowBundle).isNotNegative();
		assertThat(failed).isGreaterThan(slowBundle);
		assertThat(messagesContaining("FCM dry run send pool did not terminate")).isEmpty();
		assertThat(messagesContaining("FCM dry run measurement finished.")).isEmpty();
		assertThat(phaseSummaries()).containsExactly("warmup");
	}

	@Test
	@DisplayName("가짜 토큰은 실제 FCM 토큰 모양이고 매번 다르며, 메시지는 배치와 같은 title/body/type을 담는다")
	void buildsFakeTokenAndMessageLikeBatch() {
		String first = FcmDryRunMeasureRunner.fakeToken();
		String second = FcmDryRunMeasureRunner.fakeToken();

		assertThat(first).matches(FAKE_TOKEN);
		assertThat(second).matches(FAKE_TOKEN).isNotEqualTo(first);

		Message message = FcmDryRunMeasureRunner.toMessage(first);
		Notification notification = (Notification)ReflectionTestUtils.getField(message, "notification");
		assertThat(token(message)).isEqualTo(first);
		assertThat(ReflectionTestUtils.getField(notification, "title")).isEqualTo("오늘의 질문이 도착했어요");
		assertThat(ReflectionTestUtils.getField(notification, "body")).isEqualTo("팀원들과 오늘의 질문에 답해 보세요.");
		assertThat(ReflectionTestUtils.getField(message, "data")).isEqualTo(Map.of("type", "DAILY_QUESTION_OPENED"));
	}

	@Test
	@DisplayName("처리량은 소수 1자리이고, 벽시계 시간이 0이면 0.0이다")
	void formatsThroughput() {
		assertThat(FcmDryRunMeasureRunner.throughputPerSec(500, 250_000_000L)).isEqualTo("2000.0");
		assertThat(FcmDryRunMeasureRunner.throughputPerSec(500, 300_000_000L)).isEqualTo("1666.7");
		assertThat(FcmDryRunMeasureRunner.throughputPerSec(500, 0L)).isEqualTo("0.0");
		assertThat(FcmDryRunMeasureRunner.formatErrors(Map.of())).isEqualTo("{}");
	}

	/** 인터럽트를 받을 때까지(최대 {@code maxWaitMillis}) 기다린 뒤 {@code afterMillis}만큼 더 끈다. 인터럽트 플래그는 끝에 되살린다. */
	private static void holdUntilInterruptedThenSleep(long maxWaitMillis, long afterMillis) {
		boolean interrupted = false;
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMillis);
		while (!interrupted && System.nanoTime() < deadline) {
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		long afterDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(afterMillis);
		while (System.nanoTime() < afterDeadline) {
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	private static int indexOfFirst(List<String> messages, String text) {
		for (int i = 0; i < messages.size(); i++) {
			if (messages.get(i).contains(text)) {
				return i;
			}
		}
		return -1;
	}

	private void run(FcmDryRunProperties properties) {
		new FcmDryRunMeasureRunner(properties, Optional.of(firebaseMessaging), Runnable::run)
				.run(new DefaultApplicationArguments());
	}

	private static FcmDryRunProperties properties(int bundles, int bundleSize, int concurrency, int probeCount,
			String realToken) {
		return properties(bundles, bundleSize, concurrency, probeCount, realToken, false);
	}

	private static FcmDryRunProperties properties(int bundles, int bundleSize, int concurrency, int probeCount,
			String realToken, boolean realTokenMeasure) {
		return new FcmDryRunProperties(true, bundles, bundleSize, concurrency, probeCount, realToken,
				realTokenMeasure);
	}

	/**
	 * 2인자 오버로드를 dryRun=true로 정확히 {@code expectedCalls}번 불렀고, 1인자 오버로드와 dryRun=false는 부르지 않았는지 확인한다.
	 *
	 * @return 호출 순서대로의 메시지 목록
	 */
	@SuppressWarnings("unchecked")
	private List<List<Message>> captureCalls(int expectedCalls) throws FirebaseMessagingException {
		ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
		verify(firebaseMessaging, times(expectedCalls)).sendEach(captor.capture(), eq(true));
		verify(firebaseMessaging, never()).sendEach(anyList());
		verify(firebaseMessaging, never()).sendEach(anyList(), eq(false));
		return captor.getAllValues();
	}

	/** 호출 수가 정해지지 않은 경우(동시 풀). 1인자 오버로드와 dryRun=false는 부르지 않았는지 함께 확인한다. */
	@SuppressWarnings("unchecked")
	private List<List<Message>> captureCallsAtLeastOnce() throws FirebaseMessagingException {
		ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
		verify(firebaseMessaging, atLeastOnce()).sendEach(captor.capture(), eq(true));
		verify(firebaseMessaging, never()).sendEach(anyList());
		verify(firebaseMessaging, never()).sendEach(anyList(), eq(false));
		return captor.getAllValues();
	}

	private void givenAllSuccess() throws FirebaseMessagingException {
		when(firebaseMessaging.sendEach(anyList(), eq(true))).thenAnswer(invocation -> {
			List<Message> messages = invocation.getArgument(0);
			List<SendResponse> responses = new ArrayList<>();
			for (int i = 0; i < messages.size(); i++) {
				responses.add(success());
			}
			return batchResponse(responses);
		});
	}

	private static BatchResponse batchResponse(List<SendResponse> responses) {
		BatchResponse batchResponse = mock(BatchResponse.class);
		when(batchResponse.getResponses()).thenReturn(responses);
		return batchResponse;
	}

	private static SendResponse success() {
		SendResponse response = mock(SendResponse.class);
		when(response.isSuccessful()).thenReturn(true);
		return response;
	}

	private static SendResponse failed(MessagingErrorCode errorCode) {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(exception.getMessagingErrorCode()).thenReturn(errorCode);
		SendResponse response = mock(SendResponse.class);
		when(response.isSuccessful()).thenReturn(false);
		when(response.getException()).thenReturn(exception);
		return response;
	}

	private static String token(Message message) {
		return (String)ReflectionTestUtils.getField(message, "token");
	}

	private List<String> messagesContaining(String text) {
		return appender.list.stream()
				.map(ILoggingEvent::getFormattedMessage)
				.filter(message -> message.contains(text))
				.toList();
	}

	private List<ILoggingEvent> eventsContaining(String text) {
		return appender.list.stream()
				.filter(event -> event.getFormattedMessage().contains(text))
				.toList();
	}

	private List<String> phaseSummaries() {
		String prefix = "FCM dry run phase summary phase=";
		return messagesContaining(prefix).stream()
				.map(message -> message.substring(prefix.length(), message.indexOf(' ', prefix.length())))
				.toList();
	}
}
