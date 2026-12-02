package kusitms.spin.tikitak.service.notification;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kusitms.spin.tikitak.domain.member.enums.MemberStatus;
import kusitms.spin.tikitak.domain.notification.dto.NotificationPayload;
import kusitms.spin.tikitak.domain.notification.entity.NotificationBatchRun;
import kusitms.spin.tikitak.domain.notification.enums.NotificationBatchRunStatus;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberStatus;
import kusitms.spin.tikitak.domain.team.enums.TeamStatus;
import kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties;
import kusitms.spin.tikitak.global.time.KstDateProvider;
import kusitms.spin.tikitak.repository.feed.FeedImageRepository;
import kusitms.spin.tikitak.repository.notification.MemberDeviceTokenRepository;
import kusitms.spin.tikitak.repository.notification.NotificationBatchRunRepository;
import kusitms.spin.tikitak.repository.notification.NotificationRepository;
import kusitms.spin.tikitak.repository.notification.projection.DeviceTokenRow;
import kusitms.spin.tikitak.repository.team.TeamMemberRepository;
import kusitms.spin.tikitak.service.me.DefaultProfileImageResolver;
import kusitms.spin.tikitak.service.media.ImageUrlResolver;
import kusitms.spin.tikitak.service.notification.NotificationService.PushOnlyResult;
import kusitms.spin.tikitak.service.notification.NotificationService.PushTarget;
import kusitms.spin.tikitak.service.notification.push.PushMessage;
import kusitms.spin.tikitak.service.notification.push.PushRateLimiter;
import kusitms.spin.tikitak.service.notification.push.PushResult;
import kusitms.spin.tikitak.service.notification.push.PushSender;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class DailyQuestionOpenedNotificationBatchServiceTest extends UnitTest {

	private static final String TYPE = "DAILY_QUESTION_OPENED";
	private static final String TITLE = "오늘의 질문이 도착했어요";
	private static final String BODY = "팀원들과 오늘의 질문에 답해 보세요.";

	@Mock
	private TeamMemberRepository teamMemberRepository;

	@Mock
	private MemberDeviceTokenRepository deviceTokenRepository;

	@Mock
	private NotificationService notificationService;

	/** 진행 기록 리포지토리. 기본은 오늘 행을 새로 넣은 것으로 stub한다({@link #stubNewBatchRun}). */
	@Mock
	private NotificationBatchRunRepository batchRunRepository;

	/** 배치가 실행마다 만드는 limiter 자리에 넣는 mock. stub하지 않으면 acquire는 기다리지 않는다. */
	@Mock
	private PushRateLimiter rateLimiter;

	private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

	private static final Instant START = Instant.parse("2030-01-01T00:00:00Z");

	private final FakeClock clock = new FakeClock(START);

	/** 진행 기록 시각({@link #clock}의 UTC 벽시계). 가짜 시계를 옮기지 않는 테스트에서는 모든 쓰기 시각이 이 값이다. */
	private static final LocalDateTime NOW = LocalDateTime.of(2030, 1, 1, 0, 0);

	/** run_date 계산용 시계. UTC로는 2030-01-01이지만 KST로는 2030-01-02라 KST 날짜를 쓰는지 가른다. */
	private static final Instant KST_NEXT_DAY_INSTANT = Instant.parse("2030-01-01T15:30:00Z");

	private static final LocalDate KST_TODAY = LocalDate.of(2030, 1, 2);

	private static final long RUN_ID = 77L;

	private final KstDateProvider kstDateProvider =
			new KstDateProvider(Clock.fixed(KST_NEXT_DAY_INSTANT, ZoneOffset.UTC), ZoneOffset.UTC);

	/** 재시도 백오프 sleep 기록. 가짜 시계를 그만큼 옮긴다. 병렬 테스트에서도 쓰여 동기화한 목록을 쓴다. */
	private final List<Duration> backoffSleeps = Collections.synchronizedList(new ArrayList<>());

	/** limiter 팩토리가 받은 (rate, rampUp). */
	private final List<List<Integer>> limiterArgs = Collections.synchronizedList(new ArrayList<>());

	/** 병렬 테스트가 만든 실제 스레드 풀. 테스트가 실패해도 스레드가 남지 않게 끝에서 닫는다. */
	private final List<ExecutorService> pools = new ArrayList<>();

	/**
	 * 재시도 대상 없는 결과를 기본으로 돌려준다(mock 기본값 null 대신). 발송을 stub하는 테스트는 이 stub을 덮어쓴다.
	 */
	@BeforeEach
	void stubEmptyPushOnlyResult() {
		lenient().when(notificationService.sendPushOnly(any(), any())).thenReturn(PushOnlyResult.empty());
	}

	/**
	 * 오늘 행을 새로 넣은 경우(커서 0부터 시작, 실행 토큰 resume_count 0). 선점 분기를 보는 테스트는 이 stub을 덮어쓴다.
	 */
	@BeforeEach
	void stubNewBatchRun() {
		lenient().when(batchRunRepository.insertIfAbsent(anyString(), any(), anyString(), any())).thenReturn(1);
		lenient().when(batchRunRepository.findByTypeAndRunDate(any(), any()))
				.thenReturn(Optional.of(batchRun(NotificationBatchRunStatus.RUNNING, 0L, 0, NOW)));
		// 커서·종료 UPDATE는 기본으로 1행(이 실행이 행을 쥐고 있음). mock 기본값 0이면 다른 실행이 선점한 것으로 본다.
		lenient().when(batchRunRepository.advanceCursor(any(), any(), anyInt(), anyLong(), any())).thenReturn(1);
		lenient().when(batchRunRepository.finish(any(), any(), anyInt(), any(), any(), any())).thenReturn(1);
	}

	@AfterEach
	void shutdownPools() {
		pools.forEach(ExecutorService::shutdownNow);
	}

	@Test
	@DisplayName("청크 안 회원들의 토큰을 회원 순서대로 한 묶음에 모아 공통 문구의 DAILY_QUESTION_OPENED 푸시를 한 번 보낸다")
	void sendsCommonPayloadToChunkRecipientsInOneBundle() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L),
				row(11L, 1L, "t-11"), row(12L, 1L, "t-12"), row(21L, 2L, "t-21"), row(31L, 3L, "t-31"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		ArgumentCaptor<NotificationPayload> payloadCaptor = ArgumentCaptor.forClass(NotificationPayload.class);
		verify(notificationService).sendPushOnly(
				eq(List.of(
						new PushTarget(1L, 11L, "t-11"),
						new PushTarget(1L, 12L, "t-12"),
						new PushTarget(2L, 21L, "t-21"),
						new PushTarget(3L, 31L, "t-31")
				)),
				payloadCaptor.capture());
		verify(notificationService, never()).send(any(), any());

		NotificationPayload expected = NotificationPayload.builder()
				.type(NotificationType.DAILY_QUESTION_OPENED)
				.title(TITLE)
				.body(BODY)
				.actorTeamMemberId(null)
				.data(Map.of())
				.build();
		// NotificationPayload에 equals가 없어 필드 전체를 재귀 비교한다.
		assertThat(payloadCaptor.getAllValues())
				.hasSize(1)
				.allSatisfy(payload -> assertThat(payload).usingRecursiveComparison().isEqualTo(expected));
		assertThat(sendCount("success")).isEqualTo(3.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
		assertThat(pushCalls()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("(a)(e) 다음 회원을 넣으면 토큰 합이 500을 넘을 때 회원을 쪼개지 않고 그 전까지를 한 묶음으로 보내고, push.calls는 묶음 수다")
	void splitsBundleWithoutSplittingMemberWhenTokensExceed500() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L), concat(rows(1L, 300), rows(2L, 201), rows(3L, 100)));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(notificationService);
		inOrder.verify(notificationService).sendPushOnly(eq(targets(1L, 300)), any());
		inOrder.verify(notificationService).sendPushOnly(eq(concat(targets(2L, 201), targets(3L, 100))), any());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(3.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
		assertThat(pushCalls()).isEqualTo(2.0);
	}

	@Test
	@DisplayName("(b) 토큰 합이 정확히 500이면 한 묶음이고, 1개를 더하는 다음 회원부터 새 묶음이다")
	void keepsExactly500TokensInOneBundle() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L), concat(rows(1L, 300), rows(2L, 200), rows(3L, 1)));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		List<PushTarget> first = concat(targets(1L, 300), targets(2L, 200));
		assertThat(first).hasSize(500);
		InOrder inOrder = inOrder(notificationService);
		inOrder.verify(notificationService).sendPushOnly(eq(first), any());
		inOrder.verify(notificationService).sendPushOnly(eq(targets(3L, 1)), any());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(3.0);
		assertThat(pushCalls()).isEqualTo(2.0);
	}

	@Test
	@DisplayName("(d)(e) 한 묶음이 예외를 던지면 그 묶음 회원 수만큼 failure로 세고 다음 묶음을 보내며, push.calls는 실패한 묶음까지 센다")
	void countsFailedBundleMembersAsFailureAndContinuesWithNextBundle() {
		givenPushAvailable();
		givenCount(5L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L, 4L, 5L));
		givenTokens(List.of(1L, 2L, 3L, 4L, 5L),
				concat(rows(1L, 300), rows(2L, 250), rows(3L, 250), rows(4L, 300)));
		List<PushTarget> firstBundle = targets(1L, 300);
		List<PushTarget> failingBundle = concat(targets(2L, 250), targets(3L, 250));
		List<PushTarget> lastBundle = targets(4L, 300);
		// strict stub의 인자 불일치 예외(PotentialStubbingProblem)가 배치의 catch에 삼켜지지 않도록 모든 호출을 한 stub으로 받는다.
		willAnswer(invocation -> {
			if (failingBundle.equals(invocation.getArgument(0))) {
				throw new RuntimeException("boom");
			}
			return PushOnlyResult.empty();
		}).given(notificationService).sendPushOnly(any(), any());

		batchService(1000).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(notificationService);
		inOrder.verify(notificationService).sendPushOnly(eq(firstBundle), any(NotificationPayload.class));
		inOrder.verify(notificationService).sendPushOnly(eq(failingBundle), any(NotificationPayload.class));
		inOrder.verify(notificationService).sendPushOnly(eq(lastBundle), any(NotificationPayload.class));
		verify(notificationService, times(3)).sendPushOnly(anyList(), any());
		// 회원 1, 4는 묶음 성공, 토큰 없는 회원 5는 발송 없이 성공, 실패 묶음의 회원 2, 3은 실패
		assertThat(sendCount("success")).isEqualTo(3.0);
		assertThat(sendCount("failure")).isEqualTo(2.0);
		assertThat(pushCalls()).isEqualTo(3.0);
	}

	@Test
	@DisplayName("청크 크기 2, 회원 5명이면 회원 페이지를 3회 읽고 afterMemberId는 앞 페이지의 마지막 id다")
	void readsMemberPagesByKeysetUntilShortPage() {
		givenPushAvailable();
		givenCount(5L);
		givenPage(0L, 2, List.of(10L, 20L));
		givenPage(20L, 2, List.of(30L, 40L));
		givenPage(40L, 2, List.of(50L));
		givenTokens(List.of(10L, 20L), row(1L, 10L, "t-1"), row(2L, 20L, "t-2"));
		givenTokens(List.of(30L, 40L), row(3L, 30L, "t-3"), row(4L, 40L, "t-4"));
		givenTokens(List.of(50L), row(5L, 50L, "t-5"));

		batchService(2).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(teamMemberRepository, deviceTokenRepository);
		inOrder.verify(teamMemberRepository).countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE);
		inOrder.verify(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 0L, 2);
		inOrder.verify(deviceTokenRepository).findTokenRowsByMemberIds(List.of(10L, 20L));
		inOrder.verify(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 20L, 2);
		inOrder.verify(deviceTokenRepository).findTokenRowsByMemberIds(List.of(30L, 40L));
		inOrder.verify(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 40L, 2);
		inOrder.verify(deviceTokenRepository).findTokenRowsByMemberIds(List.of(50L));
		verifyNoMoreInteractions(teamMemberRepository, deviceTokenRepository);
		InOrder sendOrder = inOrder(notificationService);
		sendOrder.verify(notificationService).sendPushOnly(
				eq(List.of(new PushTarget(10L, 1L, "t-1"), new PushTarget(20L, 2L, "t-2"))), any());
		sendOrder.verify(notificationService).sendPushOnly(
				eq(List.of(new PushTarget(30L, 3L, "t-3"), new PushTarget(40L, 4L, "t-4"))), any());
		sendOrder.verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(50L, 5L, "t-5"))), any());
		verify(notificationService, times(3)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(5.0);
		assertThat(pushCalls()).isEqualTo(3.0);
		assertThat(timer("notification.batch.member.page.duration").count()).isEqualTo(3L);
		assertThat(timer("notification.batch.recipient.query.duration").count()).isEqualTo(3L);
		assertThat(timer("notification.batch.send.duration").count()).isEqualTo(3L);
		assertThat(timer("notification.batch.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("마지막 페이지가 청크 크기와 같으면 빈 페이지를 한 번 더 읽고 끝낸다")
	void stopsOnEmptyPageWhenLastPageIsFull() {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 2, List.of(1L, 2L));
		givenPage(2L, 2, List.of());
		givenTokens(List.of(1L, 2L));

		batchService(2).sendDailyQuestionOpenedNotifications();

		verify(teamMemberRepository, times(2)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(deviceTokenRepository, times(1)).findTokenRowsByMemberIds(anyList());
		verify(notificationService, never()).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(pushCalls()).isEqualTo(0.0);
		// recipient.query는 토큰 조회만 잰다(#240). 빈 페이지 조회는 member.page에만 들어간다.
		assertThat(timer("notification.batch.member.page.duration").count()).isEqualTo(2L);
		assertThat(timer("notification.batch.recipient.query.duration").count()).isEqualTo(1L);
		assertThat(timer("notification.batch.send.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("(c) 토큰이 0개인 회원은 묶음에 넣지 않고 발송 없이 success로 센다")
	void countsMemberWithoutTokensAsSuccessWithoutSending() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L), row(21L, 2L, "t-21"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(2L, 21L, "t-21"))), any());
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(3.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
		assertThat(pushCalls()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("토큰 조회가 실패하면 그 청크 회원 수만큼 failure로 세고 다음 청크를 진행한다")
	void countsChunkAsFailureWhenTokenQueryFailsAndContinues() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 2, List.of(1L, 2L));
		givenPage(2L, 2, List.of(3L));
		given(deviceTokenRepository.findTokenRowsByMemberIds(List.of(1L, 2L)))
				.willThrow(new RuntimeException("token query failed"));
		givenTokens(List.of(3L), row(31L, 3L, "t-31"));

		batchService(2).sendDailyQuestionOpenedNotifications();

		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(3L, 31L, "t-31"))), any());
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		verify(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 2L, 2);
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(sendCount("failure")).isEqualTo(2.0);
		assertThat(timer("notification.batch.member.page.duration").count()).isEqualTo(2L);
		assertThat(timer("notification.batch.recipient.query.duration").count()).isEqualTo(2L);
		assertThat(timer("notification.batch.send.duration").count()).isEqualTo(1L);
		assertThat(timer("notification.batch.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("회원 페이지 조회가 실패하면 앞 청크는 발송된 채로 예외를 전파하고 배치 종료 지표를 남기지 않는다")
	void propagatesMemberPageFailure() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 2, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"), row(21L, 2L, "t-21"));
		given(teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 2L, 2))
				.willThrow(new RuntimeException("page query failed"));

		assertThatThrownBy(() -> batchService(2).sendDailyQuestionOpenedNotifications())
				.isInstanceOf(RuntimeException.class)
				.hasMessage("page query failed");

		verify(notificationService).sendPushOnly(
				eq(List.of(new PushTarget(1L, 11L, "t-11"), new PushTarget(2L, 21L, "t-21"))), any());
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		verify(deviceTokenRepository, times(1)).findTokenRowsByMemberIds(anyList());
		assertThat(meterRegistry.find("notification.batch.duration").timer()).isNull();
	}

	@Test
	@DisplayName("병렬(병렬도 3, 실제 스레드 4개): 청크를 모두 처리하고 반환하며, success와 failure의 합은 회원 수와 같다")
	void processesAllChunksInParallelAndCountsEveryMember() {
		givenPushAvailable();
		givenCount(7L);
		givenPage(0L, 2, List.of(1L, 2L));
		givenPage(2L, 2, List.of(3L, 4L));
		givenPage(4L, 2, List.of(5L, 6L));
		givenPage(6L, 2, List.of(7L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"), row(21L, 2L, "t-21"));
		given(deviceTokenRepository.findTokenRowsByMemberIds(List.of(3L, 4L)))
				.willThrow(new RuntimeException("token query failed"));
		givenTokens(List.of(5L, 6L), row(51L, 5L, "t-51"));
		givenTokens(List.of(7L), row(71L, 7L, "t-71"));
		List<PushTarget> failingBundle = List.of(new PushTarget(7L, 71L, "t-71"));
		willAnswer(invocation -> {
			if (failingBundle.equals(invocation.getArgument(0))) {
				throw new RuntimeException("boom");
			}
			return PushOnlyResult.empty();
		}).given(notificationService).sendPushOnly(any(), any());

		batchService(2, 3, pool(4)).sendDailyQuestionOpenedNotifications();

		verify(notificationService).sendPushOnly(
				eq(List.of(new PushTarget(1L, 11L, "t-11"), new PushTarget(2L, 21L, "t-21"))), any());
		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(5L, 51L, "t-51"))), any());
		verify(notificationService).sendPushOnly(eq(failingBundle), any());
		verify(notificationService, times(3)).sendPushOnly(anyList(), any());
		// 성공: 1, 2(묶음), 5(묶음), 6(토큰 없음). 실패: 3, 4(토큰 조회), 7(묶음 예외)
		assertThat(sendCount("success")).isEqualTo(4.0);
		assertThat(sendCount("failure")).isEqualTo(3.0);
		assertThat(sendCount("success") + sendCount("failure")).isEqualTo(7.0);
		assertThat(pushCalls()).isEqualTo(3.0);
		assertThat(timer("notification.batch.member.page.duration").count()).isEqualTo(4L);
		assertThat(timer("notification.batch.recipient.query.duration").count()).isEqualTo(4L);
		assertThat(timer("notification.batch.send.duration").count()).isEqualTo(3L);
		assertThat(timer("notification.batch.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("병렬: 스레드가 병렬도보다 많아도 동시에 발송 중인 청크 수는 병렬도를 넘지 않는다")
	void neverRunsMoreChunksThanParallelism() {
		int parallelism = 2;
		givenPushAvailable();
		givenCount(6L);
		for (long memberId = 1L; memberId <= 6L; memberId++) {
			givenPage(memberId - 1, 1, List.of(memberId));
			givenTokens(List.of(memberId), row(memberId * 10, memberId, "t-" + memberId));
		}
		givenPage(6L, 1, List.of());
		AtomicInteger inFlight = new AtomicInteger();
		AtomicInteger maxInFlight = new AtomicInteger();
		CountDownLatch firstWaveStarted = new CountDownLatch(parallelism);
		CountDownLatch releaseSends = new CountDownLatch(1);
		// 발송을 모두 막아 두면 병렬도만큼 시작한 뒤 배치 스레드는 세마포어에서 멈춰야 한다.
		willAnswer(invocation -> {
			maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
			try {
				firstWaveStarted.countDown();
				if (!releaseSends.await(5, TimeUnit.SECONDS)) {
					throw new AssertionError("sends were not released");
				}
				return PushOnlyResult.empty();
			} finally {
				inFlight.decrementAndGet();
			}
		}).given(notificationService).sendPushOnly(any(), any());
		FutureTask<Void> batch = new FutureTask<>(
				batchService(1, parallelism, pool(4))::sendDailyQuestionOpenedNotifications, null);
		Thread batchThread = start(batch);

		awaitLatch(firstWaveStarted);
		awaitParkedOrTerminated(batchThread);
		// 세마포어가 없으면 배치 스레드는 모든 페이지를 읽고 완료 대기에서야 멈추므로 4번째 페이지(afterMemberId 3)를 이미 읽었다.
		verify(teamMemberRepository, never()).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), eq(3L), anyInt());
		assertThat(maxInFlight.get()).isEqualTo(parallelism);
		releaseSends.countDown();

		assertThatCode(() -> batch.get(5, TimeUnit.SECONDS)).doesNotThrowAnyException();
		assertThat(maxInFlight.get()).isEqualTo(parallelism);
		verify(notificationService, times(6)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(6.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
	}

	@Test
	@DisplayName("병렬: 키셋 3번째 조회가 실패하면 이미 넘긴 청크의 발송이 모두 끝난 뒤 같은 예외 객체를 전파하고, 다음 페이지는 읽지 않는다")
	void waitsForSubmittedChunksBeforePropagatingPageFailure() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		RuntimeException pageFailure = new RuntimeException("page query failed");
		CountDownLatch pageFailed = new CountDownLatch(1);
		willAnswer(invocation -> {
			pageFailed.countDown();
			throw pageFailure;
		}).given(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 2L, 1);
		CountDownLatch sendsStarted = new CountDownLatch(2);
		CountDownLatch releaseSends = new CountDownLatch(1);
		AtomicInteger sendsFinished = new AtomicInteger();
		willAnswer(invocation -> {
			sendsStarted.countDown();
			if (!releaseSends.await(5, TimeUnit.SECONDS)) {
				throw new AssertionError("sends were not released");
			}
			sendsFinished.incrementAndGet();
			return PushOnlyResult.empty();
		}).given(notificationService).sendPushOnly(any(), any());
		DailyQuestionOpenedNotificationBatchService batchService = batchService(1, 2, pool(2));
		AtomicInteger sendsFinishedAtPropagation = new AtomicInteger(-1);

		FutureTask<Void> batch = new FutureTask<>(() -> {
			try {
				batchService.sendDailyQuestionOpenedNotifications();
			} catch (RuntimeException | Error e) {
				sendsFinishedAtPropagation.set(sendsFinished.get());
				throw e;
			}
		}, null);
		Thread batchThread = start(batch);

		awaitLatch(sendsStarted);
		awaitLatch(pageFailed);
		// 기다리지 않고 바로 전파하면 배치 스레드가 끝나(TERMINATED) 여기서 done이 된다.
		awaitParkedOrTerminated(batchThread);
		assertThat(batch.isDone()).isFalse();
		releaseSends.countDown();

		assertThatThrownBy(() -> batch.get(5, TimeUnit.SECONDS))
				.isInstanceOf(ExecutionException.class)
				.cause()
				.isSameAs(pageFailure);
		assertThat(sendsFinishedAtPropagation.get()).isEqualTo(2);
		verify(teamMemberRepository, times(3)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(teamMemberRepository, never()).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), eq(3L), anyInt());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(meterRegistry.find("notification.batch.duration").timer()).isNull();
	}

	@Test
	@DisplayName("병렬: 청크 작업에서 Error가 나면 다른 청크 작업이 끝난 뒤 같은 Error 객체를 전파한다")
	void propagatesSameErrorAfterOtherChunksFinish() {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		// 첫 청크의 Error를 배치 스레드가 언제 보느냐에 따라 3번째 조회를 하거나(빈 페이지) 하지 않는다(제출 중단, #241 리뷰 반영).
		lenient().when(teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 2L, 1)).thenReturn(List.of());
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		Error chunkError = new Error("chunk task failed");
		List<PushTarget> errorBundle = List.of(new PushTarget(1L, 11L, "t-11"));
		CountDownLatch errorThrown = new CountDownLatch(1);
		CountDownLatch otherStarted = new CountDownLatch(1);
		CountDownLatch releaseOther = new CountDownLatch(1);
		AtomicBoolean otherFinished = new AtomicBoolean();
		willAnswer(invocation -> {
			if (errorBundle.equals(invocation.getArgument(0))) {
				// 다른 청크가 제출된 뒤에 실패해야 한다. 먼저 실패하면 배치가 다음 청크 제출을 멈춘다(#241 리뷰 반영).
				awaitLatch(otherStarted);
				errorThrown.countDown();
				throw chunkError;
			}
			otherStarted.countDown();
			if (!releaseOther.await(5, TimeUnit.SECONDS)) {
				throw new AssertionError("other chunk was not released");
			}
			otherFinished.set(true);
			return PushOnlyResult.empty();
		}).given(notificationService).sendPushOnly(any(), any());
		DailyQuestionOpenedNotificationBatchService batchService = batchService(1, 2, pool(2));
		AtomicBoolean otherFinishedAtPropagation = new AtomicBoolean();

		FutureTask<Void> batch = new FutureTask<>(() -> {
			try {
				batchService.sendDailyQuestionOpenedNotifications();
			} catch (RuntimeException | Error e) {
				otherFinishedAtPropagation.set(otherFinished.get());
				throw e;
			}
		}, null);
		Thread batchThread = start(batch);

		awaitLatch(errorThrown);
		awaitLatch(otherStarted);
		// 다른 청크의 발송이 막혀 있는 동안에는 배치가 끝날 수 없다(완료 대기에서 멈춰 있어야 한다).
		awaitParkedOrTerminated(batchThread);
		assertThat(batch.isDone()).isFalse();
		releaseOther.countDown();

		assertThatThrownBy(() -> batch.get(5, TimeUnit.SECONDS))
				.isInstanceOf(ExecutionException.class)
				.cause()
				.isSameAs(chunkError);
		assertThat(otherFinishedAtPropagation.get()).isTrue();
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
		assertThat(meterRegistry.find("notification.batch.duration").timer()).isNull();
	}

	@Test
	@DisplayName("병렬(병렬도 2): 세마포어를 기다리는 동안 앞 청크에서 Error가 나면, 획득 뒤 확인해 이미 읽은 페이지를 제출하지 않고 다음 페이지도 읽지 않는다")
	void stopsSubmittingAfterPermitWhenChunkErrorEscapes() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		Error chunkError = new Error("chunk task failed");
		// 첫 청크는 2번째 페이지 조회가 시작된 뒤에 실패한다(조회 전 확인에 걸리지 않게).
		CountDownLatch secondPageStarted = new CountDownLatch(1);
		willAnswer(invocation -> {
			awaitLatch(secondPageStarted);
			throw chunkError;
		}).given(notificationService).sendPushOnly(eq(List.of(new PushTarget(1L, 11L, "t-11"))), any());
		ThreadPoolExecutor pool = (ThreadPoolExecutor)pool(2);
		// 2번째 페이지 조회가 첫 청크 작업이 끝날 때(Error 기록, 세마포어 반납)까지 돌아오지 않게 해, 다음 확인이 획득 뒤 확인이 되게 한다.
		willAnswer(invocation -> {
			secondPageStarted.countDown();
			awaitCompletedTasks(pool, 1);
			return List.of(2L);
		}).given(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 1L, 1);

		assertThatThrownBy(() -> batchService(1, 2, pool).sendDailyQuestionOpenedNotifications()).isSameAs(chunkError);

		verify(teamMemberRepository, times(2)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(teamMemberRepository, never()).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), eq(2L), anyInt());
		verify(deviceTokenRepository, never()).findTokenRowsByMemberIds(List.of(2L));
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		assertThat(pool.getCompletedTaskCount()).isEqualTo(1L);
		verify(batchRunRepository, never()).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0,
				NotificationBatchRunStatus.FAILED, NOW, null);
	}

	@Test
	@DisplayName("병렬도 2(동기 executor): 청크 작업에서 Error가 나면 다음 페이지를 읽기 전에 확인해 제출을 멈춘다")
	void stopsReadingPagesWhenChunkErrorEscapes() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		Error chunkError = new Error("chunk task failed");
		given(notificationService.sendPushOnly(eq(List.of(new PushTarget(1L, 11L, "t-11"))), any()))
				.willThrow(chunkError);

		assertThatThrownBy(() -> batchService(1, 2, Runnable::run).sendDailyQuestionOpenedNotifications())
				.isSameAs(chunkError);

		verify(teamMemberRepository, times(1)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0,
				NotificationBatchRunStatus.FAILED, NOW, null);
	}

	@Test
	@DisplayName("병렬(병렬도 2): 세마포어를 기다리는 동안 앞 청크의 limiter 대기가 인터럽트되면, 획득 뒤 확인해 제출을 멈추고 예외 없이 FAILED로 끝낸다")
	void stopsSubmittingAfterPermitWhenChunkIsInterrupted() throws InterruptedException {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		// 첫 청크는 2번째 페이지 조회가 시작된 뒤에 인터럽트된다(조회 전 확인에 걸리지 않게).
		CountDownLatch secondPageStarted = new CountDownLatch(1);
		willAnswer(invocation -> {
			awaitLatch(secondPageStarted);
			throw new InterruptedException("shutdown");
		}).given(rateLimiter).acquire(1);
		ThreadPoolExecutor pool = (ThreadPoolExecutor)pool(2);
		willAnswer(invocation -> {
			secondPageStarted.countDown();
			awaitCompletedTasks(pool, 1);
			return List.of(2L);
		}).given(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 1L, 1);

		assertThatCode(() -> batchService(1, 2, pool).sendDailyQuestionOpenedNotifications())
				.doesNotThrowAnyException();

		verify(teamMemberRepository, times(2)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(deviceTokenRepository, never()).findTokenRowsByMemberIds(List.of(2L));
		verify(rateLimiter, times(1)).acquire(anyInt());
		verify(notificationService, never()).sendPushOnly(any(), any());
		assertThat(pool.getCompletedTaskCount()).isEqualTo(1L);
		verify(batchRunRepository, never()).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0,
				NotificationBatchRunStatus.FAILED, NOW, null);
		assertThat(sendCount("failure")).isEqualTo(1.0);
		assertThat(sendCount("success")).isEqualTo(0.0);
	}

	@Test
	@DisplayName("병렬도 2(동기 executor): 청크의 limiter 대기가 인터럽트되면 다음 페이지를 읽기 전에 확인해 제출을 멈춘다")
	void stopsReadingPagesWhenChunkIsInterrupted() throws InterruptedException {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		willThrow(new InterruptedException("shutdown")).given(rateLimiter).acquire(1);

		try {
			assertThatCode(() -> batchService(1, 2, Runnable::run).sendDailyQuestionOpenedNotifications())
					.doesNotThrowAnyException();
		} finally {
			// 동기 executor라 이 테스트 스레드의 플래그다. 다른 테스트에 남지 않게 지운다.
			Thread.interrupted();
		}

		verify(teamMemberRepository, times(1)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(notificationService, never()).sendPushOnly(any(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0,
				NotificationBatchRunStatus.FAILED, NOW, null);
	}

	@Test
	@DisplayName("FCM이 설정되지 않았으면 대상 조회와 발송 없이 끝낸다")
	void skipsWhenPushIsNotAvailable() {
		given(notificationService.isPushAvailable()).willReturn(false);

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifyNoInteractions(teamMemberRepository, deviceTokenRepository, batchRunRepository);
		verify(notificationService, never()).sendPushOnly(any(), any());
		verify(notificationService, never()).send(any(), any());
		assertThat(meterRegistry.getMeters()).isEmpty();
	}

	@Test
	@DisplayName("대상이 0명이면 페이지를 한 번 읽고 토큰 조회·발송 없이 대상 수 0을 기록한다")
	void recordsZeroRecipientsWithoutSending() {
		givenPushAvailable();
		givenCount(0L);
		givenPage(0L, 1000, List.of());

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifyNoInteractions(deviceTokenRepository);
		verify(notificationService, never()).sendPushOnly(any(), any());
		DistributionSummary recipients = meterRegistry.get("notification.batch.recipients")
				.tag("type", TYPE)
				.summary();
		assertThat(recipients.count()).isEqualTo(1L);
		assertThat(recipients.totalAmount()).isEqualTo(0.0);
		assertThat(sendCount("success")).isEqualTo(0.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
	}

	@Test
	@DisplayName("실행당 대상 수는 count 쿼리 결과로 summary에 기록한다")
	void recordsRecipientCountFromCountQuery() {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1000, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		DistributionSummary recipients = meterRegistry.get("notification.batch.recipients")
				.tag("type", TYPE)
				.summary();
		assertThat(recipients.count()).isEqualTo(1L);
		assertThat(recipients.totalAmount()).isEqualTo(2.0);
	}

	@Test
	@DisplayName("대상 수 count 쿼리가 실패하면 페이지 조회·발송·지표 없이 예외를 전파한다")
	void propagatesCountFailureWithoutSendingOrMetrics() {
		givenPushAvailable();
		given(teamMemberRepository.countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		)).willThrow(new RuntimeException("db down"));

		assertThatThrownBy(() -> batchService(1000).sendDailyQuestionOpenedNotifications())
				.isInstanceOf(RuntimeException.class)
				.hasMessage("db down");

		verify(teamMemberRepository, never()).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verifyNoInteractions(deviceTokenRepository);
		verify(notificationService, never()).sendPushOnly(any(), any());
		assertThat(meterRegistry.getMeters()).isEmpty();
	}

	@Test
	@DisplayName("배치 경로는 알림을 저장하지 않고, 푸시 data에는 notificationId 없이 type만 넣는다")
	void doesNotSaveNotificationAndSendsTypeOnlyData() {
		NotificationPersistService notificationPersistService = mock(NotificationPersistService.class);
		PushSender pushSender = mock(PushSender.class);
		given(pushSender.isAvailable()).willReturn(true);
		given(pushSender.send(anyList(), any())).willReturn(List.of(PushResult.success()));
		NotificationService realNotificationService = new NotificationService(
				notificationPersistService,
				mock(NotificationRepository.class),
				teamMemberRepository,
				mock(FeedImageRepository.class),
				mock(DefaultProfileImageResolver.class),
				mock(ImageUrlResolver.class),
				pushSender
		);
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));

		new DailyQuestionOpenedNotificationBatchService(
				teamMemberRepository,
				deviceTokenRepository,
				realNotificationService,
				properties(1000, 1),
				meterRegistry,
				Runnable::run,
				batchRunService(),
				kstDateProvider
		).sendDailyQuestionOpenedNotifications();

		verify(notificationPersistService, never()).saveForActiveMember(any(), any(), anyBoolean());
		verify(notificationPersistService, never()).deleteDeviceTokens(anyList());
		verify(pushSender).send(List.of("t-11"), new PushMessage(TITLE, BODY, Map.of("type", TYPE)));
		assertThat(sendCount("success")).isEqualTo(1.0);
	}

	@Test
	@DisplayName("실행마다 Properties의 속도·램프업으로 limiter를 만들고, 묶음을 보내기 전에 토큰 수만큼 acquire한다")
	void acquiresBundleTokensFromLimiterBuiltWithPropertiesBeforeSending() throws InterruptedException {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L), concat(rows(1L, 300), rows(2L, 201), rows(3L, 100)));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		assertThat(limiterArgs).containsExactly(List.of(8000, 60));
		InOrder inOrder = inOrder(rateLimiter, notificationService);
		inOrder.verify(rateLimiter).acquire(300);
		inOrder.verify(notificationService).sendPushOnly(eq(targets(1L, 300)), any());
		inOrder.verify(rateLimiter).acquire(301);
		inOrder.verify(notificationService).sendPushOnly(eq(concat(targets(2L, 201), targets(3L, 100))), any());
		verifyNoMoreInteractions(rateLimiter);
		assertThat(backoffSleeps).isEmpty();
		assertThat(timer("notification.batch.rate.wait.duration").count()).isEqualTo(2L);
		assertThat(retryCount("quota") + retryCount("server") + exhaustedCount()).isEqualTo(0.0);
	}

	@Test
	@DisplayName("429 결과면 limiter 전체를 Retry-After만큼 멈춘 뒤 재시도 대상 토큰만 다시 보내고, 성공하면 더 보내지 않는다")
	void pausesLimiterForRetryAfterAndResendsOnlyQuotaExceededTokens() throws InterruptedException {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1000, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"), row(12L, 1L, "t-12"), row(21L, 2L, "t-21"));
		List<PushTarget> all = List.of(
				new PushTarget(1L, 11L, "t-11"), new PushTarget(1L, 12L, "t-12"), new PushTarget(2L, 21L, "t-21"));
		List<PushTarget> quotaExceeded = List.of(new PushTarget(1L, 12L, "t-12"), new PushTarget(2L, 21L, "t-21"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(quotaExceeded, true, Duration.ofSeconds(5)));
		given(notificationService.sendPushOnly(eq(quotaExceeded), any())).willReturn(PushOnlyResult.empty());

		batchService(1000).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(rateLimiter, notificationService);
		inOrder.verify(rateLimiter).acquire(3);
		inOrder.verify(notificationService).sendPushOnly(eq(all), any());
		inOrder.verify(rateLimiter).pauseFor(Duration.ofSeconds(5));
		inOrder.verify(rateLimiter).acquire(2);
		inOrder.verify(notificationService).sendPushOnly(eq(quotaExceeded), any());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		verifyNoMoreInteractions(rateLimiter);
		// 429는 작업 스레드 백오프가 아니라 limiter 멈춤으로 기다린다.
		assertThat(backoffSleeps).isEmpty();
		assertThat(retryCount("quota")).isEqualTo(2.0);
		assertThat(retryCount("server")).isEqualTo(0.0);
		assertThat(exhaustedCount()).isEqualTo(0.0);
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
		assertThat(pushCalls()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("429 결과에 Retry-After가 없으면 quota-default-wait-seconds만큼 limiter를 멈춘다")
	void pausesLimiterForDefaultWaitWhenRetryAfterIsMissing() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(all, true, null))
				.willReturn(PushOnlyResult.empty());

		batchService(new DailyQuestionOpenedNotificationProperties(null, 1000, 1, null, null, null, null, 7, null),
				Runnable::run, notificationService).sendDailyQuestionOpenedNotifications();

		verify(rateLimiter).pauseFor(Duration.ofSeconds(7));
		verify(notificationService, times(2)).sendPushOnly(eq(all), any());
		assertThat(retryCount("quota")).isEqualTo(1.0);
	}

	@Test
	@DisplayName("5xx 결과가 계속되면 1→2→4초 백오프로 3회 재시도한 뒤 남은 토큰을 소진으로 세고, 회원 집계는 success다")
	void retriesServerErrorsWithExponentialBackoffAndCountsExhausted() throws InterruptedException {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1000, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"), row(21L, 2L, "t-21"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"), new PushTarget(2L, 21L, "t-21"));
		List<PushTarget> unavailable = List.of(new PushTarget(2L, 21L, "t-21"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(unavailable, false, null));
		given(notificationService.sendPushOnly(eq(unavailable), any()))
				.willReturn(new PushOnlyResult(unavailable, false, null));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		assertThat(backoffSleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4));
		verify(notificationService, times(1)).sendPushOnly(eq(all), any());
		verify(notificationService, times(3)).sendPushOnly(eq(unavailable), any());
		verify(notificationService, times(4)).sendPushOnly(anyList(), any());
		verify(rateLimiter, never()).pauseFor(any());
		verify(rateLimiter).acquire(2);
		verify(rateLimiter, times(3)).acquire(1);
		assertThat(retryCount("server")).isEqualTo(3.0);
		assertThat(retryCount("quota")).isEqualTo(0.0);
		assertThat(exhaustedCount()).isEqualTo(1.0);
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
		assertThat(pushCalls()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("max-retries 설정만큼만 재시도한다")
	void retriesUpToConfiguredMaxRetries() {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any())).willReturn(new PushOnlyResult(all, false, null));

		batchService(new DailyQuestionOpenedNotificationProperties(null, 1000, 1, null, null, 1, 250, null, null),
				Runnable::run, notificationService).sendDailyQuestionOpenedNotifications();

		assertThat(backoffSleeps).containsExactly(Duration.ofMillis(250));
		verify(notificationService, times(2)).sendPushOnly(eq(all), any());
		assertThat(exhaustedCount()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("재시도를 다 썼을 때 마지막 결과가 429면 다시 보내지 않고 limiter만 Retry-After만큼 멈춘다")
	void pausesLimiterWithoutResendingWhenRetriesExhaustOnQuotaExceeded() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(all, true, Duration.ofSeconds(5)));

		batchService(new DailyQuestionOpenedNotificationProperties(null, 1000, 1, null, null, 1, null, null, null),
				Runnable::run, notificationService).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(rateLimiter, notificationService);
		inOrder.verify(rateLimiter).acquire(1);
		inOrder.verify(notificationService).sendPushOnly(eq(all), any());
		inOrder.verify(rateLimiter).pauseFor(Duration.ofSeconds(5));
		inOrder.verify(rateLimiter).acquire(1);
		inOrder.verify(notificationService).sendPushOnly(eq(all), any());
		inOrder.verify(rateLimiter).pauseFor(Duration.ofSeconds(5));
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		verifyNoMoreInteractions(rateLimiter);
		assertThat(backoffSleeps).isEmpty();
		assertThat(retryCount("quota")).isEqualTo(1.0);
		assertThat(exhaustedCount()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("재시도를 다 썼을 때 마지막 결과가 5xx면 앞에서 429가 있었어도 끝에 limiter를 멈추지 않는다")
	void doesNotPauseLimiterWhenRetriesExhaustOnServerError() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(all, true, Duration.ofSeconds(5)))
				.willReturn(new PushOnlyResult(all, false, null));

		batchService(new DailyQuestionOpenedNotificationProperties(null, 1000, 1, null, null, 1, null, null, null),
				Runnable::run, notificationService).sendDailyQuestionOpenedNotifications();

		verify(rateLimiter, times(1)).pauseFor(any());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(exhaustedCount()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("429 Retry-After가 상한(기본 120초)보다 길면 limiter 멈춤을 120초로 자른다")
	void capsQuotaPauseAtDefaultMaxWait() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(all, true, Duration.ofSeconds(3600)))
				.willReturn(PushOnlyResult.empty());

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(rateLimiter).pauseFor(Duration.ofSeconds(120));
		verify(rateLimiter, times(1)).pauseFor(any());
		verify(notificationService, times(2)).sendPushOnly(eq(all), any());
	}

	@Test
	@DisplayName("quota-max-wait-seconds를 설정하면 Retry-After와 기본 대기 모두 그 값으로 자르고, 상한 이하면 그대로 쓴다")
	void capsQuotaPauseAtConfiguredMaxWait() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(all, true, Duration.ofSeconds(45)))
				.willReturn(new PushOnlyResult(all, true, null))
				.willReturn(new PushOnlyResult(all, true, Duration.ofSeconds(20)))
				.willReturn(PushOnlyResult.empty());

		// 기본 대기 300초, 상한 30초: 45초 → 30초, 기본 300초 → 30초, 20초는 그대로
		batchService(new DailyQuestionOpenedNotificationProperties(null, 1000, 1, null, null, null, null, 300, 30),
				Runnable::run, notificationService).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(rateLimiter);
		inOrder.verify(rateLimiter, times(2)).pauseFor(Duration.ofSeconds(30));
		inOrder.verify(rateLimiter).pauseFor(Duration.ofSeconds(20));
		verify(rateLimiter, times(3)).pauseFor(any());
		verify(notificationService, times(4)).sendPushOnly(eq(all), any());
	}

	@Test
	@DisplayName("5xx 재시도에서 성공하면 더 보내지 않는다(발송 2회 고정)")
	void stopsRetryingOnceRetrySucceeds() {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"), row(12L, 1L, "t-12"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"), new PushTarget(1L, 12L, "t-12"));
		List<PushTarget> unavailable = List.of(new PushTarget(1L, 12L, "t-12"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(unavailable, false, null));
		given(notificationService.sendPushOnly(eq(unavailable), any())).willReturn(PushOnlyResult.empty());

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(backoffSleeps).containsExactly(Duration.ofSeconds(1));
		assertThat(retryCount("server")).isEqualTo(1.0);
		assertThat(exhaustedCount()).isEqualTo(0.0);
		assertThat(sendCount("success")).isEqualTo(1.0);
	}

	@Test
	@DisplayName("실제 NotificationService: FAILED 토큰은 다시 보내지 않고 RETRYABLE 토큰만 다시 보낸다")
	void doesNotResendFailedTokensButResendsRetryableTokens() {
		PushSender pushSender = mock(PushSender.class);
		given(pushSender.isAvailable()).willReturn(true);
		PushMessage message = new PushMessage(TITLE, BODY, Map.of("type", TYPE));
		given(pushSender.send(List.of("t-11", "t-21"), message)).willReturn(List.of(
				PushResult.failed("INVALID_ARGUMENT", "bad"),
				PushResult.retryable("UNAVAILABLE", "try later", null)));
		given(pushSender.send(List.of("t-21"), message)).willReturn(List.of(PushResult.success()));
		NotificationService realNotificationService = realNotificationService(pushSender);
		givenCount(2L);
		givenPage(0L, 1000, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"), row(21L, 2L, "t-21"));

		batchService(properties(1000, 1), Runnable::run, realNotificationService).sendDailyQuestionOpenedNotifications();

		verify(pushSender).send(List.of("t-11", "t-21"), message);
		verify(pushSender).send(List.of("t-21"), message);
		verify(pushSender, never()).send(eq(List.of("t-11")), any());
		verify(pushSender, times(2)).send(anyList(), any());
		assertThat(backoffSleeps).containsExactly(Duration.ofSeconds(1));
		assertThat(retryCount("server")).isEqualTo(1.0);
		assertThat(exhaustedCount()).isEqualTo(0.0);
		assertThat(sendCount("success")).isEqualTo(2.0);
	}

	@Test
	@DisplayName("결과에 재시도 대상이 없으면 다시 보내지 않고 멈춤·백오프도 없다")
	void doesNotRetryWhenNoRetryTargets() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		verify(rateLimiter, never()).pauseFor(any());
		verify(rateLimiter, times(1)).acquire(anyInt());
		assertThat(backoffSleeps).isEmpty();
		assertThat(retryCount("quota") + retryCount("server") + exhaustedCount()).isEqualTo(0.0);
	}

	@Test
	@DisplayName("재시도 중 발송이 예외를 던지면 그 묶음 회원을 failure로 세고 재시도를 멈춘다")
	void countsBundleAsFailureAndStopsWhenRetryThrows() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L), row(11L, 1L, "t-11"), row(21L, 2L, "t-21"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"), new PushTarget(2L, 21L, "t-21"));
		List<PushTarget> unavailable = List.of(new PushTarget(2L, 21L, "t-21"));
		given(notificationService.sendPushOnly(eq(all), any()))
				.willReturn(new PushOnlyResult(unavailable, false, null));
		given(notificationService.sendPushOnly(eq(unavailable), any()))
				.willThrow(new RuntimeException("token delete failed"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		assertThat(backoffSleeps).containsExactly(Duration.ofSeconds(1));
		assertThat(retryCount("server")).isEqualTo(1.0);
		assertThat(exhaustedCount()).isEqualTo(0.0);
		// 회원 1, 2는 묶음 실패, 토큰 없는 회원 3은 success
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(sendCount("failure")).isEqualTo(2.0);
	}

	@Test
	@DisplayName("첫 발송 전 limiter 대기가 인터럽트되면 그 묶음을 보내지 않고 failure로 세며, 인터럽트 플래그를 되살린다")
	void skipsBundleAndRestoresInterruptFlagWhenAcquireIsInterrupted() throws InterruptedException {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		willThrow(new InterruptedException("shutdown")).given(rateLimiter).acquire(1);

		boolean interrupted;
		try {
			batchService(1000).sendDailyQuestionOpenedNotifications();
		} finally {
			// 동기 executor라 이 테스트 스레드의 플래그다. 다른 테스트에 남지 않게 지운다.
			interrupted = Thread.interrupted();
		}

		assertThat(interrupted).isTrue();
		verify(notificationService, never()).sendPushOnly(any(), any());
		assertThat(sendCount("failure")).isEqualTo(1.0);
		assertThat(sendCount("success")).isEqualTo(0.0);
		assertThat(pushCalls()).isEqualTo(0.0);
		assertThat(timer("notification.batch.rate.wait.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("재시도 백오프가 인터럽트되면 남은 토큰을 소진으로 세고 재시도를 멈추며, 회원은 success이고 인터럽트 플래그를 되살린다")
	void stopsRetryingAndRestoresInterruptFlagWhenBackoffIsInterrupted() {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any())).willReturn(new PushOnlyResult(all, false, null));
		DailyQuestionOpenedNotificationBatchService batchService = new DailyQuestionOpenedNotificationBatchService(
				teamMemberRepository, deviceTokenRepository, notificationService, properties(1000, 1), meterRegistry,
				Runnable::run, clock, (ratePerSecond, rampUpSeconds) -> rateLimiter,
				duration -> {
					throw new InterruptedException("shutdown");
				}, batchRunService(), kstDateProvider);

		boolean interrupted;
		try {
			batchService.sendDailyQuestionOpenedNotifications();
		} finally {
			interrupted = Thread.interrupted();
		}

		assertThat(interrupted).isTrue();
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		assertThat(retryCount("server")).isEqualTo(0.0);
		assertThat(exhaustedCount()).isEqualTo(1.0);
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
	}

	@Test
	@DisplayName("실제 limiter(가짜 시계): acquire 대기 시간을 rate.wait.duration에 남기고, 429 멈춤 대기도 들어간다")
	void recordsLimiterWaitIncludingPauseInRateWaitDuration() {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), rows(1L, 5));
		List<PushTarget> all = targets(1L, 5);
		List<Instant> sendTimes = new ArrayList<>();
		willAnswer(invocation -> {
			sendTimes.add(clock.instant());
			return sendTimes.size() == 1 ? new PushOnlyResult(all, true, Duration.ofSeconds(3)) : PushOnlyResult.empty();
		}).given(notificationService).sendPushOnly(eq(all), any());
		// 속도 10/s, 램프업 1초: 5개는 0.5초. 3초 멈춘 뒤 5개는 다시 0.5초.
		DailyQuestionOpenedNotificationProperties properties =
				new DailyQuestionOpenedNotificationProperties(null, 1000, 1, 10, 1, null, null, null, null);
		List<Duration> limiterSleeps = new ArrayList<>();

		batchService(properties, Runnable::run, notificationService, (ratePerSecond, rampUpSeconds) ->
				new PushRateLimiter(ratePerSecond, rampUpSeconds, clock, duration -> {
					limiterSleeps.add(duration);
					clock.advance(duration);
				})).sendDailyQuestionOpenedNotifications();

		assertThat(sendTimes).containsExactly(START.plusMillis(500), START.plusMillis(4000));
		assertThat(limiterSleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(3500));
		Timer rateWait = timer("notification.batch.rate.wait.duration");
		assertThat(rateWait.count()).isEqualTo(2L);
		assertThat(rateWait.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(4000.0);
		assertThat(backoffSleeps).isEmpty();
	}

	@Test
	@DisplayName("Properties 빈의 cron으로 KST 기준 실행된다")
	void isScheduledWithPropertiesCronInKst() throws NoSuchMethodException {
		Scheduled scheduled = DailyQuestionOpenedNotificationBatchService.class
				.getMethod("sendDailyQuestionOpenedNotifications")
				.getAnnotation(Scheduled.class);

		assertThat(scheduled).isNotNull();
		assertThat(scheduled.cron()).isEqualTo(
				"#{@'notification.daily-question-opened-"
						+ "kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties'.cron()}"
		);
		assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
		assertThat(scheduled.zone()).isEqualTo(KstDateProvider.KST_ZONE_ID);
	}

	@Test
	@DisplayName("선점(새로 넣음): KST 오늘 날짜로 행을 넣고 커서 0부터 보내며, 청크마다 커서를 옮기고 끝나면 COMPLETED로 바꾼다")
	void startsFromZeroAndCompletesWhenRowIsInserted() {
		givenPushAvailable();
		given(batchRunRepository.insertIfAbsent("DAILY_QUESTION_OPENED", KST_TODAY, "RUNNING", NOW)).willReturn(1);
		givenCount(3L);
		givenPage(0L, 2, List.of(1L, 2L));
		givenPage(2L, 2, List.of(3L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"));
		givenTokens(List.of(3L), row(31L, 3L, "t-31"));

		batchService(2).sendDailyQuestionOpenedNotifications();

		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(1L, 11L, "t-11"))), any());
		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(3L, 31L, "t-31"))), any());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		InOrder inOrder = inOrder(batchRunRepository);
		inOrder.verify(batchRunRepository).insertIfAbsent("DAILY_QUESTION_OPENED", KST_TODAY, "RUNNING", NOW);
		inOrder.verify(batchRunRepository).findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, KST_TODAY);
		inOrder.verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 2L, NOW);
		inOrder.verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 3L, NOW);
		inOrder.verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED, NOW, NOW);
		verifyNoMoreInteractions(batchRunRepository);
		assertThat(sendCount("success")).isEqualTo(3.0);
	}

	@Test
	@DisplayName("선점(COMPLETED): 같은 날 이미 끝난 실행이면 대상 조회·발송·상태 변경 없이 건너뛴다")
	void skipsWhenTodayRunIsCompleted() {
		givenPushAvailable();
		givenExistingRun(batchRun(NotificationBatchRunStatus.COMPLETED, 500L, 0, NOW.minusHours(1)));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifySkippedWithoutSending();
	}

	@Test
	@DisplayName("선점(최근 RUNNING): heartbeat가 정확히 30분 전이면 아직 진행 중으로 보고 건너뛴다")
	void skipsWhenRunningHeartbeatIsWithinThirtyMinutes() {
		givenPushAvailable();
		givenExistingRun(batchRun(NotificationBatchRunStatus.RUNNING, 500L, 0, NOW.minusMinutes(30)));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifySkippedWithoutSending();
	}

	@Test
	@DisplayName("선점(오래된 RUNNING): heartbeat가 30분 넘게 멈췄으면 읽은 상태·heartbeat 조건으로 선점하고 커서 다음 회원부터 이어 보낸다")
	void resumesStaleRunningFromCursor() {
		givenPushAvailable();
		LocalDateTime staleHeartbeat = NOW.minusMinutes(30).minusNanos(1_000);
		givenExistingRun(batchRun(NotificationBatchRunStatus.RUNNING, 500L, 0, staleHeartbeat));
		given(batchRunRepository.claim(RUN_ID, NotificationBatchRunStatus.RUNNING, staleHeartbeat,
				NotificationBatchRunStatus.RUNNING, NOW)).willReturn(1);
		givenCount(10L);
		givenPage(500L, 1000, List.of(501L));
		givenTokens(List.of(501L), row(5011L, 501L, "t-5011"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifyResumedFrom(500L, 501L, 1, new PushTarget(501L, 5011L, "t-5011"));
	}

	@Test
	@DisplayName("선점(FAILED, resume_count 2 < 3): 조건부 UPDATE로 선점하고 커서 다음 회원부터 이어 보낸다")
	void resumesFailedRunUnderResumeLimitFromCursor() {
		givenPushAvailable();
		LocalDateTime failedAt = NOW.minusMinutes(1);
		givenExistingRun(batchRun(NotificationBatchRunStatus.FAILED, 300L, 2, failedAt));
		given(batchRunRepository.claim(RUN_ID, NotificationBatchRunStatus.FAILED, failedAt,
				NotificationBatchRunStatus.RUNNING, NOW)).willReturn(1);
		givenCount(10L);
		givenPage(300L, 1000, List.of(301L));
		givenTokens(List.of(301L), row(3011L, 301L, "t-3011"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifyResumedFrom(300L, 301L, 3, new PushTarget(301L, 3011L, "t-3011"));
	}

	@Test
	@DisplayName("선점(FAILED 소진): resume_count가 3이면 선점하지 않고 건너뛴다")
	void skipsFailedRunWhenResumesAreExhausted() {
		givenPushAvailable();
		givenExistingRun(batchRun(NotificationBatchRunStatus.FAILED, 300L, 3, NOW.minusHours(1)));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifySkippedWithoutSending();
	}

	@Test
	@DisplayName("선점: 조건부 UPDATE 영향 행이 0이면(다른 인스턴스가 먼저 선점) 발송 없이 건너뛴다")
	void skipsWhenClaimUpdateAffectsNoRow() {
		givenPushAvailable();
		LocalDateTime staleHeartbeat = NOW.minusHours(1);
		givenExistingRun(batchRun(NotificationBatchRunStatus.RUNNING, 500L, 0, staleHeartbeat));
		given(batchRunRepository.claim(RUN_ID, NotificationBatchRunStatus.RUNNING, staleHeartbeat,
				NotificationBatchRunStatus.RUNNING, NOW)).willReturn(0);

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifyNoInteractions(teamMemberRepository, deviceTokenRepository);
		verify(notificationService, never()).sendPushOnly(any(), any());
		verify(batchRunRepository, never()).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository, never()).finish(any(), any(), anyInt(), any(), any(), any());
	}

	@Test
	@DisplayName("선점 INSERT가 실패하면 같은 예외를 전파하고 대상 조회·발송·상태 변경을 하지 않는다")
	void propagatesInsertFailureWithoutSending() {
		givenPushAvailable();
		RuntimeException insertFailure = new RuntimeException("insert failed");
		given(batchRunRepository.insertIfAbsent(anyString(), any(), anyString(), any())).willThrow(insertFailure);

		assertThatThrownBy(() -> batchService(1000).sendDailyQuestionOpenedNotifications()).isSameAs(insertFailure);

		verifyNoInteractions(teamMemberRepository, deviceTokenRepository);
		verify(notificationService, never()).sendPushOnly(any(), any());
		verify(batchRunRepository, never()).finish(any(), any(), anyInt(), any(), any(), any());
		assertThat(meterRegistry.getMeters()).isEmpty();
	}

	@Test
	@DisplayName("재개 스케줄러: 오늘 행이 없으면 행을 넣지 않고 아무것도 하지 않는다")
	void resumeDoesNothingWhenTodayRunIsMissing() {
		givenPushAvailable();
		given(batchRunRepository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, KST_TODAY))
				.willReturn(Optional.empty());

		batchService(1000).resumeDailyQuestionOpenedNotifications();

		verify(batchRunRepository, never()).insertIfAbsent(anyString(), any(), anyString(), any());
		verifySkippedWithoutSending();
	}

	@Test
	@DisplayName("재개 스케줄러: 오늘 행이 오래된 RUNNING이면 행을 넣지 않고 선점해 커서 다음 회원부터 이어 보낸다")
	void resumeContinuesStaleRunningFromCursor() {
		givenPushAvailable();
		LocalDateTime staleHeartbeat = NOW.minusMinutes(31);
		given(batchRunRepository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, KST_TODAY))
				.willReturn(Optional.of(batchRun(NotificationBatchRunStatus.RUNNING, 500L, 1, staleHeartbeat)));
		given(batchRunRepository.claim(RUN_ID, NotificationBatchRunStatus.RUNNING, staleHeartbeat,
				NotificationBatchRunStatus.RUNNING, NOW)).willReturn(1);
		givenCount(10L);
		givenPage(500L, 1000, List.of(501L));
		givenTokens(List.of(501L), row(5011L, 501L, "t-5011"));

		batchService(1000).resumeDailyQuestionOpenedNotifications();

		verify(batchRunRepository, never()).insertIfAbsent(anyString(), any(), anyString(), any());
		verifyResumedFrom(500L, 501L, 2, new PushTarget(501L, 5011L, "t-5011"));
	}

	@Test
	@DisplayName("재개 스케줄러: FCM이 설정되지 않았으면 진행 기록을 읽지 않는다")
	void resumeSkipsWhenPushIsNotAvailable() {
		given(notificationService.isPushAvailable()).willReturn(false);

		batchService(1000).resumeDailyQuestionOpenedNotifications();

		verifyNoInteractions(teamMemberRepository, deviceTokenRepository, batchRunRepository);
	}

	@Test
	@DisplayName("재개 스케줄러는 기동 5분 뒤부터, 이전 실행이 끝난 뒤 5분 간격으로 돈다")
	void resumeIsScheduledWithFiveMinuteFixedDelay() throws NoSuchMethodException {
		Scheduled scheduled = DailyQuestionOpenedNotificationBatchService.class
				.getMethod("resumeDailyQuestionOpenedNotifications")
				.getAnnotation(Scheduled.class);

		assertThat(scheduled).isNotNull();
		assertThat(scheduled.fixedDelay()).isEqualTo(5L);
		assertThat(scheduled.initialDelay()).isEqualTo(5L);
		assertThat(scheduled.timeUnit()).isEqualTo(TimeUnit.MINUTES);
		assertThat(scheduled.cron()).isEmpty();
	}

	@Test
	@DisplayName("키셋 페이지 조회가 실패하면 앞 청크 커서까지 옮긴 뒤 FAILED로 바꾸고 같은 예외 객체를 전파한다")
	void marksFailedThenPropagatesSamePageFailure() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 2, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L), row(11L, 1L, "t-11"));
		RuntimeException pageFailure = new RuntimeException("page query failed");
		given(teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 2L, 2))
				.willThrow(pageFailure);

		assertThatThrownBy(() -> batchService(2).sendDailyQuestionOpenedNotifications()).isSameAs(pageFailure);

		InOrder inOrder = inOrder(batchRunRepository);
		inOrder.verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 2L, NOW);
		inOrder.verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED, NOW, null);
		verify(batchRunRepository, never()).finish(eq(RUN_ID), any(), anyInt(), eq(NotificationBatchRunStatus.COMPLETED), any(), any());
	}

	@Test
	@DisplayName("FAILED UPDATE가 실패해도 원래 페이지 조회 예외 객체를 그대로 전파한다")
	void propagatesOriginalFailureWhenMarkingFailedFails() {
		givenPushAvailable();
		givenCount(1L);
		RuntimeException pageFailure = new RuntimeException("page query failed");
		given(teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 0L, 1000))
				.willThrow(pageFailure);
		given(batchRunRepository.finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED, NOW, null))
				.willThrow(new RuntimeException("db down"));

		assertThatThrownBy(() -> batchService(1000).sendDailyQuestionOpenedNotifications()).isSameAs(pageFailure);

		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED, NOW, null);
	}

	@Test
	@DisplayName("선점 뒤 대상 수 조회가 실패하면 FAILED로 바꾸고 같은 예외 객체를 전파한다")
	void marksFailedWhenCountFails() {
		givenPushAvailable();
		RuntimeException countFailure = new RuntimeException("db down");
		given(teamMemberRepository.countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE)).willThrow(countFailure);

		assertThatThrownBy(() -> batchService(1000).sendDailyQuestionOpenedNotifications()).isSameAs(countFailure);

		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED, NOW, null);
		verify(notificationService, never()).sendPushOnly(any(), any());
	}

	@Test
	@DisplayName("청크 작업에서 Error가 빠져나오면 그 청크는 커서를 옮기지 않고, FAILED로 바꾼 뒤 같은 Error 객체를 전파한다")
	void marksFailedAndDoesNotAdvanceCursorPastChunkWithEscapedError() {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		Error chunkError = new Error("chunk task failed");
		given(notificationService.sendPushOnly(eq(List.of(new PushTarget(2L, 21L, "t-21"))), any()))
				.willThrow(chunkError);

		assertThatThrownBy(() -> batchService(1).sendDailyQuestionOpenedNotifications()).isSameAs(chunkError);

		InOrder inOrder = inOrder(batchRunRepository);
		inOrder.verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 1L, NOW);
		inOrder.verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.FAILED, NOW, null);
		verify(batchRunRepository, never()).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 2L, NOW);
		verify(batchRunRepository, never()).finish(eq(RUN_ID), any(), anyInt(), eq(NotificationBatchRunStatus.COMPLETED), any(), any());
	}

	@Test
	@DisplayName("COMPLETED UPDATE가 실패해도 예외 없이 정상 반환하고 배치 종료 지표를 남긴다")
	void returnsNormallyWhenMarkingCompletedFails() {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		given(batchRunRepository.finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED, NOW, NOW))
				.willThrow(new RuntimeException("db down"));

		assertThatCode(() -> batchService(1000).sendDailyQuestionOpenedNotifications()).doesNotThrowAnyException();

		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED, NOW, NOW);
		verify(batchRunRepository, never()).finish(eq(RUN_ID), any(), anyInt(), eq(NotificationBatchRunStatus.FAILED), any(), any());
		assertThat(timer("notification.batch.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("커서 UPDATE가 실패해도 다음 청크 발송을 계속하고, 다음 완료 때 더 뒤 커서를 쓴다")
	void continuesSendingWhenCursorUpdateFails() {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		givenPage(2L, 1, List.of());
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		given(batchRunRepository.advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 1L, NOW)).willThrow(new RuntimeException("db down"));

		assertThatCode(() -> batchService(1).sendDailyQuestionOpenedNotifications()).doesNotThrowAnyException();

		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(2L, 21L, "t-21"))), any());
		verify(notificationService, times(2)).sendPushOnly(anyList(), any());
		verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 2L, NOW);
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED, NOW, NOW);
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
	}

	@Test
	@DisplayName("병렬(병렬도 2): 뒤 청크들이 먼저 끝나도 커서는 옮기지 않고, 첫 청크가 끝나면 연속 완료 구간의 끝까지 한 번에 옮긴다")
	void advancesCursorOnlyToEndOfContiguousCompletedChunks() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		givenPage(2L, 1, List.of(3L));
		givenPage(3L, 1, List.of());
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		givenTokens(List.of(3L), row(31L, 3L, "t-31"));
		List<PushTarget> firstBundle = List.of(new PushTarget(1L, 11L, "t-11"));
		CountDownLatch releaseFirst = new CountDownLatch(1);
		willAnswer(invocation -> {
			if (firstBundle.equals(invocation.getArgument(0)) && !releaseFirst.await(5, TimeUnit.SECONDS)) {
				throw new AssertionError("first chunk was not released");
			}
			return PushOnlyResult.empty();
		}).given(notificationService).sendPushOnly(any(), any());
		ThreadPoolExecutor pool = (ThreadPoolExecutor)pool(2);
		FutureTask<Void> batch = new FutureTask<>(
				batchService(1, 2, pool)::sendDailyQuestionOpenedNotifications, null);
		start(batch);

		// 첫 청크가 한 스레드를 막고 있는 동안 2·3번째 청크 작업이 다른 스레드에서 모두 끝날 때까지 기다린다.
		awaitCompletedTasks(pool, 2);
		verify(notificationService).sendPushOnly(eq(List.of(new PushTarget(3L, 31L, "t-31"))), any());
		verify(batchRunRepository, never()).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		releaseFirst.countDown();

		assertThatCode(() -> batch.get(5, TimeUnit.SECONDS)).doesNotThrowAnyException();
		verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 3L, NOW);
		verify(batchRunRepository, times(1)).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, NotificationBatchRunStatus.COMPLETED, NOW, NOW);
	}

	@Test
	@DisplayName("첫 acquire가 인터럽트된 청크는 끝난 것으로 치지 않아 커서가 그 앞에서 멈추고, 다음 청크는 제출하지 않으며, 배치는 예외 없이 끝나고 COMPLETED 대신 FAILED로 기록한다")
	void doesNotAdvanceCursorPastInterruptedChunkAndMarksFailed() throws InterruptedException {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		AtomicInteger acquires = new AtomicInteger();
		willAnswer(invocation -> {
			if (acquires.incrementAndGet() == 2) {
				throw new InterruptedException("shutdown");
			}
			return null;
		}).given(rateLimiter).acquire(anyInt());

		boolean interrupted;
		try {
			assertThatCode(() -> batchService(1).sendDailyQuestionOpenedNotifications()).doesNotThrowAnyException();
		} finally {
			// 동기 executor라 이 테스트 스레드의 플래그다. 다른 테스트에 남지 않게 지운다.
			interrupted = Thread.interrupted();
		}

		assertThat(interrupted).isTrue();
		verify(notificationService, never()).sendPushOnly(eq(List.of(new PushTarget(2L, 21L, "t-21"))), any());
		// 인터럽트된 청크를 보면 새 청크 제출을 멈춘다(#241 리뷰 반영): 3번째 페이지를 읽지 않는다.
		verify(teamMemberRepository, times(2)).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), anyLong(), anyInt());
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 1L, NOW);
		verify(batchRunRepository, times(1)).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0,
				NotificationBatchRunStatus.FAILED, NOW, null);
		verify(batchRunRepository, never()).finish(any(), any(), anyInt(), eq(NotificationBatchRunStatus.COMPLETED),
				any(), any());
		// 회원 집계는 커밋 2 그대로: 보내지 못한 묶음의 회원 2만 failure. 제출하지 않은 회원 3은 세지 않는다(재개 때 보냄).
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(sendCount("failure")).isEqualTo(1.0);
		assertThat(timer("notification.batch.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("재시도 대기가 인터럽트된 청크도 끝난 것으로 치지 않아 커서를 옮기지 않고, 배치는 FAILED로 기록한다(회원은 success)")
	void doesNotAdvanceCursorPastChunkInterruptedDuringRetryWaitAndMarksFailed() {
		givenPushAvailable();
		givenCount(1L);
		givenPage(0L, 1000, List.of(1L));
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		List<PushTarget> all = List.of(new PushTarget(1L, 11L, "t-11"));
		given(notificationService.sendPushOnly(eq(all), any())).willReturn(new PushOnlyResult(all, false, null));
		DailyQuestionOpenedNotificationBatchService batchService = new DailyQuestionOpenedNotificationBatchService(
				teamMemberRepository, deviceTokenRepository, notificationService, properties(1000, 1), meterRegistry,
				Runnable::run, clock, (ratePerSecond, rampUpSeconds) -> rateLimiter,
				duration -> {
					throw new InterruptedException("shutdown");
				}, batchRunService(), kstDateProvider);

		try {
			assertThatCode(batchService::sendDailyQuestionOpenedNotifications).doesNotThrowAnyException();
		} finally {
			Thread.interrupted();
		}

		verify(batchRunRepository, never()).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 0,
				NotificationBatchRunStatus.FAILED, NOW, null);
		verify(batchRunRepository, never()).finish(any(), any(), anyInt(), eq(NotificationBatchRunStatus.COMPLETED),
				any(), any());
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(exhaustedCount()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("선점 토큰: 커서 UPDATE가 0행이면(다른 실행이 선점) 그 뒤로 커서·종료 UPDATE를 하지 않고, 발송은 계속한다")
	void stopsWritingProgressAfterCursorUpdateAffectsNoRow() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1, List.of(1L));
		givenPage(1L, 1, List.of(2L));
		givenPage(2L, 1, List.of(3L));
		givenPage(3L, 1, List.of());
		givenTokens(List.of(1L), row(11L, 1L, "t-11"));
		givenTokens(List.of(2L), row(21L, 2L, "t-21"));
		givenTokens(List.of(3L), row(31L, 3L, "t-31"));
		given(batchRunRepository.advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 1L, NOW)).willReturn(0);

		assertThatCode(() -> batchService(1).sendDailyQuestionOpenedNotifications()).doesNotThrowAnyException();

		verify(notificationService, times(3)).sendPushOnly(anyList(), any());
		verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 0, 1L, NOW);
		verify(batchRunRepository, times(1)).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository, never()).finish(any(), any(), anyInt(), any(), any(), any());
		assertThat(sendCount("success")).isEqualTo(3.0);
	}

	@Test
	@DisplayName("선점 토큰: 재개한 실행은 선점 때 확정한 resume_count를 커서·종료 UPDATE 조건으로 쓴다")
	void usesClaimedResumeCountAsRunTokenForUpdates() {
		givenPushAvailable();
		LocalDateTime failedAt = NOW.minusMinutes(1);
		givenExistingRun(batchRun(NotificationBatchRunStatus.FAILED, 300L, 1, failedAt));
		given(batchRunRepository.claim(RUN_ID, NotificationBatchRunStatus.FAILED, failedAt,
				NotificationBatchRunStatus.RUNNING, NOW)).willReturn(1);
		givenCount(1L);
		givenPage(300L, 1000, List.of(301L));
		givenTokens(List.of(301L), row(3011L, 301L, "t-3011"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, 2, 301L, NOW);
		verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, 2,
				NotificationBatchRunStatus.COMPLETED, NOW, NOW);
		verify(batchRunRepository, never()).advanceCursor(any(), any(), eq(0), anyLong(), any());
		verify(batchRunRepository, never()).finish(any(), any(), eq(0), any(), any(), any());
	}

	private void givenExistingRun(NotificationBatchRun existing) {
		given(batchRunRepository.insertIfAbsent("DAILY_QUESTION_OPENED", KST_TODAY, "RUNNING", NOW)).willReturn(0);
		given(batchRunRepository.findByTypeAndRunDate(NotificationType.DAILY_QUESTION_OPENED, KST_TODAY))
				.willReturn(Optional.of(existing));
	}

	/** 건너뛴 분기: 대상 조회·발송·선점·커서·종료 UPDATE가 모두 없다. */
	private void verifySkippedWithoutSending() {
		verifyNoInteractions(teamMemberRepository, deviceTokenRepository);
		verify(notificationService, never()).sendPushOnly(any(), any());
		verify(batchRunRepository, never()).claim(any(), any(), any(), any(), any());
		verify(batchRunRepository, never()).advanceCursor(any(), any(), anyInt(), anyLong(), any());
		verify(batchRunRepository, never()).finish(any(), any(), anyInt(), any(), any(), any());
		assertThat(meterRegistry.getMeters()).isEmpty();
	}

	/** 재개 분기: 커서 다음 페이지 하나(회원 1명)를 보내고 그 회원까지 커서를 옮긴 뒤 COMPLETED. 두 UPDATE는 선점 때 확정한 재개 횟수를 조건으로 쓴다. */
	private void verifyResumedFrom(long cursor, long memberId, int claimedResumeCount, PushTarget target) {
		verify(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, cursor, 1000);
		verify(teamMemberRepository, never()).findDistinctMemberIdsWithActiveMembership(
				any(), any(), any(), eq(0L), anyInt());
		verify(notificationService).sendPushOnly(eq(List.of(target)), any());
		verify(notificationService, times(1)).sendPushOnly(anyList(), any());
		InOrder inOrder = inOrder(batchRunRepository);
		inOrder.verify(batchRunRepository).advanceCursor(RUN_ID, NotificationBatchRunStatus.RUNNING, claimedResumeCount, memberId,
				NOW);
		inOrder.verify(batchRunRepository).finish(RUN_ID, NotificationBatchRunStatus.RUNNING, claimedResumeCount,
				NotificationBatchRunStatus.COMPLETED, NOW, NOW);
	}

	/** 스레드 풀이 끝낸 작업 수가 {@code count}에 이를 때까지 기다린다. 제한 시간을 넘으면 실패한다. */
	private static void awaitCompletedTasks(ThreadPoolExecutor pool, long count) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (pool.getCompletedTaskCount() < count) {
			if (System.nanoTime() - deadline > 0) {
				throw new AssertionError("pool did not complete " + count + " tasks: " + pool.getCompletedTaskCount());
			}
			Thread.onSpinWait();
		}
	}

	/** 동기 executor: 청크 작업을 배치 스레드에서 바로 돌려 이전과 같은 호출 순서를 단언할 수 있다. */
	private DailyQuestionOpenedNotificationBatchService batchService(int chunkSize) {
		return batchService(chunkSize, 1, Runnable::run);
	}

	private DailyQuestionOpenedNotificationBatchService batchService(int chunkSize, int parallelism, Executor executor) {
		return batchService(properties(chunkSize, parallelism), executor, notificationService);
	}

	/**
	 * limiter는 {@link #rateLimiter} mock으로, 재시도 백오프 sleep은 {@link #backoffSleeps}에 기록하고 가짜 시계를 옮기는 것으로 바꾼다.
	 */
	private DailyQuestionOpenedNotificationBatchService batchService(
			DailyQuestionOpenedNotificationProperties properties, Executor executor, NotificationService service) {
		return batchService(properties, executor, service, (ratePerSecond, rampUpSeconds) -> {
			limiterArgs.add(List.of(ratePerSecond, rampUpSeconds));
			return rateLimiter;
		});
	}

	private DailyQuestionOpenedNotificationBatchService batchService(
			DailyQuestionOpenedNotificationProperties properties, Executor executor, NotificationService service,
			DailyQuestionOpenedNotificationBatchService.RateLimiterFactory limiterFactory) {
		return new DailyQuestionOpenedNotificationBatchService(
				teamMemberRepository,
				deviceTokenRepository,
				service,
				properties,
				meterRegistry,
				executor,
				clock,
				limiterFactory,
				duration -> {
					backoffSleeps.add(duration);
					clock.advance(duration);
				},
				batchRunService(),
				kstDateProvider
		);
	}

	/** {@link #batchRunRepository} mock과 가짜 시계로 만든 실제 진행 기록 서비스. 선점 규칙까지 함께 검증한다. */
	private NotificationBatchRunService batchRunService() {
		return new NotificationBatchRunService(batchRunRepository, clock);
	}

	private static NotificationBatchRun batchRun(NotificationBatchRunStatus status, long lastCompletedMemberId,
			int resumeCount, LocalDateTime heartbeatAt) {
		return NotificationBatchRun.builder()
				.id(RUN_ID)
				.type(NotificationType.DAILY_QUESTION_OPENED)
				.runDate(KST_TODAY)
				.status(status)
				.lastCompletedMemberId(lastCompletedMemberId)
				.resumeCount(resumeCount)
				.startedAt(NOW.minusHours(1))
				.heartbeatAt(heartbeatAt)
				.build();
	}

	/** 속도·재시도 설정은 기본값(8000/s, 60초, 3회, 1000ms, 60초, 상한 120초). */
	private static DailyQuestionOpenedNotificationProperties properties(int chunkSize, int parallelism) {
		return new DailyQuestionOpenedNotificationProperties(null, chunkSize, parallelism, null, null, null, null, null, null);
	}

	/** 배치 경로에서 쓰지 않는 협력 객체는 mock으로 채운 실제 NotificationService. */
	private NotificationService realNotificationService(PushSender pushSender) {
		return new NotificationService(
				mock(NotificationPersistService.class),
				mock(NotificationRepository.class),
				teamMemberRepository,
				mock(FeedImageRepository.class),
				mock(DefaultProfileImageResolver.class),
				mock(ImageUrlResolver.class),
				pushSender
		);
	}

	private ExecutorService pool(int threads) {
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		pools.add(pool);
		return pool;
	}

	/** 배치를 테스트 전용 스레드에서 돌린다. 스레드 상태로 배치가 어디서 멈췄는지 본다. */
	private static Thread start(FutureTask<Void> batch) {
		Thread thread = new Thread(batch, "test-daily-question-batch");
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	/**
	 * 배치 스레드가 무기한 대기(세마포어 획득, 완료 대기)에 들어가거나 끝날 때까지 기다린다. 제한 시간을 넘으면 실패한다.
	 * 시간이 지나기를 기다리는 것이 아니라 상태 변화를 기다린다.
	 */
	private static void awaitParkedOrTerminated(Thread thread) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (true) {
			Thread.State state = thread.getState();
			if (state == Thread.State.WAITING || state == Thread.State.TERMINATED) {
				return;
			}
			if (System.nanoTime() - deadline > 0) {
				throw new AssertionError("batch thread did not park or terminate: " + state);
			}
			Thread.onSpinWait();
		}
	}

	private static void awaitLatch(CountDownLatch latch) {
		try {
			assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private void givenPushAvailable() {
		given(notificationService.isPushAvailable()).willReturn(true);
	}

	private void givenCount(long count) {
		given(teamMemberRepository.countDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE
		)).willReturn(count);
	}

	private void givenPage(long afterMemberId, int size, List<Long> memberIds) {
		given(teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE,
				TeamMemberStatus.ACTIVE,
				TeamStatus.ACTIVE,
				afterMemberId,
				size
		)).willReturn(memberIds);
	}

	private void givenTokens(List<Long> memberIds, DeviceTokenRow... rows) {
		givenTokens(memberIds, Arrays.asList(rows));
	}

	private void givenTokens(List<Long> memberIds, List<DeviceTokenRow> rows) {
		given(deviceTokenRepository.findTokenRowsByMemberIds(memberIds)).willReturn(rows);
	}

	/** 회원 한 명의 토큰 행 {@code count}개. 토큰 id는 회원 id * 1000 + 순번, 토큰 문자열은 "t-회원-순번". */
	private static List<DeviceTokenRow> rows(long memberId, int count) {
		return LongStream.rangeClosed(1, count)
				.mapToObj(i -> row(memberId * 1000 + i, memberId, "t-" + memberId + "-" + i))
				.toList();
	}

	/** {@link #rows}와 같은 규칙으로 만든 기대 발송 대상. */
	private static List<PushTarget> targets(long memberId, int count) {
		return LongStream.rangeClosed(1, count)
				.mapToObj(i -> new PushTarget(memberId, memberId * 1000 + i, "t-" + memberId + "-" + i))
				.toList();
	}

	@SafeVarargs
	private static <T> List<T> concat(List<T>... lists) {
		List<T> result = new ArrayList<>();
		for (List<T> list : lists) {
			result.addAll(list);
		}
		return result;
	}

	private static DeviceTokenRow row(Long id, Long memberId, String fcmToken) {
		return new DeviceTokenRow() {
			@Override
			public Long getId() {
				return id;
			}

			@Override
			public Long getMemberId() {
				return memberId;
			}

			@Override
			public String getFcmToken() {
				return fcmToken;
			}
		};
	}

	private double sendCount(String result) {
		Counter counter = meterRegistry.get("notification.batch.sends")
				.tag("type", TYPE)
				.tag("result", result)
				.counter();
		return counter.count();
	}

	private double pushCalls() {
		return meterRegistry.get("notification.batch.push.calls")
				.tag("type", TYPE)
				.counter()
				.count();
	}

	private Timer timer(String name) {
		return meterRegistry.get(name)
				.tag("type", TYPE)
				.timer();
	}

	private double retryCount(String reason) {
		return meterRegistry.get("notification.batch.push.retry")
				.tag("type", TYPE)
				.tag("reason", reason)
				.counter()
				.count();
	}

	private double exhaustedCount() {
		return meterRegistry.get("notification.batch.push.retry.exhausted")
				.tag("type", TYPE)
				.counter()
				.count();
	}

	/** 백오프 sleep·limiter sleep이 옮기는 가짜 시계. 병렬 테스트에서 여러 스레드가 읽으므로 동기화한다. */
	private static final class FakeClock extends Clock {

		private Instant now;

		private FakeClock(Instant now) {
			this.now = now;
		}

		synchronized void advance(Duration duration) {
			now = now.plus(duration);
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public synchronized Instant instant() {
			return now;
		}
	}
}
