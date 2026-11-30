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
import kusitms.spin.tikitak.service.notification.NotificationService.PushTarget;
import kusitms.spin.tikitak.service.notification.push.PushSender;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 활성 팀에 활성 멤버십이 있는 활성 회원 전체에게 오늘의 질문 공개 푸시를 회원당 한 번 보낸다. 알림은 저장하지 않는다.
 * 회원을 id 키셋 청크로 읽고, 청크마다 디바이스 토큰을 IN 조회 1회로 가져온다.
 * 청크 안에서 회원 순서대로 토큰을 모아 {@link PushSender#MAX_TOKENS_PER_SEND}개 이하 묶음을 만들고, 묶음마다
 * {@link NotificationService#sendPushOnly}를 한 번 부른다. 한 회원의 토큰은 한 묶음에만 넣는다(다음 회원을 넣으면 상한을 넘을 때 그 전까지를 보낸다).
 * 회원 한 명의 토큰이 상한을 넘으면 그 회원만 담긴 묶음이 발송기에서 예외를 받아 그 회원이 failure로 세진다(따로 처리하지 않음).
 * {@code sends} 지표는 회원 단위로 센다: 묶음이 성공하면 묶음 회원 수만큼 success, 예외가 나면 묶음 회원 전부 failure이고 다음 묶음을 계속 보낸다.
 * 토큰이 없는 회원은 발송 없이 success다. 발송 호출 수는 {@code push.calls} 지표로 묶음마다 1씩 센다(예외가 나도 센다).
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
		Counter pushCallCounter = Counter.builder(PUSH_CALLS_METRIC)
				.tag(TYPE_TAG, TYPE.name())
				.register(meterRegistry);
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
			List<PushTarget> bundleTargets = new ArrayList<>();
			List<Long> bundleMemberIds = new ArrayList<>();
			for (Long memberId : memberIds) {
				List<DeviceTokenTarget> deviceTokens = tokensByMemberId.getOrDefault(memberId, List.of());
				if (deviceTokens.isEmpty()) {
					successCount++;
					successCounter.increment();
					continue;
				}
				if (!bundleTargets.isEmpty()
						&& bundleTargets.size() + deviceTokens.size() > PushSender.MAX_TOKENS_PER_SEND) {
					if (sendBundle(bundleTargets, bundleMemberIds, payload, pushCallCounter)) {
						successCount += bundleMemberIds.size();
						successCounter.increment(bundleMemberIds.size());
					} else {
						failureCount += bundleMemberIds.size();
						failureCounter.increment(bundleMemberIds.size());
					}
					bundleTargets = new ArrayList<>();
					bundleMemberIds = new ArrayList<>();
				}
				for (DeviceTokenTarget deviceToken : deviceTokens) {
					bundleTargets.add(new PushTarget(memberId, deviceToken.id(), deviceToken.fcmToken()));
				}
				bundleMemberIds.add(memberId);
			}
			if (!bundleTargets.isEmpty()) {
				if (sendBundle(bundleTargets, bundleMemberIds, payload, pushCallCounter)) {
					successCount += bundleMemberIds.size();
					successCounter.increment(bundleMemberIds.size());
				} else {
					failureCount += bundleMemberIds.size();
					failureCounter.increment(bundleMemberIds.size());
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
