package kusitms.spin.tikitak.service.notification.push;

import java.time.Duration;

/**
 * 토큰 하나의 발송 결과. 토큰 원문은 담지 않으며, 호출부가 입력 순서(인덱스)로 토큰과 짝짓는다.
 *
 * @param retryAfter {@link PushStatus#RETRYABLE}일 때 서버가 Retry-After로 알려 준 대기 시간. 없으면 null
 */
public record PushResult(PushStatus status, String errorCode, String errorMessage, Duration retryAfter) {

	/** FCM 토큰별 한도 초과(429) 오류 코드({@code MessagingErrorCode.QUOTA_EXCEEDED}). */
	public static final String QUOTA_EXCEEDED_ERROR_CODE = "QUOTA_EXCEEDED";
	/** FCM 호출 전체 한도 초과(429) 오류 코드({@code ErrorCode.RESOURCE_EXHAUSTED}). */
	public static final String RESOURCE_EXHAUSTED_ERROR_CODE = "RESOURCE_EXHAUSTED";

	public static PushResult success() {
		return new PushResult(PushStatus.SUCCESS, null, null, null);
	}

	public static PushResult invalidToken(String errorCode, String errorMessage) {
		return new PushResult(PushStatus.INVALID_TOKEN, errorCode, errorMessage, null);
	}

	public static PushResult failed(String errorCode, String errorMessage) {
		return new PushResult(PushStatus.FAILED, errorCode, errorMessage, null);
	}

	public static PushResult retryable(String errorCode, String errorMessage, Duration retryAfter) {
		return new PushResult(PushStatus.RETRYABLE, errorCode, errorMessage, retryAfter);
	}

	/**
	 * @return {@link PushStatus#RETRYABLE}이고 오류 코드가 한도 초과(429)이면 true
	 */
	public boolean isQuotaExceeded() {
		return status == PushStatus.RETRYABLE
				&& (QUOTA_EXCEEDED_ERROR_CODE.equals(errorCode) || RESOURCE_EXHAUSTED_ERROR_CODE.equals(errorCode));
	}
}
