package kusitms.spin.tikitak.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 로컬 부하 측정 전용 설정(#215). {@link LoadTestConfig}가 {@code loadtest & !prod} 프로필에서만 등록하므로,
 * 다른 프로필에는 이 빈이 없다. 값이 잘못되면 바인딩이 실패해 기동이 멈춘다.
 */
@ConfigurationProperties(prefix = "loadtest")
public record LoadTestProperties(
		Push push,
		DailyQuestionOpened dailyQuestionOpened
) {

	public LoadTestProperties {
		if (push == null) {
			push = new Push(0L, 0.0, 0.0, 0L, 0.0, 0.0, 0L);
		}
		if (dailyQuestionOpened == null) {
			dailyQuestionOpened = new DailyQuestionOpened(false);
		}
	}

	/**
	 * 가짜 푸시 발송기 설정. 네 비율({@code failureRate}, {@code invalidTokenRate}, {@code quotaExceededRate},
	 * {@code unavailableRate})의 합은 1 이하다.
	 *
	 * @param delayMs            {@code send} 호출(발송) 1회마다 토큰 수와 관계없이 한 번 쉬는 시간. 0 이상
	 * @param failureRate        토큰별 {@code FAILED} 비율. 0~1
	 * @param invalidTokenRate   토큰별 {@code INVALID_TOKEN} 비율. 0~1
	 * @param seed               토큰별 결과를 정하는 해시의 시드
	 * @param quotaExceededRate  토큰별 한도 초과(429) {@code RETRYABLE} 비율. 0~1
	 * @param unavailableRate    토큰별 서버 오류(5xx) {@code RETRYABLE} 비율. 0~1
	 * @param retryAfterSeconds  한도 초과 결과에 담는 Retry-After(초). 0 이상, 0이면 담지 않음(헤더 없음)
	 */
	public record Push(
			long delayMs,
			double failureRate,
			double invalidTokenRate,
			long seed,
			double quotaExceededRate,
			double unavailableRate,
			long retryAfterSeconds
	) {

		public Push {
			if (delayMs < 0) {
				throw new IllegalArgumentException("loadtest.push.delay-ms must be >= 0. value=" + delayMs);
			}
			if (!isRate(failureRate)) {
				throw new IllegalArgumentException("loadtest.push.failure-rate must be between 0 and 1. value=" + failureRate);
			}
			if (!isRate(invalidTokenRate)) {
				throw new IllegalArgumentException(
						"loadtest.push.invalid-token-rate must be between 0 and 1. value=" + invalidTokenRate);
			}
			if (!isRate(quotaExceededRate)) {
				throw new IllegalArgumentException(
						"loadtest.push.quota-exceeded-rate must be between 0 and 1. value=" + quotaExceededRate);
			}
			if (!isRate(unavailableRate)) {
				throw new IllegalArgumentException(
						"loadtest.push.unavailable-rate must be between 0 and 1. value=" + unavailableRate);
			}
			if (retryAfterSeconds < 0) {
				throw new IllegalArgumentException(
						"loadtest.push.retry-after-seconds must be >= 0. value=" + retryAfterSeconds);
			}
			if (failureRate + invalidTokenRate + quotaExceededRate + unavailableRate > 1.0 + RATE_SUM_TOLERANCE) {
				throw new IllegalArgumentException(
						"loadtest.push.failure-rate + invalid-token-rate + quota-exceeded-rate + unavailable-rate "
								+ "must be <= 1. failureRate=" + failureRate + ", invalidTokenRate=" + invalidTokenRate
								+ ", quotaExceededRate=" + quotaExceededRate + ", unavailableRate=" + unavailableRate);
			}
		}

		/** 0.2 + 0.4 + 0.3 + 0.1(double 합 1.0000000000000002)처럼 합이 1인 설정이 부동소수 오차로 거부되지 않게 둔다. */
		private static final double RATE_SUM_TOLERANCE = 1e-9;

		private static boolean isRate(double value) {
			return value >= 0.0 && value <= 1.0;
		}
	}

	/**
	 * @param runOnStartup true면 기동 직후 오늘의 질문 공개 알림 배치를 한 번 실행한다
	 */
	public record DailyQuestionOpened(
			boolean runOnStartup
	) {
	}
}
