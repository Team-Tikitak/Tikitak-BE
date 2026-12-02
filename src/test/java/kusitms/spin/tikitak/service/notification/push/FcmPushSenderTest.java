package kusitms.spin.tikitak.service.notification.push;

import com.google.api.client.http.HttpHeaders;
import com.google.api.client.http.HttpResponseException;
import com.google.firebase.ErrorCode;
import com.google.firebase.IncomingHttpResponse;
import com.google.firebase.OutgoingHttpRequest;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import com.google.firebase.messaging.SendResponse;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.quality.Strictness;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class FcmPushSenderTest extends UnitTest {

	private static final PushMessage MESSAGE = new PushMessage(
			"title",
			"body",
			Map.of("type", "FEED_COMMENT", "notificationId", "100")
	);

	@Mock
	private FirebaseMessaging firebaseMessaging;

	@Test
	@DisplayName("FirebaseMessaging 빈이 있으면 사용할 수 있고, 없으면 사용할 수 없다")
	void isAvailableFollowsFirebaseMessagingPresence() {
		assertThat(new FcmPushSender(Optional.of(firebaseMessaging)).isAvailable()).isTrue();
		assertThat(new FcmPushSender(Optional.empty()).isAvailable()).isFalse();
	}

	@Test
	@DisplayName("성공, UNREGISTERED, UNAVAILABLE, 그 밖의 오류 코드 응답을 입력 순서대로 SUCCESS, INVALID_TOKEN, RETRYABLE, FAILED로 바꾼다")
	void mapsResponsesToResultsInOrder() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		givenResponses(
				successResponse(),
				failedResponse(MessagingErrorCode.UNREGISTERED, "unregistered"),
				failedResponse(MessagingErrorCode.UNAVAILABLE, "unavailable"),
				failedResponse(null, "unknown")
		);

		List<PushResult> results = sender.send(List.of("token-1", "token-2", "token-3", "token-4"), MESSAGE);

		assertThat(results).containsExactly(
				new PushResult(PushStatus.SUCCESS, null, null, null),
				new PushResult(PushStatus.INVALID_TOKEN, "UNREGISTERED", "unregistered", null),
				new PushResult(PushStatus.RETRYABLE, "UNAVAILABLE", "unavailable", null),
				new PushResult(PushStatus.FAILED, null, "unknown", null)
		);
	}

	@Test
	@DisplayName("토큰별 QUOTA_EXCEEDED는 RETRYABLE이고, Retry-After가 정수 초면 그 시간을, 없거나 정수 초가 아니면 null을 담는다")
	void mapsQuotaExceededToRetryableWithRetryAfter() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		givenResponses(
				failedResponse(MessagingErrorCode.QUOTA_EXCEEDED, "quota-30", httpResponse(429, "30")),
				failedResponse(MessagingErrorCode.QUOTA_EXCEEDED, "quota-no-header", httpResponse(429, null)),
				failedResponse(MessagingErrorCode.QUOTA_EXCEEDED, "quota-date",
						httpResponse(429, "Wed, 21 Oct 2026 07:28:00 GMT")),
				failedResponse(MessagingErrorCode.QUOTA_EXCEEDED, "quota-decimal", httpResponse(429, "1.5")),
				failedResponse(MessagingErrorCode.QUOTA_EXCEEDED, "quota-no-response")
		);

		List<PushResult> results = sender.send(List.of("t-1", "t-2", "t-3", "t-4", "t-5"), MESSAGE);

		assertThat(results).containsExactly(
				PushResult.retryable("QUOTA_EXCEEDED", "quota-30", Duration.ofSeconds(30)),
				PushResult.retryable("QUOTA_EXCEEDED", "quota-no-header", null),
				PushResult.retryable("QUOTA_EXCEEDED", "quota-date", null),
				PushResult.retryable("QUOTA_EXCEEDED", "quota-decimal", null),
				PushResult.retryable("QUOTA_EXCEEDED", "quota-no-response", null)
		);
		assertThat(results).allMatch(PushResult::isQuotaExceeded);
	}

	@Test
	@DisplayName("토큰별 UNAVAILABLE·INTERNAL은 RETRYABLE, INVALID_ARGUMENT는 FAILED다")
	void mapsServerErrorsToRetryableAndInvalidArgumentToFailed() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		givenResponses(
				failedResponse(MessagingErrorCode.UNAVAILABLE, "unavailable", httpResponse(503, "10")),
				failedResponse(MessagingErrorCode.INTERNAL, "internal"),
				failedResponse(MessagingErrorCode.INVALID_ARGUMENT, "invalid argument")
		);

		List<PushResult> results = sender.send(List.of("t-1", "t-2", "t-3"), MESSAGE);

		assertThat(results).containsExactly(
				PushResult.retryable("UNAVAILABLE", "unavailable", Duration.ofSeconds(10)),
				PushResult.retryable("INTERNAL", "internal", null),
				PushResult.failed("INVALID_ARGUMENT", "invalid argument")
		);
		assertThat(results).noneMatch(PushResult::isQuotaExceeded);
	}

	@Test
	@DisplayName("토큰별 MessagingErrorCode가 없으면 플랫폼 ErrorCode RESOURCE_EXHAUSTED·UNAVAILABLE·INTERNAL은 RETRYABLE, 그 밖과 둘 다 없으면 FAILED다")
	void mapsPlatformErrorCodeWhenMessagingErrorCodeIsMissing() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		givenResponses(
				failedResponse(null, ErrorCode.RESOURCE_EXHAUSTED, "exhausted", httpResponse(429, "30")),
				failedResponse(null, ErrorCode.UNAVAILABLE, "unavailable", httpResponse(503, null)),
				failedResponse(null, ErrorCode.INTERNAL, "internal", null),
				failedResponse(null, ErrorCode.INVALID_ARGUMENT, "invalid", null),
				failedResponse(null, null, "unknown", null),
				// MessagingErrorCode가 있으면 플랫폼 코드와 상관없이 지금 분류를 따른다.
				failedResponse(MessagingErrorCode.UNREGISTERED, ErrorCode.NOT_FOUND, "unregistered", null),
				failedResponse(MessagingErrorCode.INVALID_ARGUMENT, ErrorCode.UNAVAILABLE, "invalid-with-503", null)
		);

		List<PushResult> results = sender.send(List.of("t-1", "t-2", "t-3", "t-4", "t-5", "t-6", "t-7"), MESSAGE);

		assertThat(results).containsExactly(
				PushResult.retryable("RESOURCE_EXHAUSTED", "exhausted", Duration.ofSeconds(30)),
				PushResult.retryable("UNAVAILABLE", "unavailable", null),
				PushResult.retryable("INTERNAL", "internal", null),
				PushResult.failed(null, "invalid"),
				PushResult.failed(null, "unknown"),
				PushResult.invalidToken("UNREGISTERED", "unregistered"),
				PushResult.failed("INVALID_ARGUMENT", "invalid-with-503")
		);
		// 플랫폼 RESOURCE_EXHAUSTED도 429로 본다(배치가 limiter 전체를 멈춤).
		assertThat(results.get(0).isQuotaExceeded()).isTrue();
		assertThat(results.subList(1, results.size())).noneMatch(PushResult::isQuotaExceeded);
	}

	@Test
	@DisplayName("sendEach가 RESOURCE_EXHAUSTED로 실패하면 모든 토큰을 Retry-After를 담은 RETRYABLE로 돌려준다")
	void returnsAllRetryableWhenSendEachThrowsResourceExhausted() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(exception.getErrorCode()).thenReturn(ErrorCode.RESOURCE_EXHAUSTED);
		when(exception.getMessage()).thenReturn("quota");
		IncomingHttpResponse response = httpResponse(429, "45");
		when(exception.getHttpResponse()).thenReturn(response);
		when(firebaseMessaging.sendEach(anyList())).thenThrow(exception);

		List<PushResult> results = sender.send(List.of("token-1", "token-2"), MESSAGE);

		assertThat(results).containsExactly(
				PushResult.retryable("RESOURCE_EXHAUSTED", "quota", Duration.ofSeconds(45)),
				PushResult.retryable("RESOURCE_EXHAUSTED", "quota", Duration.ofSeconds(45))
		);
		assertThat(results).allMatch(PushResult::isQuotaExceeded);
	}

	@Test
	@DisplayName("sendEach가 UNAVAILABLE·INTERNAL로 실패하면 모든 토큰을 RETRYABLE로 돌려준다")
	void returnsAllRetryableWhenSendEachThrowsServerError() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		FirebaseMessagingException unavailable = mock(FirebaseMessagingException.class);
		when(unavailable.getErrorCode()).thenReturn(ErrorCode.UNAVAILABLE);
		when(unavailable.getMessage()).thenReturn("unavailable");
		FirebaseMessagingException internal = mock(FirebaseMessagingException.class);
		when(internal.getErrorCode()).thenReturn(ErrorCode.INTERNAL);
		when(internal.getMessage()).thenReturn("internal");
		when(firebaseMessaging.sendEach(anyList())).thenThrow(unavailable, internal);

		assertThat(sender.send(List.of("token-1"), MESSAGE))
				.containsExactly(PushResult.retryable("UNAVAILABLE", "unavailable", null));
		assertThat(sender.send(List.of("token-1"), MESSAGE))
				.containsExactly(PushResult.retryable("INTERNAL", "internal", null));
	}

	@Test
	@DisplayName("sendEach가 PERMISSION_DENIED로 실패하면 모든 토큰을 FAILED로 돌려준다")
	void returnsAllFailedWhenSendEachThrowsPermissionDenied() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(exception.getErrorCode()).thenReturn(ErrorCode.PERMISSION_DENIED);
		when(exception.getMessage()).thenReturn("denied");
		when(firebaseMessaging.sendEach(anyList())).thenThrow(exception);

		List<PushResult> results = sender.send(List.of("token-1", "token-2"), MESSAGE);

		assertThat(results).containsExactly(
				PushResult.failed("PERMISSION_DENIED", "denied"),
				PushResult.failed("PERMISSION_DENIED", "denied")
		);
	}

	@Test
	@DisplayName("토큰마다 token, notification(title, body), data를 담은 Message를 만들어 sendEach를 한 번 부른다")
	@SuppressWarnings("unchecked")
	void sendsOneMessagePerTokenWithSameContent() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		givenResponses(successResponse(), successResponse());

		sender.send(List.of("token-1", "token-2"), MESSAGE);

		ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
		verify(firebaseMessaging).sendEach(captor.capture());
		List<Message> messages = captor.getValue();
		assertThat(messages).hasSize(2);
		// Message/Notification의 getter는 package-private이라, 리터럴 값으로 만든 기대 Message와 필드 단위(reflection)로 비교한다.
		// 기대 객체에 넣지 않은 필드(android, apns, webpush, topic 등)는 null이어야 같다고 본다.
		assertThat(messages.get(0)).usingRecursiveComparison().isEqualTo(expectedMessage("token-1"));
		assertThat(messages.get(1)).usingRecursiveComparison().isEqualTo(expectedMessage("token-2"));
	}

	@Test
	@DisplayName("sendEach가 FirebaseMessagingException을 던지면 예외를 밖으로 내지 않고 모든 토큰을 FAILED로 돌려준다")
	void returnsAllFailedWhenSendEachThrowsFirebaseMessagingException() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(exception.getErrorCode()).thenReturn(ErrorCode.CANCELLED);
		when(exception.getMessage()).thenReturn("interrupted");
		when(firebaseMessaging.sendEach(anyList())).thenThrow(exception);

		List<PushResult> results = sender.send(List.of("token-1", "token-2"), MESSAGE);

		assertThat(results).containsExactly(
				new PushResult(PushStatus.FAILED, "CANCELLED", "interrupted", null),
				new PushResult(PushStatus.FAILED, "CANCELLED", "interrupted", null)
		);
	}

	@Test
	@DisplayName("sendEach가 RuntimeException을 던지면 그대로 밖으로 나간다")
	void propagatesRuntimeException() throws Exception {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));
		RuntimeException failure = new RuntimeException("fcm failed");
		when(firebaseMessaging.sendEach(anyList())).thenThrow(failure);

		assertThatThrownBy(() -> sender.send(List.of("token-1"), MESSAGE)).isSameAs(failure);
	}

	@Test
	@DisplayName("토큰이 없으면 sendEach를 부르지 않고 빈 결과를 돌려준다")
	void doesNotCallSdkWhenTokensAreEmpty() {
		FcmPushSender sender = new FcmPushSender(Optional.of(firebaseMessaging));

		List<PushResult> results = sender.send(List.of(), MESSAGE);

		assertThat(results).isEmpty();
		verifyNoInteractions(firebaseMessaging);
	}

	@Test
	@DisplayName("FCM이 설정되지 않았는데 send가 불리면 SDK 없이 모든 토큰을 FAILED로 돌려준다")
	void returnsAllFailedWhenNotAvailable() {
		FcmPushSender sender = new FcmPushSender(Optional.empty());

		List<PushResult> results = sender.send(List.of("token-1", "token-2"), MESSAGE);

		assertThat(results).containsExactly(
				new PushResult(PushStatus.FAILED, null, null, null),
				new PushResult(PushStatus.FAILED, null, null, null)
		);
		verifyNoInteractions(firebaseMessaging);
	}

	private void givenResponses(SendResponse... responses) throws FirebaseMessagingException {
		BatchResponse batchResponse = mock(BatchResponse.class);
		when(batchResponse.getResponses()).thenReturn(List.of(responses));
		when(firebaseMessaging.sendEach(anyList())).thenReturn(batchResponse);
	}

	private static Message expectedMessage(String token) {
		return Message.builder()
				.setToken(token)
				.setNotification(Notification.builder()
						.setTitle("title")
						.setBody("body")
						.build())
				.putAllData(Map.of("type", "FEED_COMMENT", "notificationId", "100"))
				.build();
	}

	private static SendResponse successResponse() {
		SendResponse response = mock(SendResponse.class);
		when(response.isSuccessful()).thenReturn(true);
		return response;
	}

	private static SendResponse failedResponse(MessagingErrorCode errorCode, String message) {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(exception.getMessagingErrorCode()).thenReturn(errorCode);
		when(exception.getMessage()).thenReturn(message);
		return failedResponse(exception);
	}

	private static SendResponse failedResponse(MessagingErrorCode errorCode, String message,
			IncomingHttpResponse httpResponse) {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		when(exception.getMessagingErrorCode()).thenReturn(errorCode);
		when(exception.getMessage()).thenReturn(message);
		when(exception.getHttpResponse()).thenReturn(httpResponse);
		return failedResponse(exception);
	}

	/**
	 * 토큰별 오류에 MessagingErrorCode와 플랫폼 ErrorCode를 함께 준다. 쓰이지 않는 stub이 있어도 되게 lenient로 둔다
	 * (MessagingErrorCode로 분류가 끝나면 플랫폼 코드·헤더를 읽지 않는다).
	 */
	private static SendResponse failedResponse(MessagingErrorCode errorCode, ErrorCode platformErrorCode,
			String message, IncomingHttpResponse httpResponse) {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class, withSettings().strictness(
				Strictness.LENIENT));
		when(exception.getMessagingErrorCode()).thenReturn(errorCode);
		when(exception.getErrorCode()).thenReturn(platformErrorCode);
		when(exception.getMessage()).thenReturn(message);
		when(exception.getHttpResponse()).thenReturn(httpResponse);
		return failedResponse(exception);
	}

	private static SendResponse failedResponse(FirebaseMessagingException exception) {
		SendResponse response = mock(SendResponse.class);
		when(response.isSuccessful()).thenReturn(false);
		when(response.getException()).thenReturn(exception);
		return response;
	}

	/**
	 * SDK가 만드는 것과 같은 경로(HttpResponseException의 HttpHeaders를 복사)로 실제 응답 객체를 만든다.
	 * 헤더 이름의 대소문자와 값 모양(문자열 목록)이 SDK와 같아진다.
	 *
	 * @param retryAfter null이면 Retry-After 헤더를 넣지 않는다
	 */
	private static IncomingHttpResponse httpResponse(int statusCode, String retryAfter) {
		HttpHeaders headers = new HttpHeaders();
		if (retryAfter != null) {
			headers.setRetryAfter(retryAfter);
		}
		HttpResponseException httpError = new HttpResponseException.Builder(statusCode, "error", headers).build();
		return new IncomingHttpResponse(httpError, new OutgoingHttpRequest("POST", "https://fcm.googleapis.com/v1/send"));
	}
}
