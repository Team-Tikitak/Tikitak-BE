package kusitms.spin.tikitak.repository.notification.projection;

/**
 * 여러 회원의 디바이스 토큰을 한 번에 조회할 때 쓰는 값(엔티티·회원을 로딩하지 않음).
 */
public interface DeviceTokenRow {
	Long getId();
	Long getMemberId();
	String getFcmToken();
}
