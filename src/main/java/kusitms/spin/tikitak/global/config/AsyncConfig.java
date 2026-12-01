package kusitms.spin.tikitak.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@EnableAsync
@Configuration
public class AsyncConfig {

	public static final String DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR = "dailyQuestionOpenedNotificationExecutor";

	@Bean(name = "notificationExecutor")
	public Executor notificationExecutor() {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(2);
		executor.setMaxPoolSize(4);
		executor.setQueueCapacity(50);
		executor.setThreadNamePrefix("notification-");
		executor.setWaitForTasksToCompleteOnShutdown(true);
		executor.setAwaitTerminationSeconds(20);
		executor.initialize();
		return executor;
	}

	/**
	 * 오늘의 질문 도착 알림 배치의 청크 작업(토큰 조회 + 묶음 발송) 전용. 스레드 수는 병렬도와 같다.
	 * 배치가 세마포어로 진행 중인 청크를 병렬도 이하로 막으므로 큐는 병렬도만큼이면 차지 않는다(거부는 종료 중일 때만).
	 * 초기화는 컨테이너의 {@code afterPropertiesSet}에 맡긴다.
	 */
	@Bean(name = DAILY_QUESTION_OPENED_NOTIFICATION_EXECUTOR)
	public ThreadPoolTaskExecutor dailyQuestionOpenedNotificationExecutor(
			DailyQuestionOpenedNotificationProperties properties) {
		int parallelism = properties.parallelism();
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(parallelism);
		executor.setMaxPoolSize(parallelism);
		executor.setQueueCapacity(parallelism);
		executor.setThreadNamePrefix("daily-question-notification-");
		executor.setWaitForTasksToCompleteOnShutdown(true);
		executor.setAwaitTerminationSeconds(20);
		return executor;
	}
}
