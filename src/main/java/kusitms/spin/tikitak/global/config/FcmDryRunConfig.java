package kusitms.spin.tikitak.global.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * 실제 FCM dry run 처리량 측정 전용 설정을 등록한다(#252). {@link PropertiesConfig}에 넣지 않아서 {@code fcm-dryrun} 프로필이
 * 없거나 {@code prod}가 함께 켜지면 {@link FcmDryRunProperties} 빈도 없다.
 * {@code loadtest} 프로필과 나눈 이유: dev 서버에서 {@code loadtest}를 켜면 {@code @Primary} 가짜 발송기 때문에 dev 알림 전체가
 * 가짜로 간다.
 */
@Configuration
@Profile(FcmDryRunConfig.PROFILE)
@EnableConfigurationProperties(FcmDryRunProperties.class)
public class FcmDryRunConfig {

	/** 측정 전용 빈의 등록 조건. 운영(prod)에서는 fcm-dryrun을 함께 켜도 등록되지 않는다. */
	public static final String PROFILE = "fcm-dryrun & !prod";
}
