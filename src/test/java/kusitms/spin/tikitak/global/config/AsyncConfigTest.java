package kusitms.spin.tikitak.global.config;

import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AsyncConfig}의 executor 빈 설정을 컨텍스트로 확인한다. 병렬도는 실제 Properties 바인딩 경로로 넣는다.
 */
class AsyncConfigTest extends UnitTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withUserConfiguration(PropertiesOnlyConfig.class, AsyncConfig.class);

	@Test
	@DisplayName("오늘의 질문 알림 executor는 core, max, 큐 용량이 parallelism과 같고 종료 시 진행 중 작업을 최대 20초 기다린다")
	void configuresDailyQuestionOpenedNotificationExecutorWithParallelism() {
		runner.withPropertyValues("notification.daily-question-opened.parallelism=4")
				.run(context -> {
					assertThat(context).hasNotFailed();

					ThreadPoolTaskExecutor executor = context.getBean(
							AsyncConfig.DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR, ThreadPoolTaskExecutor.class);
					assertThat(executor.getCorePoolSize()).isEqualTo(4);
					assertThat(executor.getMaxPoolSize()).isEqualTo(4);
					assertThat(executor.getQueueCapacity()).isEqualTo(4);
					assertThat(executor.getThreadNamePrefix()).isEqualTo("daily-question-notification-");
					assertThat(ReflectionTestUtils.getField(executor, "waitForTasksToCompleteOnShutdown"))
							.isEqualTo(true);
					assertThat(ReflectionTestUtils.getField(executor, "awaitTerminationMillis")).isEqualTo(20_000L);
				});
	}

	@Test
	@DisplayName("parallelism 키가 없으면 오늘의 질문 알림 executor는 스레드 1개, 큐 용량 1이다")
	void configuresDailyQuestionOpenedNotificationExecutorWithDefaultParallelism() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();

			ThreadPoolTaskExecutor executor = context.getBean(
					AsyncConfig.DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR, ThreadPoolTaskExecutor.class);
			assertThat(executor.getCorePoolSize()).isEqualTo(1);
			assertThat(executor.getMaxPoolSize()).isEqualTo(1);
			assertThat(executor.getQueueCapacity()).isEqualTo(1);
		});
	}

	@Test
	@DisplayName("notificationExecutor 설정은 parallelism과 관계없이 그대로다(core 2, max 4, 큐 50)")
	void keepsNotificationExecutorSettings() {
		runner.withPropertyValues("notification.daily-question-opened.parallelism=8")
				.run(context -> {
					assertThat(context).hasNotFailed();

					ThreadPoolTaskExecutor executor = context.getBean("notificationExecutor", ThreadPoolTaskExecutor.class);
					assertThat(executor.getCorePoolSize()).isEqualTo(2);
					assertThat(executor.getMaxPoolSize()).isEqualTo(4);
					assertThat(executor.getQueueCapacity()).isEqualTo(50);
					assertThat(executor.getThreadNamePrefix()).isEqualTo("notification-");
					assertThat(ReflectionTestUtils.getField(executor, "waitForTasksToCompleteOnShutdown"))
							.isEqualTo(true);
					assertThat(ReflectionTestUtils.getField(executor, "awaitTerminationMillis")).isEqualTo(20_000L);
				});
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(DailyQuestionOpenedNotificationProperties.class)
	static class PropertiesOnlyConfig {
	}
}
