package kusitms.spin.tikitak.service.notification;

import kusitms.spin.tikitak.domain.feed.entity.FeedImage;
import kusitms.spin.tikitak.domain.notification.dto.NotificationPayload;
import kusitms.spin.tikitak.domain.notification.entity.Notification;
import kusitms.spin.tikitak.domain.team.entity.TeamMember;
import kusitms.spin.tikitak.global.exception.BusinessException;
import kusitms.spin.tikitak.global.exception.ErrorCode;
import kusitms.spin.tikitak.repository.feed.FeedImageRepository;
import kusitms.spin.tikitak.repository.notification.NotificationListCondition;
import kusitms.spin.tikitak.repository.notification.NotificationRepository;
import kusitms.spin.tikitak.repository.notification.NotificationScope;
import kusitms.spin.tikitak.repository.team.TeamMemberRepository;
import kusitms.spin.tikitak.service.me.DefaultProfileImageResolver;
import kusitms.spin.tikitak.service.media.ImagePreset;
import kusitms.spin.tikitak.service.media.ImageUrlResolver;
import kusitms.spin.tikitak.service.notification.NotificationPersistService.DeviceTokenTarget;
import kusitms.spin.tikitak.service.notification.NotificationPersistService.SavedNotification;
import kusitms.spin.tikitak.service.notification.dto.NotificationResponseDTO;
import kusitms.spin.tikitak.service.notification.push.PushMessage;
import kusitms.spin.tikitak.service.notification.push.PushResult;
import kusitms.spin.tikitak.service.notification.push.PushSender;
import kusitms.spin.tikitak.service.notification.push.PushStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationService {

	private static final int DEFAULT_PAGE_SIZE = 20;
	private static final int MAX_PAGE_SIZE = 50;

	private final NotificationPersistService notificationPersistService;
	private final NotificationRepository notificationRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final FeedImageRepository feedImageRepository;
	private final DefaultProfileImageResolver defaultProfileImageResolver;
	private final ImageUrlResolver imageUrlResolver;
	private final PushSender pushSender;

	/**
	 * 알림 저장(+토큰 조회)은 {@link NotificationPersistService}의 트랜잭션에서 커밋한 뒤, 푸시 발송({@link PushSender})은 트랜잭션·DB 커넥션 없이 실행한다.
	 * 클래스 수준 readOnly 트랜잭션을 물려받지 않도록 NOT_SUPPORTED를 명시한다.
	 * 이 메서드 안에서 리포지토리를 직접 쓰지 않는다(트랜잭션 없는 구간의 EntityManager가 메서드 끝까지 커넥션을 잡을 수 있음).
	 */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void send(Long memberId, NotificationPayload payload) {
		Optional<SavedNotification> saved =
				notificationPersistService.saveForActiveMember(memberId, payload, pushSender.isAvailable());
		if (saved.isEmpty()) {
			log.warn("존재하지 않거나 탈퇴한 회원에게는 알림을 저장/전송하지 않습니다. memberId={}, type={}", memberId, payload.getType());
			return;
		}

		if (!pushSender.isAvailable()) {
			log.warn("FCM이 설정되지 않아 알림을 전송하지 않습니다. memberId={}, type={}", memberId, payload.getType());
			return;
		}

		List<DeviceTokenTarget> deviceTokens = saved.get().deviceTokens();
		if (deviceTokens.isEmpty()) {
			return;
		}

		List<PushTarget> targets = deviceTokens.stream()
				.map(deviceToken -> new PushTarget(memberId, deviceToken.id(), deviceToken.fcmToken()))
				.toList();
		PushMessage message = toPushMessage(payload, saved.get().notificationId());

		List<PushResult> results = pushSender.send(fcmTokens(targets), message);
		handleResults(targets, results);
	}

	/**
	 * 푸시 발송기를 쓸 수 있는지(FCM 설정 여부). 대량 배치가 대상 조회 전에 확인한다.
	 */
	public boolean isPushAvailable() {
		return pushSender.isAvailable();
	}

	/**
	 * 알림을 저장하지 않고 이미 조회한 디바이스 토큰으로 푸시만 보낸다. 여러 회원의 토큰을 한 번의 발송으로 묶어 보낼 수 있다.
	 * data에는 notificationId 없이 type만 넣는다.
	 * 회원 상태를 다시 확인하지 않으므로, 호출하는 쪽이 활성 회원의 토큰만 넘긴다.
	 * 목록을 {@link PushSender#MAX_TOKENS_PER_SEND}개 이하로 나누는 것은 호출하는 쪽 책임이다. 넘으면 발송기가 던지는 예외가 그대로 전파된다.
	 * {@link #send}와 같은 이유로 NOT_SUPPORTED를 명시하고, 무효 토큰 삭제만 {@link NotificationPersistService}의 트랜잭션에서 한다.
	 * 재시도는 하지 않고, {@link PushStatus#RETRYABLE}인 토큰을 결과로 돌려줘 호출하는 쪽이 정하게 한다.
	 *
	 * @return 다시 보낼 수 있는 토큰과 한도 초과 여부. 발송하지 않았거나 결과 수가 토큰 수와 다르면 {@link PushOnlyResult#empty()}
	 */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public PushOnlyResult sendPushOnly(List<PushTarget> targets, NotificationPayload payload) {
		if (!pushSender.isAvailable()) {
			log.warn("FCM이 설정되지 않아 알림을 전송하지 않습니다. targetCount={}, type={}", targets.size(), payload.getType());
			return PushOnlyResult.empty();
		}
		if (targets.isEmpty()) {
			return PushOnlyResult.empty();
		}

		PushMessage message = toPushMessage(payload, null);

		List<PushResult> results = pushSender.send(fcmTokens(targets), message);
		return handleResults(targets, results);
	}

	/**
	 * 푸시 발송 대상 토큰 하나. 여러 회원의 토큰을 한 번에 보낼 때 결과 로그에 회원 id를 남기려고 회원 id를 함께 둔다.
	 */
	public record PushTarget(Long memberId, Long deviceTokenId, String fcmToken) {
	}

	/**
	 * {@link #sendPushOnly} 결과 중 호출하는 쪽이 재시도를 정하는 데 필요한 것.
	 *
	 * @param retryTargets  결과가 {@link PushStatus#RETRYABLE}인 토큰. 입력 순서를 지킨다
	 * @param quotaExceeded 한도 초과(429) 결과가 하나라도 있으면 true
	 * @param retryAfter    한도 초과(429) 결과의 Retry-After 중 가장 긴 값. 5xx 결과의 Retry-After는 보지 않는다. 하나도 없으면 null
	 */
	public record PushOnlyResult(List<PushTarget> retryTargets, boolean quotaExceeded, Duration retryAfter) {

		public static PushOnlyResult empty() {
			return new PushOnlyResult(List.of(), false, null);
		}
	}

	private static List<String> fcmTokens(List<PushTarget> targets) {
		return targets.stream()
				.map(PushTarget::fcmToken)
				.toList();
	}

	private PushMessage toPushMessage(NotificationPayload payload, Long notificationId) {
		Map<String, String> data = new HashMap<>(payload.getData());
		data.put("type", payload.getType().name());
		if (notificationId != null) {
			data.put("notificationId", String.valueOf(notificationId));
		}
		return new PushMessage(payload.getTitle(), payload.getBody(), data);
	}

	public NotificationResponseDTO.NotificationListResponseDTO listNotifications(Long memberId, Long teamId, String cursor, Integer size) {
		Cursor parsedCursor = parseCursor(cursor);
		int pageSize = normalizePageSize(size);

		NotificationListCondition condition =
				new NotificationListCondition(memberId, teamId, parsedCursor.createdAt(), parsedCursor.id());
		List<Notification> notifications = notificationRepository.findPage(condition, pageSize + 1);
		long totalCount = notificationRepository.countAll(new NotificationScope(memberId, teamId));

		boolean hasNext = notifications.size() > pageSize;
		List<Notification> items = hasNext ? notifications.subList(0, pageSize) : notifications;

		Map<Long, String> profileImageUrls = profileImageUrls(items);
		Map<Long, String> firstImageUrls = firstImageUrls(items);

		List<NotificationResponseDTO.NotificationListItemDTO> responseItems = items.stream()
				.map(notification -> toListItem(notification, profileImageUrls, firstImageUrls))
				.toList();

		String nextCursor = null;
		if (hasNext && !responseItems.isEmpty()) {
			Notification last = items.get(items.size() - 1);
			nextCursor = encodeCursor(last.getCreatedAt(), last.getId());
		}

		return NotificationResponseDTO.NotificationListResponseDTO.builder()
				.items(responseItems)
				.pageInfo(NotificationResponseDTO.PageInfoDTO.builder()
						.nextCursor(nextCursor)
						.hasNext(hasNext)
						.size(pageSize)
						.totalCount(totalCount)
						.build())
				.build();
	}

	public NotificationResponseDTO.UnreadCountResponseDTO getUnreadCount(Long memberId, Long teamId) {
		return NotificationResponseDTO.UnreadCountResponseDTO.builder()
				.unreadCount(notificationRepository.countUnread(new NotificationScope(memberId, teamId)))
				.build();
	}

	@Transactional
	public void markAsRead(Long memberId, Long notificationId) {
		Notification notification = notificationRepository.findByIdAndMemberId(notificationId, memberId)
				.orElseThrow(() -> new BusinessException(ErrorCode.NOTIFICATION001));
		notification.markAsRead();
	}

	@Transactional
	public void markAllAsRead(Long memberId, Long teamId) {
		notificationRepository.markAllAsRead(new NotificationScope(memberId, teamId), LocalDateTime.now());
	}

	private NotificationResponseDTO.NotificationListItemDTO toListItem(
			Notification notification,
			Map<Long, String> profileImageUrls,
			Map<Long, String> firstImageUrls
	) {
		String profileImageUrl = notification.getActorTeamMemberId() == null
				? null
				: profileImageUrls.get(notification.getActorTeamMemberId());
		String firstImageUrl = notification.getFeedId() == null
				? null
				: firstImageUrls.get(notification.getFeedId());
		return NotificationResponseDTO.NotificationListItemDTO.builder()
				.notificationId(notification.getId())
				.type(notification.getType())
				.title(notification.getTitle())
				.body(notification.getBody())
				.teamId(notification.getTeamId())
				.feedId(notification.getFeedId())
				.profileImageUrl(profileImageUrl)
				.thumbnailImageUrl(imageUrlResolver.resolve(firstImageUrl, ImagePreset.FEED_THUMB))
				.heroPreviewUrl(imageUrlResolver.resolve(firstImageUrl, ImagePreset.FEED_HERO_PREVIEW))
				.isRead(notification.isRead())
				.createdAt(notification.getCreatedAt())
				.build();
	}

	private Map<Long, String> profileImageUrls(List<Notification> notifications) {
		List<Long> actorTeamMemberIds = notifications.stream()
				.map(Notification::getActorTeamMemberId)
				.filter(id -> id != null)
				.distinct()
				.toList();
		if (actorTeamMemberIds.isEmpty()) {
			return Map.of();
		}
		return teamMemberRepository.findByIdsWithMember(actorTeamMemberIds).stream()
				.collect(Collectors.toMap(
						TeamMember::getId,
						defaultProfileImageResolver::resolveForTeamMember,
						(first, second) -> first
				));
	}

	private Map<Long, String> firstImageUrls(List<Notification> notifications) {
		List<Long> feedIds = notifications.stream()
				.map(Notification::getFeedId)
				.filter(id -> id != null)
				.distinct()
				.toList();
		if (feedIds.isEmpty()) {
			return Map.of();
		}
		return feedImageRepository.findFirstActiveByFeedIds(feedIds).stream()
				.collect(Collectors.toMap(
						image -> image.getFeed().getId(),
						FeedImage::getImgUrl,
						(first, second) -> first
				));
	}

	private int normalizePageSize(Integer size) {
		if (size == null || size < 1) {
			return DEFAULT_PAGE_SIZE;
		}
		return Math.min(size, MAX_PAGE_SIZE);
	}

	private Cursor parseCursor(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			return new Cursor(null, null);
		}
		int separator = cursor.lastIndexOf('_');
		if (separator < 1 || separator == cursor.length() - 1) {
			throw new BusinessException(ErrorCode.COMMON001);
		}
		try {
			return new Cursor(
					LocalDateTime.parse(cursor.substring(0, separator)),
					Long.parseLong(cursor.substring(separator + 1))
			);
		} catch (RuntimeException e) {
			throw new BusinessException(ErrorCode.COMMON001, e);
		}
	}

	private String encodeCursor(LocalDateTime createdAt, Long id) {
		return createdAt + "_" + id;
	}

	private record Cursor(LocalDateTime createdAt, Long id) {
	}

	/**
	 * 결과 수가 토큰 수와 다르면 결과와 토큰의 짝을 믿을 수 없으므로 결과를 처리하지 않고 토큰 삭제를 건너뛴 뒤 error 로그만 남기고 끝낸다(예외 없음. 배치는 이 묶음 회원을 success로 센다).
	 * 이때 재시도 대상도 없는 것으로 본다.
	 * {@link PushStatus#RETRYABLE}은 {@link PushStatus#FAILED}와 같은 warn 로그를 남기고, 재시도 대상으로 모아 돌려준다({@link #send}는 쓰지 않음).
	 */
	private PushOnlyResult handleResults(List<PushTarget> targets, List<PushResult> results) {
		if (results.size() != targets.size()) {
			long memberCount = targets.stream().map(PushTarget::memberId).distinct().count();
			log.error("푸시 발송 결과 수가 토큰 수와 달라 결과를 처리하지 않고 토큰 삭제를 건너뜁니다. "
					+ "tokenCount={}, resultCount={}, memberCount={}", targets.size(), results.size(), memberCount);
			return PushOnlyResult.empty();
		}
		List<Long> invalidTokenIds = new ArrayList<>();
		List<PushTarget> retryTargets = new ArrayList<>();
		boolean quotaExceeded = false;
		Duration retryAfter = null;
		for (int i = 0; i < results.size(); i++) {
			PushResult result = results.get(i);
			PushTarget target = targets.get(i);
			if (result.status() == PushStatus.INVALID_TOKEN) {
				log.info("유효하지 않은 디바이스 토큰을 삭제합니다. deviceTokenId={}, errorCode={}", target.deviceTokenId(), result.errorCode());
				invalidTokenIds.add(target.deviceTokenId());
			} else if (result.status() == PushStatus.FAILED || result.status() == PushStatus.RETRYABLE) {
				log.warn("FCM 알림 전송에 실패했습니다. memberId={}, deviceTokenId={}, errorCode={}, errorMessage={}",
						target.memberId(), target.deviceTokenId(), result.errorCode(), result.errorMessage());
			}
			if (result.status() == PushStatus.RETRYABLE) {
				retryTargets.add(target);
				quotaExceeded |= result.isQuotaExceeded();
				// Retry-After는 한도 초과(429) 결과만 본다. 5xx는 호출하는 쪽이 지수 백오프만 쓴다
				if (result.isQuotaExceeded() && result.retryAfter() != null
						&& (retryAfter == null || result.retryAfter().compareTo(retryAfter) > 0)) {
					retryAfter = result.retryAfter();
				}
			}
		}
		if (!invalidTokenIds.isEmpty()) {
			notificationPersistService.deleteDeviceTokens(invalidTokenIds);
		}
		return new PushOnlyResult(List.copyOf(retryTargets), quotaExceeded, retryAfter);
	}
}
