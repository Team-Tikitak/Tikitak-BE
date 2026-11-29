package kusitms.spin.tikitak.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param cron      배치 실행 cron(KST). 비어 있으면 매일 자정
 * @param chunkSize 한 번에 읽는 회원 수(회원 id 키셋 페이지 크기). 1 미만이면 기본값
 */
@ConfigurationProperties(prefix = "notification.daily-question-opened")
public record DailyQuestionOpenedNotificationProperties(
		String cron,
		int chunkSize
) {

	/**
	 * {@code @EnableConfigurationProperties}로 등록될 때 받는 빈 이름({@code <prefix>-<FQCN>}). {@code @Scheduled} cron SpEL에서 참조한다.
	 */
	public static final String BEAN_NAME =
			"notification.daily-question-opened-kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties";

	public static final String DEFAULT_CRON = "0 0 0 * * *";

	public static final int DEFAULT_CHUNK_SIZE = 1000;

	public DailyQuestionOpenedNotificationProperties {
		if (cron == null || cron.isBlank()) {
			cron = DEFAULT_CRON;
		}
		if (chunkSize < 1) {
			chunkSize = DEFAULT_CHUNK_SIZE;
		}
	}
}
