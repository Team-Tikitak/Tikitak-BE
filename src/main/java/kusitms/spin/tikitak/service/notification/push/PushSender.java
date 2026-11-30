package kusitms.spin.tikitak.service.notification.push;

import java.util.List;

/**
 * 푸시 알림 발송기. {@code NotificationService}는 이 인터페이스에만 의존하고, 발송 SDK 타입은 구현체 밖으로 나오지 않는다.
 */
public interface PushSender {

	/**
	 * {@link #send} 한 번에 넘길 수 있는 토큰 수의 상한. FCM {@code sendEach}(firebase-admin 9.4.3)가 500개를 넘으면
	 * {@link IllegalArgumentException}을 던지는 것과 맞춘다. 상한을 넘지 않게 나누는 것은 호출부 책임이다.
	 */
	int MAX_TOKENS_PER_SEND = 500;

	/**
	 * 발송할 수 있는 상태인지 돌려준다. false면 호출부는 토큰을 조회하지 않고 {@link #send}도 부르지 않는다.
	 */
	boolean isAvailable();

	/**
	 * 토큰마다 같은 메시지를 보낸다.
	 *
	 * @param tokens 보낼 토큰. 1~{@link #MAX_TOKENS_PER_SEND}개
	 * @return 입력 {@code tokens}와 크기·순서가 같은 결과 목록
	 * @throws IllegalArgumentException {@code tokens}가 {@link #MAX_TOKENS_PER_SEND}개를 넘을 때
	 */
	List<PushResult> send(List<String> tokens, PushMessage message);
}
