package kusitms.spin.tikitak.service.notification;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kusitms.spin.tikitak.domain.member.enums.MemberStatus;
import kusitms.spin.tikitak.domain.notification.dto.NotificationPayload;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import kusitms.spin.tikitak.domain.team.enums.TeamMemberStatus;
import kusitms.spin.tikitak.domain.team.enums.TeamStatus;
import kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties;
import kusitms.spin.tikitak.global.time.KstDateProvider;
import kusitms.spin.tikitak.repository.feed.FeedImageRepository;
import kusitms.spin.tikitak.repository.notification.MemberDeviceTokenRepository;
import kusitms.spin.tikitak.repository.notification.NotificationRepository;
import kusitms.spin.tikitak.repository.notification.projection.DeviceTokenRow;
import kusitms.spin.tikitak.repository.team.TeamMemberRepository;
import kusitms.spin.tikitak.service.me.DefaultProfileImageResolver;
import kusitms.spin.tikitak.service.media.ImageUrlResolver;
import kusitms.spin.tikitak.service.notification.NotificationPersistService.DeviceTokenTarget;
import kusitms.spin.tikitak.service.notification.push.PushMessage;
import kusitms.spin.tikitak.service.notification.push.PushResult;
import kusitms.spin.tikitak.service.notification.push.PushSender;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.inOrder;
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

	private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

	@Test
	@DisplayName("토큰이 있는 받는 사람마다 공통 문구의 DAILY_QUESTION_OPENED 푸시를 그 회원의 토큰으로 한 번씩 보낸다")
	void sendsCommonPayloadToEachRecipientOnce() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L),
				row(11L, 1L, "t-11"), row(12L, 1L, "t-12"), row(21L, 2L, "t-21"), row(31L, 3L, "t-31"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		ArgumentCaptor<NotificationPayload> payloadCaptor = ArgumentCaptor.forClass(NotificationPayload.class);
		InOrder inOrder = inOrder(notificationService);
		inOrder.verify(notificationService).sendPushOnly(eq(1L),
				eq(List.of(new DeviceTokenTarget(11L, "t-11"), new DeviceTokenTarget(12L, "t-12"))),
				payloadCaptor.capture());
		inOrder.verify(notificationService).sendPushOnly(eq(2L),
				eq(List.of(new DeviceTokenTarget(21L, "t-21"))), payloadCaptor.capture());
		inOrder.verify(notificationService).sendPushOnly(eq(3L),
				eq(List.of(new DeviceTokenTarget(31L, "t-31"))), payloadCaptor.capture());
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
				.hasSize(3)
				.allSatisfy(payload -> assertThat(payload).usingRecursiveComparison().isEqualTo(expected));
		assertThat(sendCount("success")).isEqualTo(3.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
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
		verify(notificationService, times(5)).sendPushOnly(anyLong(), anyList(), any());
		assertThat(sendCount("success")).isEqualTo(5.0);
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
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(timer("notification.batch.recipient.query.duration").count()).isEqualTo(2L);
		assertThat(timer("notification.batch.send.duration").count()).isEqualTo(1L);
	}

	@Test
	@DisplayName("토큰이 0개인 회원은 발송기를 부르지 않고 success로 센다")
	void countsMemberWithoutTokensAsSuccessWithoutSending() {
		givenPushAvailable();
		givenCount(2L);
		givenPage(0L, 1000, List.of(1L, 2L));
		givenTokens(List.of(1L, 2L), row(21L, 2L, "t-21"));

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verify(notificationService, never()).sendPushOnly(eq(1L), anyList(), any());
		verify(notificationService).sendPushOnly(eq(2L), eq(List.of(new DeviceTokenTarget(21L, "t-21"))), any());
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(sendCount("failure")).isEqualTo(0.0);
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

		verify(notificationService, never()).sendPushOnly(eq(1L), anyList(), any());
		verify(notificationService, never()).sendPushOnly(eq(2L), anyList(), any());
		verify(notificationService).sendPushOnly(eq(3L), eq(List.of(new DeviceTokenTarget(31L, "t-31"))), any());
		verify(teamMemberRepository).findDistinctMemberIdsWithActiveMembership(
				MemberStatus.ACTIVE, TeamMemberStatus.ACTIVE, TeamStatus.ACTIVE, 2L, 2);
		assertThat(sendCount("success")).isEqualTo(1.0);
		assertThat(sendCount("failure")).isEqualTo(2.0);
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

		verify(notificationService).sendPushOnly(eq(1L), anyList(), any());
		verify(notificationService).sendPushOnly(eq(2L), anyList(), any());
		verify(deviceTokenRepository, times(1)).findTokenRowsByMemberIds(anyList());
		assertThat(meterRegistry.find("notification.batch.duration").timer()).isNull();
	}

	@Test
	@DisplayName("회원 한 명의 발송이 예외를 던져도 뒤 회원에게 계속 보내고 성공/실패를 따로 센다")
	void continuesAfterSendFailureAndCountsResults() {
		givenPushAvailable();
		givenCount(3L);
		givenPage(0L, 1000, List.of(1L, 2L, 3L));
		givenTokens(List.of(1L, 2L, 3L), row(11L, 1L, "t-11"), row(21L, 2L, "t-21"), row(31L, 3L, "t-31"));
		// strict stub의 인자 불일치 예외(PotentialStubbingProblem)가 배치의 catch에 삼켜지지 않도록 모든 호출을 한 stub으로 받는다.
		willAnswer(invocation -> {
			if (Long.valueOf(2L).equals(invocation.getArgument(0))) {
				throw new RuntimeException("boom");
			}
			return null;
		}).given(notificationService).sendPushOnly(any(), any(), any());

		batchService(1000).sendDailyQuestionOpenedNotifications();

		InOrder inOrder = inOrder(notificationService);
		inOrder.verify(notificationService).sendPushOnly(eq(1L), anyList(), any(NotificationPayload.class));
		inOrder.verify(notificationService).sendPushOnly(eq(2L), anyList(), any(NotificationPayload.class));
		inOrder.verify(notificationService).sendPushOnly(eq(3L), anyList(), any(NotificationPayload.class));
		assertThat(sendCount("success")).isEqualTo(2.0);
		assertThat(sendCount("failure")).isEqualTo(1.0);
	}

	@Test
	@DisplayName("FCM이 설정되지 않았으면 대상 조회와 발송 없이 끝낸다")
	void skipsWhenPushIsNotAvailable() {
		given(notificationService.isPushAvailable()).willReturn(false);

		batchService(1000).sendDailyQuestionOpenedNotifications();

		verifyNoInteractions(teamMemberRepository, deviceTokenRepository);
		verify(notificationService, never()).sendPushOnly(any(), any(), any());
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
		verify(notificationService, never()).sendPushOnly(any(), any(), any());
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
		verify(notificationService, never()).sendPushOnly(any(), any(), any());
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
				new DailyQuestionOpenedNotificationProperties(null, 1000),
				meterRegistry
		).sendDailyQuestionOpenedNotifications();

		verify(notificationPersistService, never()).saveForActiveMember(any(), any(), anyBoolean());
		verify(notificationPersistService, never()).deleteDeviceTokens(anyList());
		verify(pushSender).send(List.of("t-11"), new PushMessage(TITLE, BODY, Map.of("type", TYPE)));
		assertThat(sendCount("success")).isEqualTo(1.0);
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

	private DailyQuestionOpenedNotificationBatchService batchService(int chunkSize) {
		return new DailyQuestionOpenedNotificationBatchService(
				teamMemberRepository,
				deviceTokenRepository,
				notificationService,
				new DailyQuestionOpenedNotificationProperties(null, chunkSize),
				meterRegistry
		);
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
		given(deviceTokenRepository.findTokenRowsByMemberIds(memberIds)).willReturn(Arrays.asList(rows));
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

	private Timer timer(String name) {
		return meterRegistry.get(name)
				.tag("type", TYPE)
				.timer();
	}
}
