package kusitms.spin.tikitak.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param cron                    배치 실행 cron(KST). 비어 있으면 매일 KST 10:03
 * @param chunkSize               한 번에 읽는 회원 수(회원 id 키셋 페이지 크기). 1 미만이면 기본값
 * @param parallelism             동시에 처리하는 청크(토큰 조회 + 묶음 발송) 수이자 전용 executor 스레드 수. 비어 있거나 1 미만이면 기본값 1.
 *                                {@code application.yaml}의 {@code ${...:}}처럼 빈 값이 들어오면 {@code int}로는 바인딩이 실패해
 *                                (빈 문자열 → null → 원시 타입 대입 불가) {@code Integer}로 받는다
 * @param ratePerSecond           배치 실행 1회의 초당 발송 토큰 상한(램프업 뒤). 비어 있거나 1 미만이면 기본값 8000(FCM 한도의 80%)
 * @param rampUpSeconds           배치 시작부터 상한까지 선형으로 올리는 시간(초). 비어 있거나 1 미만이면 기본값 60
 * @param maxRetries              재시도할 수 있는 실패 토큰의 최대 재시도 횟수. 비어 있거나 1 미만이면 기본값 3
 * @param retryInitialBackoffMs   5xx 재시도의 첫 대기(ms). k번째 재시도(0부터)는 이 값 × 2^k. 비어 있거나 1 미만이면 기본값 1000
 * @param quotaDefaultWaitSeconds 429에 Retry-After가 없을 때 발송 전체를 멈추는 시간(초). 비어 있거나 1 미만이면 기본값 60
 * @param quotaMaxWaitSeconds     429로 발송 전체를 한 번에 멈추는 시간의 상한(초). Retry-After나 기본 대기가 이보다 길면 이 값으로 자른다.
 *                                비어 있거나 1 미만이면 기본값 120
 */
@ConfigurationProperties(prefix = "notification.daily-question-opened")
public record DailyQuestionOpenedNotificationProperties(
		String cron,
		int chunkSize,
		Integer parallelism,
		Integer ratePerSecond,
		Integer rampUpSeconds,
		Integer maxRetries,
		Integer retryInitialBackoffMs,
		Integer quotaDefaultWaitSeconds,
		Integer quotaMaxWaitSeconds
) {

	/**
	 * {@code @EnableConfigurationProperties}로 등록될 때 받는 빈 이름({@code <prefix>-<FQCN>}). {@code @Scheduled} cron SpEL에서 참조한다.
	 */
	public static final String BEAN_NAME =
			"notification.daily-question-opened-kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties";

	public static final String DEFAULT_CRON = "0 3 10 * * *";

	public static final int DEFAULT_CHUNK_SIZE = 1000;

	public static final int DEFAULT_PARALLELISM = 1;

	public static final int DEFAULT_RATE_PER_SECOND = 8000;

	public static final int DEFAULT_RAMP_UP_SECONDS = 60;

	public static final int DEFAULT_MAX_RETRIES = 3;

	public static final int DEFAULT_RETRY_INITIAL_BACKOFF_MS = 1000;

	public static final int DEFAULT_QUOTA_DEFAULT_WAIT_SECONDS = 60;

	public static final int DEFAULT_QUOTA_MAX_WAIT_SECONDS = 120;

	public DailyQuestionOpenedNotificationProperties {
		if (cron == null || cron.isBlank()) {
			cron = DEFAULT_CRON;
		}
		if (chunkSize < 1) {
			chunkSize = DEFAULT_CHUNK_SIZE;
		}
		parallelism = positiveOrDefault(parallelism, DEFAULT_PARALLELISM);
		ratePerSecond = positiveOrDefault(ratePerSecond, DEFAULT_RATE_PER_SECOND);
		rampUpSeconds = positiveOrDefault(rampUpSeconds, DEFAULT_RAMP_UP_SECONDS);
		maxRetries = positiveOrDefault(maxRetries, DEFAULT_MAX_RETRIES);
		retryInitialBackoffMs = positiveOrDefault(retryInitialBackoffMs, DEFAULT_RETRY_INITIAL_BACKOFF_MS);
		quotaDefaultWaitSeconds = positiveOrDefault(quotaDefaultWaitSeconds, DEFAULT_QUOTA_DEFAULT_WAIT_SECONDS);
		quotaMaxWaitSeconds = positiveOrDefault(quotaMaxWaitSeconds, DEFAULT_QUOTA_MAX_WAIT_SECONDS);
	}

	public Duration retryInitialBackoff() {
		return Duration.ofMillis(retryInitialBackoffMs);
	}

	public Duration quotaDefaultWait() {
		return Duration.ofSeconds(quotaDefaultWaitSeconds);
	}

	public Duration quotaMaxWait() {
		return Duration.ofSeconds(quotaMaxWaitSeconds);
	}

	private static Integer positiveOrDefault(Integer value, int defaultValue) {
		return value == null || value < 1 ? defaultValue : value;
	}
}
