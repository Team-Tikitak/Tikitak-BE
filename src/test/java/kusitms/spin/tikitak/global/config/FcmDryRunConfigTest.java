package kusitms.spin.tikitak.global.config;

import kusitms.spin.tikitak.service.notification.push.FcmDryRunMeasureRunner;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 측정 전용 빈(Properties, Runner)이 {@code fcm-dryrun & !prod} 프로필에서만 등록되는지 컨텍스트로 확인한다.
 * 컴포넌트 스캔과 같은 조건 평가를 받도록 빈 클래스를 {@code withUserConfiguration}으로 등록한다.
 * {@code ApplicationContextRunner}는 {@code ApplicationRunner}를 실행하지 않으므로 FCM 호출은 없다.
 */
class FcmDryRunConfigTest extends UnitTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withUserConfiguration(FcmDryRunConfig.class, FcmDryRunMeasureRunner.class);

	@Test
	@DisplayName("프로필이 없으면 측정 전용 빈이 하나도 없다")
	void registersNothingWithoutProfile() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();
			assertNoFcmDryRunBeans(context);
		});
	}

	@Test
	@DisplayName("prod 프로필이면 측정 전용 빈이 하나도 없다")
	void registersNothingWithProdProfile() {
		runWithProfiles("prod").run(context -> {
			assertThat(context).hasNotFailed();
			assertNoFcmDryRunBeans(context);
		});
	}

	@Test
	@DisplayName("fcm-dryrun과 prod 프로필이 함께 켜지면 측정 전용 빈이 하나도 없다")
	void registersNothingWithFcmDryRunAndProdProfiles() {
		runWithProfiles("fcm-dryrun", "prod").run(context -> {
			assertThat(context).hasNotFailed();
			assertNoFcmDryRunBeans(context);
		});
	}

	@Test
	@DisplayName("loadtest 프로필만으로는 측정 전용 빈이 하나도 없다")
	void registersNothingWithLoadTestProfileOnly() {
		runWithProfiles("loadtest").run(context -> {
			assertThat(context).hasNotFailed();
			assertNoFcmDryRunBeans(context);
		});
	}

	@Test
	@DisplayName("fcm-dryrun 프로필이면 Properties와 Runner가 각각 하나씩 등록되고, FirebaseMessaging 빈이 없어도 기동한다")
	void registersBeansWithFcmDryRunProfile() {
		runWithProfiles("fcm-dryrun").run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).hasSingleBean(FcmDryRunProperties.class);
			assertThat(context).hasSingleBean(FcmDryRunMeasureRunner.class);
		});
	}

	@Test
	@DisplayName("fcm-dryrun 프로필에서 FCM_DRYRUN_* 환경 변수(밑줄 형식)가 설정 키로 바인딩된다")
	void bindsUnderscoreEnvironmentVariables() {
		runWithProfiles("fcm-dryrun")
				.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
						new SystemEnvironmentPropertySource(
								StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
								Map.of(
										"FCM_DRYRUN_RUN_ON_STARTUP", "true",
										"FCM_DRYRUN_BUNDLES", "7",
										"FCM_DRYRUN_BUNDLE_SIZE", "100",
										"FCM_DRYRUN_CONCURRENCY", "4",
										"FCM_DRYRUN_PROBE_COUNT", "3",
										"FCM_DRYRUN_REAL_TOKEN", "abcdefghijklmnop",
										"FCM_DRYRUN_REAL_TOKEN_MEASURE", "true"))))
				.run(context -> {
					assertThat(context).hasNotFailed();

					FcmDryRunProperties properties = context.getBean(FcmDryRunProperties.class);
					assertThat(properties.runOnStartup()).isTrue();
					assertThat(properties.bundles()).isEqualTo(7);
					assertThat(properties.bundleSize()).isEqualTo(100);
					assertThat(properties.concurrency()).isEqualTo(4);
					assertThat(properties.probeCount()).isEqualTo(3);
					assertThat(properties.realToken()).isEqualTo("abcdefghijklmnop");
					assertThat(properties.realTokenMeasure()).isTrue();
				});
	}

	@Test
	@DisplayName("fcm-dryrun 프로필에서 real-token-measure=true인데 real-token이 없으면 기동이 실패한다")
	void failsWhenRealTokenMeasureWithoutRealToken() {
		runWithProfiles("fcm-dryrun")
				.withPropertyValues("fcm-dryrun.real-token-measure=true")
				.run(context -> {
					assertThat(context).hasFailed();
					assertThat(context.getStartupFailure()).rootCause()
							.isInstanceOf(IllegalArgumentException.class)
							.hasMessageContaining("fcm-dryrun.real-token-measure=true requires fcm-dryrun.real-token");
				});
	}

	private ApplicationContextRunner runWithProfiles(String... profiles) {
		return runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles));
	}

	private static void assertNoFcmDryRunBeans(AssertableApplicationContext context) {
		assertThat(context).doesNotHaveBean(FcmDryRunProperties.class);
		assertThat(context).doesNotHaveBean(FcmDryRunMeasureRunner.class);
		assertThat(context).doesNotHaveBean(FcmDryRunConfig.class);
	}
}
