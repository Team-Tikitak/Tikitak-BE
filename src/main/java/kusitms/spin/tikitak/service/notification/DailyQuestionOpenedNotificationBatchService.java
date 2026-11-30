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
import kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties;
import kusitms.spin.tikitak.global.time.KstDateProvider;
import kusitms.spin.tikitak.repository.notification.MemberDeviceTokenRepository;
import kusitms.spin.tikitak.repository.notification.projection.DeviceTokenRow;
import kusitms.spin.tikitak.repository.team.TeamMemberRepository;
import kusitms.spin.tikitak.service.notification.NotificationPersistService.DeviceTokenTarget;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 활성 팀에 활성 멤버십이 있는 활성 회원 전체에게 오늘의 질문 공개 푸시를 회원당 한 번 보낸다. 알림은 저장하지 않는다.
 * 회원을 id 키셋 청크로 읽고, 청크마다 디바이스 토큰을 IN 조회 1회로 가져온 뒤 회원마다 {@link NotificationService#sendPushOnly}를 부른다.
 * 트랜잭션을 걸지 않는다(sendPushOnly의 NOT_SUPPORTED가 바깥 트랜잭션을 중단만 해서 배치 내내 커넥션을 잡게 됨).
 * 조회는 리포지토리 기본 readOnly 트랜잭션으로 각각 짧게 끝난다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DailyQuestionOpenedNotificationBatchService {

	public static final String BATCH_DURATION_METRIC = "notification.batch.duration";
	public static final String RECIPIENT_QUERY_DURATION_METRIC = "notification.batch.recipient.query.duration";
	public static final String SEND_DURATION_METRIC = "notification.batch.send.duration";
	public static final String RECIPIENTS_METRIC = "notification.batch.recipients";
	public static final String SENDS_METRIC = "notification.batch.sends";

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
		log.info("Daily question opened notification batch started. recipientCount={}", recipientCount);

		Timer queryTimer = timer(RECIPIENT_QUERY_DURATION_METRIC);
		Timer sendTimer = timer(SEND_DURATION_METRIC);
		Counter successCounter = sendCounter("success");
		Counter failureCounter = sendCounter("failure");
		NotificationPayload payload = payload();
		int chunkSize = properties.chunkSize();
		int successCount = 0;
		int failureCount = 0;

		long afterMemberId = FIRST_AFTER_MEMBER_ID;
		while (true) {
			Timer.Sample querySample = Timer.start(meterRegistry);
			// 회원 페이지 조회 실패는 전파한다(앞 청크는 이미 발송됨, completed 로그 없음).
			List<Long> memberIds = teamMemberRepository.findDistinctMemberIdsWithActiveMembership(
					MemberStatus.ACTIVE,
					TeamMemberStatus.ACTIVE,
					TeamStatus.ACTIVE,
					afterMemberId,
					chunkSize
			);
			if (memberIds.isEmpty()) {
				querySample.stop(queryTimer);
				break;
			}
			long chunkAfterMemberId = afterMemberId;
			afterMemberId = memberIds.get(memberIds.size() - 1);

			Map<Long, List<DeviceTokenTarget>> tokensByMemberId;
			try {
				tokensByMemberId = deviceTokensByMemberId(memberIds);
			} catch (Exception e) {
				querySample.stop(queryTimer);
				failureCount += memberIds.size();
				failureCounter.increment(memberIds.size());
				log.error("Failed to load device tokens for daily question opened notification chunk. "
						+ "afterMemberId={}, chunkMemberCount={}", chunkAfterMemberId, memberIds.size(), e);
				if (memberIds.size() < chunkSize) {
					break;
				}
				continue;
			}
			querySample.stop(queryTimer);

			Timer.Sample sendSample = Timer.start(meterRegistry);
			for (Long memberId : memberIds) {
				List<DeviceTokenTarget> deviceTokens = tokensByMemberId.getOrDefault(memberId, List.of());
				try {
					if (!deviceTokens.isEmpty()) {
						notificationService.sendPushOnly(memberId, deviceTokens, payload);
					}
					successCount++;
					successCounter.increment();
				} catch (Exception e) {
					failureCount++;
					failureCounter.increment();
					log.error("Failed to send daily question opened notification. memberId={}", memberId, e);
				}
			}
			sendSample.stop(sendTimer);

			if (memberIds.size() < chunkSize) {
				break;
			}
		}
		long elapsedNanos = batchSample.stop(timer(BATCH_DURATION_METRIC));

		log.info("Daily question opened notification batch completed. recipientCount={}, successCount={}, failureCount={}, elapsedMs={}",
				recipientCount, successCount, failureCount, Duration.ofNanos(elapsedNanos).toMillis());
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
}
