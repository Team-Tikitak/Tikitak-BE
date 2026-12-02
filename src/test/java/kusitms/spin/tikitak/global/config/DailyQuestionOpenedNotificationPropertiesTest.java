package kusitms.spin.tikitak.global.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kusitms.spin.tikitak.global.time.KstDateProvider;
import kusitms.spin.tikitak.repository.notification.MemberDeviceTokenRepository;
import kusitms.spin.tikitak.repository.team.TeamMemberRepository;
import kusitms.spin.tikitak.service.notification.DailyQuestionOpenedNotificationBatchService;
import kusitms.spin.tikitak.service.notification.NotificationBatchRunService;
import kusitms.spin.tikitak.service.notification.NotificationService;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class DailyQuestionOpenedNotificationPropertiesTest extends UnitTest {

	private final ApplicationContextRunner propertiesRunner = new ApplicationContextRunner()
			.withUserConfiguration(PropertiesOnlyConfig.class);

	/**
	 * {@link PropertiesConfig}와 같은 {@code @EnableConfigurationProperties} 등록 방식으로 Properties 빈을 올리고,
	 * 실제 배치 빈의 {@code @Scheduled} SpEL이 그 빈을 참조하는지 본다.
	 * {@link PropertiesConfig}를 그대로 쓰면 다른 Properties(R2 등)의 필수 값까지 필요해서 이 Properties만 등록한다.
	 * 배치 빈이 받는 전용 executor는 실제 {@link AsyncConfig}로 올린다.
	 */
	private final ApplicationContextRunner schedulingRunner = new ApplicationContextRunner()
			.withUserConfiguration(PropertiesOnlyConfig.class, SchedulingConfig.class, AsyncConfig.class)
			.withBean(TeamMemberRepository.class, () -> mock(TeamMemberRepository.class))
			.withBean(MemberDeviceTokenRepository.class, () -> mock(MemberDeviceTokenRepository.class))
			.withBean(NotificationService.class, () -> mock(NotificationService.class))
			.withBean(NotificationBatchRunService.class, () -> mock(NotificationBatchRunService.class))
			.withBean(KstDateProvider.class)
			.withBean(MeterRegistry.class, SimpleMeterRegistry::new)
			.withBean(DailyQuestionOpenedNotificationBatchService.class);

	@Test
	@DisplayName("설정 키가 없으면 바인딩된 빈의 cron은 기본 시각(매일 KST 10:03)이다")
	void bindsDefaultCronWhenKeyIsAbsent() {
		propertiesRunner.run(context -> {
			assertThat(context).hasNotFailed();

			assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).cron())
					.isEqualTo("0 3 10 * * *");
		});
	}

	@Test
	@DisplayName("설정 값이 빈 문자열이면 바인딩된 빈의 cron은 기본 시각(매일 KST 10:03)이다")
	void bindsDefaultCronWhenValueIsEmpty() {
		propertiesRunner
				.withPropertyValues("notification.daily-question-opened.cron=")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).cron())
							.isEqualTo("0 3 10 * * *");
				});
	}

	@Test
	@DisplayName("설정 값이 있으면 바인딩된 빈이 그 cron을 갖는다")
	void bindsGivenCron() {
		propertiesRunner
				.withPropertyValues("notification.daily-question-opened.cron=0 30 9 * * *")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).cron())
							.isEqualTo("0 30 9 * * *");
				});
	}

	@Test
	@DisplayName("chunk-size 키가 없으면 바인딩된 빈의 chunkSize는 1000이다")
	void bindsDefaultChunkSizeWhenKeyIsAbsent() {
		propertiesRunner.run(context -> {
			assertThat(context).hasNotFailed();

			assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).chunkSize())
					.isEqualTo(1000);
		});
	}

	@Test
	@DisplayName("chunk-size가 1 미만이면 바인딩된 빈의 chunkSize는 1000이다")
	void bindsDefaultChunkSizeWhenValueIsLessThanOne() {
		for (String value : List.of("0", "-5")) {
			propertiesRunner
					.withPropertyValues("notification.daily-question-opened.chunk-size=" + value)
					.run(context -> {
						assertThat(context).hasNotFailed();

						assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).chunkSize())
								.isEqualTo(1000);
					});
		}
	}

	@Test
	@DisplayName("chunk-size가 있으면 바인딩된 빈이 그 값을 갖는다")
	void bindsGivenChunkSize() {
		propertiesRunner
				.withPropertyValues("notification.daily-question-opened.chunk-size=1")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).chunkSize())
							.isEqualTo(1);
				});
	}

	@Test
	@DisplayName("parallelism 키가 없으면 바인딩된 빈의 parallelism은 1이다")
	void bindsDefaultParallelismWhenKeyIsAbsent() {
		propertiesRunner.run(context -> {
			assertThat(context).hasNotFailed();

			assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).parallelism())
					.isEqualTo(1);
		});
	}

	@Test
	@DisplayName("parallelism이 비어 있거나(application.yaml의 env 미설정) 1 미만이면 바인딩된 빈의 parallelism은 1이다")
	void bindsDefaultParallelismWhenValueIsEmptyOrLessThanOne() {
		for (String value : List.of("", "0", "-3")) {
			propertiesRunner
					.withPropertyValues("notification.daily-question-opened.parallelism=" + value)
					.run(context -> {
						assertThat(context).hasNotFailed();

						assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).parallelism())
								.as("parallelism=%s", value)
								.isEqualTo(1);
					});
		}
	}

	@Test
	@DisplayName("main application.yaml의 parallelism 줄을 env 없이 바인딩하면(빈 값) 기동이 실패하지 않고 parallelism은 1이다")
	void bindsDefaultParallelismFromMainApplicationYamlWithoutEnv() throws IOException {
		// 테스트 클래스패스에서는 src/test/resources/application.yaml이 main 것을 가려서, main 파일을 직접 읽는다.
		List<PropertySource<?>> mainYaml = new YamlPropertySourceLoader()
				.load("main-application-yaml", new FileSystemResource("src/main/resources/application.yaml"));
		assertThat(mainYaml).isNotEmpty();

		propertiesRunner
				.withInitializer(context -> mainYaml.forEach(context.getEnvironment().getPropertySources()::addLast))
				.withSystemProperties("DAILY_QUESTION_OPENED_NOTIFICATION_PARALLELISM=")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context.getEnvironment().getProperty("notification.daily-question-opened.parallelism"))
							.isEmpty();
					assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).parallelism())
							.isEqualTo(1);
				});
	}

	@Test
	@DisplayName("속도·재시도 5개 키가 없으면 바인딩된 빈은 기본값(8000/s, 60초, 3회, 1000ms, 60초)을 갖는다")
	void bindsDefaultRateAndRetryValuesWhenKeysAreAbsent() {
		propertiesRunner.run(context -> {
			assertThat(context).hasNotFailed();

			assertRateAndRetry(context.getBean(DailyQuestionOpenedNotificationProperties.class),
					8000, 60, 3, 1000, 60);
		});
	}

	@Test
	@DisplayName("속도·재시도 5개 값이 비어 있거나 0·음수면 바인딩된 빈은 기본값을 갖는다")
	void bindsDefaultRateAndRetryValuesWhenEmptyOrLessThanOne() {
		for (String value : List.of("", "0", "-2")) {
			propertiesRunner
					.withPropertyValues(
							"notification.daily-question-opened.rate-per-second=" + value,
							"notification.daily-question-opened.ramp-up-seconds=" + value,
							"notification.daily-question-opened.max-retries=" + value,
							"notification.daily-question-opened.retry-initial-backoff-ms=" + value,
							"notification.daily-question-opened.quota-default-wait-seconds=" + value)
					.run(context -> {
						assertThat(context).hasNotFailed();

						assertRateAndRetry(context.getBean(DailyQuestionOpenedNotificationProperties.class),
								8000, 60, 3, 1000, 60);
					});
		}
	}

	@Test
	@DisplayName("속도·재시도 5개 값이 있으면 바인딩된 빈이 그 값을 갖고, 대기 시간은 Duration으로 바뀐다")
	void bindsGivenRateAndRetryValues() {
		propertiesRunner
				.withPropertyValues(
						"notification.daily-question-opened.rate-per-second=500",
						"notification.daily-question-opened.ramp-up-seconds=1",
						"notification.daily-question-opened.max-retries=5",
						"notification.daily-question-opened.retry-initial-backoff-ms=250",
						"notification.daily-question-opened.quota-default-wait-seconds=7")
				.run(context -> {
					assertThat(context).hasNotFailed();

					DailyQuestionOpenedNotificationProperties properties =
							context.getBean(DailyQuestionOpenedNotificationProperties.class);
					assertRateAndRetry(properties, 500, 1, 5, 250, 7);
					assertThat(properties.retryInitialBackoff()).isEqualTo(Duration.ofMillis(250));
					assertThat(properties.quotaDefaultWait()).isEqualTo(Duration.ofSeconds(7));
				});
	}

	@Test
	@DisplayName("quota-max-wait-seconds 키가 없거나 비어 있거나 0·음수면 바인딩된 빈은 기본값 120초를 갖는다")
	void bindsDefaultQuotaMaxWaitWhenAbsentEmptyOrLessThanOne() {
		propertiesRunner.run(context -> {
			assertThat(context).hasNotFailed();

			DailyQuestionOpenedNotificationProperties properties =
					context.getBean(DailyQuestionOpenedNotificationProperties.class);
			assertThat(properties.quotaMaxWaitSeconds()).isEqualTo(120);
			assertThat(properties.quotaMaxWait()).isEqualTo(Duration.ofSeconds(120));
		});
		for (String value : List.of("", "0", "-2")) {
			propertiesRunner
					.withPropertyValues("notification.daily-question-opened.quota-max-wait-seconds=" + value)
					.run(context -> {
						assertThat(context).hasNotFailed();

						assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).quotaMaxWaitSeconds())
								.as("quota-max-wait-seconds=%s", value)
								.isEqualTo(120);
					});
		}
	}

	@Test
	@DisplayName("quota-max-wait-seconds가 있으면 바인딩된 빈이 그 값을 갖고, Duration으로 바뀐다")
	void bindsGivenQuotaMaxWait() {
		propertiesRunner
				.withPropertyValues("notification.daily-question-opened.quota-max-wait-seconds=30")
				.run(context -> {
					assertThat(context).hasNotFailed();

					DailyQuestionOpenedNotificationProperties properties =
							context.getBean(DailyQuestionOpenedNotificationProperties.class);
					assertThat(properties.quotaMaxWaitSeconds()).isEqualTo(30);
					assertThat(properties.quotaMaxWait()).isEqualTo(Duration.ofSeconds(30));
				});
	}

	@Test
	@DisplayName("main application.yaml의 rate-per-second·ramp-up-seconds 줄을 env 없이 바인딩하면(빈 값) 기동이 실패하지 않고 기본값이다")
	void bindsDefaultRateFromMainApplicationYamlWithoutEnv() throws IOException {
		List<PropertySource<?>> mainYaml = new YamlPropertySourceLoader()
				.load("main-application-yaml", new FileSystemResource("src/main/resources/application.yaml"));
		assertThat(mainYaml).isNotEmpty();

		propertiesRunner
				.withInitializer(context -> mainYaml.forEach(context.getEnvironment().getPropertySources()::addLast))
				.withSystemProperties(
						"DAILY_QUESTION_OPENED_NOTIFICATION_RATE_PER_SECOND=",
						"DAILY_QUESTION_OPENED_NOTIFICATION_RAMP_UP_SECONDS=")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context.getEnvironment().getProperty("notification.daily-question-opened.rate-per-second"))
							.isEmpty();
					assertThat(context.getEnvironment().getProperty("notification.daily-question-opened.ramp-up-seconds"))
							.isEmpty();
					DailyQuestionOpenedNotificationProperties properties =
							context.getBean(DailyQuestionOpenedNotificationProperties.class);
					assertThat(properties.ratePerSecond()).isEqualTo(8000);
					assertThat(properties.rampUpSeconds()).isEqualTo(60);
				});
	}

	@Test
	@DisplayName("main application.yaml의 rate-per-second·ramp-up-seconds 줄은 env 값을 받는다")
	void bindsRateFromMainApplicationYamlEnv() throws IOException {
		List<PropertySource<?>> mainYaml = new YamlPropertySourceLoader()
				.load("main-application-yaml", new FileSystemResource("src/main/resources/application.yaml"));

		propertiesRunner
				.withInitializer(context -> mainYaml.forEach(context.getEnvironment().getPropertySources()::addLast))
				.withSystemProperties(
						"DAILY_QUESTION_OPENED_NOTIFICATION_RATE_PER_SECOND=1234",
						"DAILY_QUESTION_OPENED_NOTIFICATION_RAMP_UP_SECONDS=5")
				.run(context -> {
					assertThat(context).hasNotFailed();

					DailyQuestionOpenedNotificationProperties properties =
							context.getBean(DailyQuestionOpenedNotificationProperties.class);
					assertThat(properties.ratePerSecond()).isEqualTo(1234);
					assertThat(properties.rampUpSeconds()).isEqualTo(5);
				});
	}

	@Test
	@DisplayName("parallelism이 있으면 바인딩된 빈이 그 값을 갖는다")
	void bindsGivenParallelism() {
		propertiesRunner
				.withPropertyValues("notification.daily-question-opened.parallelism=4")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context.getBean(DailyQuestionOpenedNotificationProperties.class).parallelism())
							.isEqualTo(4);
				});
	}

	@Test
	@DisplayName("실제 배치 빈이 전용 executor 빈과 함께 뜬다")
	void startsBatchBeanWithDedicatedExecutor() {
		schedulingRunner
				.withPropertyValues("notification.daily-question-opened.parallelism=3")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(context).hasSingleBean(DailyQuestionOpenedNotificationBatchService.class);
					ThreadPoolTaskExecutor executor = context.getBean(
							AsyncConfig.DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR, ThreadPoolTaskExecutor.class);
					assertThat(executor.getCorePoolSize()).isEqualTo(3);
					// Executor 빈이 둘(notificationExecutor 포함)이라 @Qualifier로 전용 executor를 받았는지 본다.
					assertThat(ReflectionTestUtils.getField(
							context.getBean(DailyQuestionOpenedNotificationBatchService.class), "chunkExecutor"))
							.isSameAs(executor);
				});
	}

	@Test
	@DisplayName("@EnableConfigurationProperties로 등록된 빈 이름은 <prefix>-<FQCN>이다")
	void registersBeanWithPrefixAndFqcnName() {
		propertiesRunner.run(context -> {
			assertThat(context).hasNotFailed();

			assertThat(context.getBeanNamesForType(DailyQuestionOpenedNotificationProperties.class))
					.containsExactly(DailyQuestionOpenedNotificationProperties.BEAN_NAME);
			assertThat(DailyQuestionOpenedNotificationProperties.BEAN_NAME).isEqualTo(
					"notification.daily-question-opened-"
							+ "kusitms.spin.tikitak.global.config.DailyQuestionOpenedNotificationProperties"
			);
		});
	}

	@Test
	@DisplayName("cron을 설정하면 배치가 그 표현식의 cron 작업으로 등록된다")
	void registersCronTaskWithConfiguredExpression() {
		schedulingRunner
				.withPropertyValues("notification.daily-question-opened.cron=0 30 9 * * *")
				.run(context -> {
					assertThat(context).hasNotFailed();

					assertThat(cronExpressions(context.getBean(ScheduledTaskHolder.class)))
							.containsExactly("0 30 9 * * *");
				});
	}

	@Test
	@DisplayName("cron 키가 없으면 배치가 기본값(매일 KST 10:03) cron 작업으로 등록된다")
	void registersCronTaskWithDefaultExpression() {
		schedulingRunner.run(context -> {
			assertThat(context).hasNotFailed();

			assertThat(cronExpressions(context.getBean(ScheduledTaskHolder.class)))
					.containsExactly("0 3 10 * * *");
		});
	}

	@Test
	@DisplayName("cron이 -이면 정시 배치는 스케줄에 등록되지 않고, 재개 스케줄러(fixedDelay)만 남는다")
	void doesNotRegisterTaskWhenCronIsDisabled() {
		schedulingRunner
				.withPropertyValues("notification.daily-question-opened.cron=-")
				.run(context -> {
					assertThat(context).hasNotFailed();

					List<ScheduledTask> tasks = context.getBean(ScheduledTaskHolder.class).getScheduledTasks().stream()
							.toList();
					assertThat(cronExpressions(context.getBean(ScheduledTaskHolder.class))).isEmpty();
					// 재개 스케줄러는 cron 설정과 상관없이 등록된다(오늘 행이 없으면 아무것도 하지 않음, #241).
					assertThat(tasks).singleElement()
							.extracting(ScheduledTask::getTask)
							.isInstanceOf(FixedDelayTask.class);
				});
	}

	private static void assertRateAndRetry(DailyQuestionOpenedNotificationProperties properties, int ratePerSecond,
			int rampUpSeconds, int maxRetries, int retryInitialBackoffMs, int quotaDefaultWaitSeconds) {
		assertThat(properties.ratePerSecond()).isEqualTo(ratePerSecond);
		assertThat(properties.rampUpSeconds()).isEqualTo(rampUpSeconds);
		assertThat(properties.maxRetries()).isEqualTo(maxRetries);
		assertThat(properties.retryInitialBackoffMs()).isEqualTo(retryInitialBackoffMs);
		assertThat(properties.quotaDefaultWaitSeconds()).isEqualTo(quotaDefaultWaitSeconds);
	}

	private List<String> cronExpressions(ScheduledTaskHolder holder) {
		return holder.getScheduledTasks().stream()
				.map(ScheduledTask::getTask)
				.filter(CronTask.class::isInstance)
				.map(task -> ((CronTask)task).getExpression())
				.toList();
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(DailyQuestionOpenedNotificationProperties.class)
	static class PropertiesOnlyConfig {
	}

	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	static class SchedulingConfig {
	}
}
