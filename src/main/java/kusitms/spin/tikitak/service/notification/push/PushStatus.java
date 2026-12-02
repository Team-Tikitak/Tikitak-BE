package kusitms.spin.tikitak.service.notification.push;

public enum PushStatus {
	SUCCESS,
	/** 더 이상 유효하지 않은 토큰. 호출부가 토큰을 삭제한다. */
	INVALID_TOKEN,
	FAILED,
	/** 한도 초과(429)나 서버 오류(5xx)처럼 나중에 다시 보내면 성공할 수 있는 실패. 재시도 여부는 호출부가 정한다. */
	RETRYABLE
}
