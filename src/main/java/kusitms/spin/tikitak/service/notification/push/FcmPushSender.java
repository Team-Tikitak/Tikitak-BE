package kusitms.spin.tikitak.service.notification.push;

import com.google.firebase.ErrorCode;
import com.google.firebase.FirebaseException;
import com.google.firebase.IncomingHttpResponse;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import com.google.firebase.messaging.SendResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Firebase Admin SDK로 푸시를 보내는 {@link PushSender}. FCM이 설정되지 않으면 {@link FirebaseMessaging} 빈이 없고,
 * {@link #isAvailable()}이 false를 돌려준다.
 * <ul>
 *   <li>토큰별 {@code QUOTA_EXCEEDED}(429)·{@code UNAVAILABLE}·{@code INTERNAL}은 {@link PushStatus#RETRYABLE},
 *   {@code UNREGISTERED}는 {@link PushStatus#INVALID_TOKEN}, 그 밖은 {@link PushStatus#FAILED}로 돌려준다.
 *   토큰별 오류에 {@link MessagingErrorCode}가 없으면 플랫폼 {@link ErrorCode}를 보고, {@code RESOURCE_EXHAUSTED}(429)·{@code UNAVAILABLE}·
 *   {@code INTERNAL}이면 {@link PushStatus#RETRYABLE}(오류 코드 이름은 플랫폼 코드 이름), 그 밖은 {@link PushStatus#FAILED}로 돌려준다.</li>
 *   <li>호출 전체가 {@link FirebaseMessagingException}으로 실패하면 {@code RESOURCE_EXHAUSTED}·{@code UNAVAILABLE}·{@code INTERNAL}은
 *   모든 토큰을 {@link PushStatus#RETRYABLE}로, 그 밖은 {@link PushStatus#FAILED}로 돌려준다.</li>
 *   <li>{@link PushStatus#RETRYABLE}이면 응답의 {@code Retry-After} 헤더에서 정수 초만 읽어 {@link PushResult#retryAfter()}에 담는다.
 *   헤더가 없거나 정수 초가 아니면(HTTP 날짜 등) null이다.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FcmPushSender implements PushSender {

	private static final String RETRY_AFTER_HEADER = "retry-after";
	private static final Pattern RETRY_AFTER_SECONDS = Pattern.compile("\\d{1,9}");

	private static final Set<MessagingErrorCode> RETRYABLE_MESSAGING_ERROR_CODES = EnumSet.of(
			MessagingErrorCode.QUOTA_EXCEEDED,
			MessagingErrorCode.UNAVAILABLE,
			MessagingErrorCode.INTERNAL
	);
	private static final Set<ErrorCode> RETRYABLE_ERROR_CODES = EnumSet.of(
			ErrorCode.RESOURCE_EXHAUSTED,
			ErrorCode.UNAVAILABLE,
			ErrorCode.INTERNAL
	);

	private final Optional<FirebaseMessaging> firebaseMessaging;

	@Override
	public boolean isAvailable() {
		return firebaseMessaging.isPresent();
	}

	@Override
	public List<PushResult> send(List<String> tokens, PushMessage message) {
		if (tokens.isEmpty()) {
			return List.of();
		}
		if (!isAvailable()) {
			return Collections.nCopies(tokens.size(), PushResult.failed(null, null));
		}

		List<Message> messages = tokens.stream()
				.map(token -> toMessage(token, message))
				.toList();

		try {
			BatchResponse batchResponse = firebaseMessaging.get().sendEach(messages);
			return batchResponse.getResponses().stream()
					.map(FcmPushSender::toResult)
					.toList();
		} catch (FirebaseMessagingException e) {
			log.error("FCM 일괄 전송 결과를 받지 못했습니다. tokenCount={}", tokens.size(), e);
			return Collections.nCopies(tokens.size(), toCallFailureResult(e));
		}
	}

	private static Message toMessage(String token, PushMessage message) {
		return Message.builder()
				.setToken(token)
				.setNotification(Notification.builder()
						.setTitle(message.title())
						.setBody(message.body())
						.build())
				.putAllData(message.data())
				.build();
	}

	private static PushResult toResult(SendResponse response) {
		if (response.isSuccessful()) {
			return PushResult.success();
		}
		FirebaseMessagingException exception = response.getException();
		MessagingErrorCode errorCode = exception.getMessagingErrorCode();
		String errorCodeName = errorCode == null ? null : errorCode.name();
		if (errorCode == MessagingErrorCode.UNREGISTERED) {
			return PushResult.invalidToken(errorCodeName, exception.getMessage());
		}
		if (errorCode != null && RETRYABLE_MESSAGING_ERROR_CODES.contains(errorCode)) {
			return PushResult.retryable(errorCodeName, exception.getMessage(), retryAfter(exception));
		}
		ErrorCode platformErrorCode = exception.getErrorCode();
		if (errorCode == null && platformErrorCode != null && RETRYABLE_ERROR_CODES.contains(platformErrorCode)) {
			// FCM 오류 상세가 없으면 SDK가 MessagingErrorCode를 비워 두므로 플랫폼 ErrorCode(HTTP 상태 기반)로 가른다.
			return PushResult.retryable(platformErrorCode.name(), exception.getMessage(), retryAfter(exception));
		}
		return PushResult.failed(errorCodeName, exception.getMessage());
	}

	private static PushResult toCallFailureResult(FirebaseMessagingException exception) {
		ErrorCode errorCode = exception.getErrorCode();
		String errorCodeName = errorCode == null ? null : errorCode.name();
		if (errorCode != null && RETRYABLE_ERROR_CODES.contains(errorCode)) {
			return PushResult.retryable(errorCodeName, exception.getMessage(), retryAfter(exception));
		}
		return PushResult.failed(errorCodeName, exception.getMessage());
	}

	/**
	 * 응답 헤더의 Retry-After를 정수 초로 읽는다. SDK는 헤더 값을 문자열 목록으로 담으므로 첫 값만 본다.
	 * 헤더 이름은 대소문자를 가리지 않는다.
	 *
	 * @return 정수 초면 그 시간, 응답·헤더가 없거나 정수 초가 아니면 null
	 */
	static Duration retryAfter(FirebaseException exception) {
		IncomingHttpResponse response = exception.getHttpResponse();
		if (response == null || response.getHeaders() == null) {
			return null;
		}
		for (Map.Entry<String, Object> header : response.getHeaders().entrySet()) {
			if (RETRY_AFTER_HEADER.equalsIgnoreCase(header.getKey())) {
				return parseSeconds(header.getValue());
			}
		}
		return null;
	}

	private static Duration parseSeconds(Object value) {
		Object first = value instanceof List<?> values ? (values.isEmpty() ? null : values.get(0)) : value;
		if (first == null) {
			return null;
		}
		String text = first.toString().trim();
		if (!RETRY_AFTER_SECONDS.matcher(text).matches()) {
			return null;
		}
		return Duration.ofSeconds(Long.parseLong(text));
	}
}
