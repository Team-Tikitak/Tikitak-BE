package kusitms.spin.tikitak.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 실제 FCM dry run 처리량 측정 설정(#252). {@link FcmDryRunConfig}가 {@code fcm-dryrun & !prod} 프로필에서만 등록한다.
 * 비어 있는 값(env 미설정)은 기본값을 쓰고, 범위 밖 값이면 바인딩이 실패해 기동이 멈춘다.
 * 숫자·불리언은 빈 env 값이 들어와도 바인딩되도록 래퍼 타입으로 받는다({@link DailyQuestionOpenedNotificationProperties}와 같은 이유).
 *
 * @param runOnStartup true면 기동 직후 별도 스레드에서 측정을 한 번 실행한다. 기본값 false
 * @param bundles      measure 단계에서 보내는 묶음 수. 1~50, 기본값 20
 * @param bundleSize   묶음 하나의 메시지 수. 1~500, 기본값 500
 * @param concurrency  measure 단계에서 동시에 보내는 묶음 수(전용 고정 풀 스레드 수). 1~4, 기본값 1
 * @param probeCount   메시지 1개짜리 묶음을 순차로 보내는 횟수. 0~20, 기본값 0
 * @param realToken    실제 기기 토큰. 비어 있으면 compare 단계를 건너뛴다. {@link #toString()}에는 가린 값만 나온다
 * @param realTokenMeasure true면 measure·probe 단계도 실제 토큰으로 보낸다(warmup은 가짜 그대로). 기본값 false.
 *                     true인데 {@code realToken}이 비어 있으면 기동이 실패한다
 */
@ConfigurationProperties(prefix = "fcm-dryrun")
public record FcmDryRunProperties(
		Boolean runOnStartup,
		Integer bundles,
		Integer bundleSize,
		Integer concurrency,
		Integer probeCount,
		String realToken,
		Boolean realTokenMeasure
) {

	public static final int DEFAULT_BUNDLES = 20;
	public static final int MAX_BUNDLES = 50;
	public static final int DEFAULT_BUNDLE_SIZE = 500;
	/** FCM {@code sendEach}가 한 번에 받는 메시지 수 상한. */
	public static final int MAX_BUNDLE_SIZE = 500;
	public static final int DEFAULT_CONCURRENCY = 1;
	public static final int MAX_CONCURRENCY = 4;
	public static final int DEFAULT_PROBE_COUNT = 0;
	public static final int MAX_PROBE_COUNT = 20;

	private static final int MASK_HEAD = 6;
	private static final int MASK_TAIL = 4;

	public FcmDryRunProperties {
		if (runOnStartup == null) {
			runOnStartup = false;
		}
		bundles = inRangeOrDefault("fcm-dryrun.bundles", bundles, 1, MAX_BUNDLES, DEFAULT_BUNDLES);
		bundleSize = inRangeOrDefault("fcm-dryrun.bundle-size", bundleSize, 1, MAX_BUNDLE_SIZE, DEFAULT_BUNDLE_SIZE);
		concurrency = inRangeOrDefault("fcm-dryrun.concurrency", concurrency, 1, MAX_CONCURRENCY, DEFAULT_CONCURRENCY);
		probeCount = inRangeOrDefault("fcm-dryrun.probe-count", probeCount, 0, MAX_PROBE_COUNT, DEFAULT_PROBE_COUNT);
		if (realToken != null && realToken.isBlank()) {
			realToken = null;
		} else if (realToken != null) {
			realToken = realToken.trim();
		}
		if (realTokenMeasure == null) {
			realTokenMeasure = false;
		}
		// 공백 토큰을 없음으로 바꾼 뒤에 확인한다. 메시지에는 토큰 값을 넣지 않는다
		if (realTokenMeasure && realToken == null) {
			throw new IllegalArgumentException(
					"fcm-dryrun.real-token-measure=true requires fcm-dryrun.real-token");
		}
	}

	public boolean hasRealToken() {
		return realToken != null;
	}

	/**
	 * 로그에 남길 수 있게 토큰을 가린다. 앞 6자와 뒤 4자만 남기고, 그보다 짧으면 전부 가린다.
	 *
	 * @return 가린 토큰. null이면 {@code none}
	 */
	public static String mask(String token) {
		if (token == null) {
			return "none";
		}
		if (token.length() <= MASK_HEAD + MASK_TAIL) {
			return "…";
		}
		return token.substring(0, MASK_HEAD) + "…" + token.substring(token.length() - MASK_TAIL);
	}

	/** 실제 토큰 전체가 로그·오류 메시지에 나오지 않도록 가린 값만 담는다. */
	@Override
	public String toString() {
		return "FcmDryRunProperties[runOnStartup=" + runOnStartup + ", bundles=" + bundles + ", bundleSize=" + bundleSize
				+ ", concurrency=" + concurrency + ", probeCount=" + probeCount + ", realToken=" + mask(realToken)
				+ ", realTokenMeasure=" + realTokenMeasure + "]";
	}

	private static Integer inRangeOrDefault(String name, Integer value, int min, int max, int defaultValue) {
		if (value == null) {
			return defaultValue;
		}
		if (value < min || value > max) {
			throw new IllegalArgumentException(
					name + " must be between " + min + " and " + max + ". value=" + value);
		}
		return value;
	}
}
