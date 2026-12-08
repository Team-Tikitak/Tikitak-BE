package kusitms.spin.tikitak.global.config;

import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 생성자를 직접 부르지 않고 바인딩 경로({@code @EnableConfigurationProperties})로 기본값과 범위 검사를 확인한다.
 */
class FcmDryRunPropertiesTest extends UnitTest {

	private static final String REAL_TOKEN =
			"realTk_0123456789abcdefghij:APA91bZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZTAIL";

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withUserConfiguration(PropertiesOnlyConfig.class);

	@Test
	@DisplayName("설정 키가 없으면 기본값(실행 안 함, 20묶음, 500개, 동시 1, probe 0, 실제 토큰 없음, 실제 토큰 측정 안 함)으로 바인딩된다")
	void bindsDefaultsWhenKeysAreAbsent() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();

			assertDefaults(context.getBean(FcmDryRunProperties.class));
		});
	}

	@Test
	@DisplayName("값이 비어 있으면(env 미설정) 기동이 실패하지 않고 기본값으로 바인딩된다")
	void bindsDefaultsWhenValuesAreEmpty() {
		runner.withPropertyValues(
						"fcm-dryrun.run-on-startup=",
						"fcm-dryrun.bundles=",
						"fcm-dryrun.bundle-size=",
						"fcm-dryrun.concurrency=",
						"fcm-dryrun.probe-count=",
						"fcm-dryrun.real-token=",
						"fcm-dryrun.real-token-measure=")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertDefaults(context.getBean(FcmDryRunProperties.class));
				});
	}

	@Test
	@DisplayName("real-token이 공백뿐이면 실제 토큰 없음으로 바인딩된다")
	void bindsBlankRealTokenAsAbsent() {
		runner.withPropertyValues("fcm-dryrun.real-token=   ")
				.run(context -> {
					assertThat(context).hasNotFailed();

					FcmDryRunProperties properties = context.getBean(FcmDryRunProperties.class);
					assertThat(properties.realToken()).isNull();
					assertThat(properties.hasRealToken()).isFalse();
				});
	}

	@Test
	@DisplayName("범위 경계값(최소·최대)은 그대로 바인딩된다")
	void bindsBoundaryValues() {
		runner.withPropertyValues(
						"fcm-dryrun.run-on-startup=true",
						"fcm-dryrun.bundles=1",
						"fcm-dryrun.bundle-size=1",
						"fcm-dryrun.concurrency=1",
						"fcm-dryrun.probe-count=0",
						"fcm-dryrun.real-token=" + REAL_TOKEN)
				.run(context -> {
					assertThat(context).hasNotFailed();

					FcmDryRunProperties properties = context.getBean(FcmDryRunProperties.class);
					assertThat(properties.runOnStartup()).isTrue();
					assertThat(properties.bundles()).isEqualTo(1);
					assertThat(properties.bundleSize()).isEqualTo(1);
					assertThat(properties.concurrency()).isEqualTo(1);
					assertThat(properties.probeCount()).isZero();
					assertThat(properties.realToken()).isEqualTo(REAL_TOKEN);
				});
		runner.withPropertyValues(
						"fcm-dryrun.bundles=50",
						"fcm-dryrun.bundle-size=500",
						"fcm-dryrun.concurrency=4",
						"fcm-dryrun.probe-count=20")
				.run(context -> {
					assertThat(context).hasNotFailed();

					FcmDryRunProperties properties = context.getBean(FcmDryRunProperties.class);
					assertThat(properties.bundles()).isEqualTo(50);
					assertThat(properties.bundleSize()).isEqualTo(500);
					assertThat(properties.concurrency()).isEqualTo(4);
					assertThat(properties.probeCount()).isEqualTo(20);
				});
	}

	@Test
	@DisplayName("범위 밖 값(bundles 0·51, bundle-size 0·501, concurrency 0·5, probe-count -1·21)이면 기동이 실패한다")
	void failsWhenValueIsOutOfRange() {
		Map<String, List<String>> invalidValues = Map.of(
				"fcm-dryrun.bundles", List.of("0", "51"),
				"fcm-dryrun.bundle-size", List.of("0", "501"),
				"fcm-dryrun.concurrency", List.of("0", "5"),
				"fcm-dryrun.probe-count", List.of("-1", "21"));

		invalidValues.forEach((key, values) -> values.forEach(value -> runner
				.withPropertyValues(key + "=" + value)
				.run(context -> {
					assertThat(context).as("%s=%s", key, value).hasFailed();
					assertThat(context.getStartupFailure()).as("%s=%s", key, value).rootCause()
							.isInstanceOf(IllegalArgumentException.class)
							.hasMessageContaining(key + " must be between")
							.hasMessageContaining("value=" + value);
				})));
	}

	@Test
	@DisplayName("실제 토큰과 범위 밖 값을 함께 넣어 기동이 실패해도 실패 메시지(원인 포함)에 실제 토큰 전체가 없다")
	void doesNotExposeRealTokenInStartupFailure() {
		runner.withPropertyValues("fcm-dryrun.real-token=" + REAL_TOKEN, "fcm-dryrun.bundles=0")
				.run(context -> {
					assertThat(context).hasFailed();
					for (Throwable cause = context.getStartupFailure(); cause != null; cause = cause.getCause()) {
						assertThat(String.valueOf(cause.getMessage())).doesNotContain(REAL_TOKEN);
					}
				});
	}

	@Test
	@DisplayName("real-token-measure=true면 실제 토큰과 함께 바인딩된다")
	void bindsRealTokenMeasureWithRealToken() {
		runner.withPropertyValues("fcm-dryrun.real-token=" + REAL_TOKEN, "fcm-dryrun.real-token-measure=true")
				.run(context -> {
					assertThat(context).hasNotFailed();

					FcmDryRunProperties properties = context.getBean(FcmDryRunProperties.class);
					assertThat(properties.realTokenMeasure()).isTrue();
					assertThat(properties.realToken()).isEqualTo(REAL_TOKEN);
				});
	}

	@Test
	@DisplayName("real-token-measure=true인데 real-token이 없거나 공백뿐이면 기동이 실패한다")
	void failsWhenRealTokenMeasureWithoutRealToken() {
		List.of(new String[] {"fcm-dryrun.real-token-measure=true"},
				new String[] {"fcm-dryrun.real-token-measure=true", "fcm-dryrun.real-token="},
				new String[] {"fcm-dryrun.real-token-measure=true", "fcm-dryrun.real-token=   "})
				.forEach(values -> runner.withPropertyValues(values)
						.run(context -> {
							assertThat(context).as(String.join(",", values)).hasFailed();
							assertThat(context.getStartupFailure()).as(String.join(",", values)).rootCause()
									.isInstanceOf(IllegalArgumentException.class)
									.hasMessageContaining("fcm-dryrun.real-token-measure=true requires fcm-dryrun.real-token");
						}));
	}

	@Test
	@DisplayName("toString에는 실제 토큰 전체가 아니라 앞 6자·뒤 4자만 나온다")
	void masksRealTokenInToString() {
		runner.withPropertyValues("fcm-dryrun.real-token=" + REAL_TOKEN)
				.run(context -> {
					String text = context.getBean(FcmDryRunProperties.class).toString();

					assertThat(text).doesNotContain(REAL_TOKEN);
					assertThat(text).contains("realToken=realTk…TAIL");
					assertThat(text).contains("realTokenMeasure=false");
				});
	}

	@Test
	@DisplayName("mask는 10자 이하 토큰을 전부 가리고, null이면 none을 돌려준다")
	void masksShortAndNullToken() {
		assertThat(FcmDryRunProperties.mask("0123456789")).isEqualTo("…");
		assertThat(FcmDryRunProperties.mask("0123456789A")).isEqualTo("012345…789A");
		assertThat(FcmDryRunProperties.mask(null)).isEqualTo("none");
	}

	private static void assertDefaults(FcmDryRunProperties properties) {
		assertThat(properties.runOnStartup()).isFalse();
		assertThat(properties.bundles()).isEqualTo(20);
		assertThat(properties.bundleSize()).isEqualTo(500);
		assertThat(properties.concurrency()).isEqualTo(1);
		assertThat(properties.probeCount()).isZero();
		assertThat(properties.realToken()).isNull();
		assertThat(properties.hasRealToken()).isFalse();
		assertThat(properties.realTokenMeasure()).isFalse();
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(FcmDryRunProperties.class)
	static class PropertiesOnlyConfig {
	}
}
