package kusitms.spin.tikitak.service.notification.push;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 배치 실행 1회 동안 발송 토큰 수를 초당 상한 이하로 맞춘다. 실행마다 새로 만들고, 만든 시각부터 램프업이 시작된다.
 * <p>
 * 허용 속도는 시작 뒤 경과 {@code e}초에서 {@code rate × max(1, e) / rampUp}(e &lt; rampUp)이고, 그 뒤로는 {@code rate}다.
 * {@link #acquire}는 요청한 토큰 수만큼 허용 구간을 예약하고, 그 구간이 끝나는 시각까지 기다린다. 그래서 요청이 끊이지 않으면
 * 경과 {@code e}초까지 돌려준 토큰 합은 속도를 0부터 {@code e}까지 적분한 값과 같다.
 * 쉬는 동안 허용량은 쌓이지 않는다(예약은 지금 시각보다 앞에서 시작하지 않는다).
 * <p>
 * {@link #pauseFor}는 그 시각까지 모든 {@link #acquire}를 멈춘다. 여러 번 부르면 늦게 끝나는 쪽이 이긴다.
 * 멈춘 뒤의 예약은 멈춤이 끝나는 시각부터 시작해, 멈춘 동안의 허용량이 한꺼번에 나가지 않는다.
 * 이미 예약하고 기다리던 {@link #acquire}도 돌아가기 전에 멈춤이 끝날 때까지 더 기다린다.
 * <p>
 * 상태는 {@code synchronized}로 지키고, 기다리는 동안에는 잠금을 쥐지 않는다. 시계와 sleep은 주입받는다.
 * 인자 검증은 하지 않으므로 {@code ratePerSecond}, {@code rampUpSeconds}는 1 이상이어야 한다
 * ({@code DailyQuestionOpenedNotificationProperties}가 1 미만을 기본값으로 바꾼다).
 */
public class PushRateLimiter {

	private static final double NANOS_PER_SECOND = 1_000_000_000d;

	private final double ratePerSecond;
	private final double rampUpSeconds;
	private final Clock clock;
	private final Sleeper sleeper;
	private final Instant startedAt;

	/** 다음 예약이 시작할 수 있는 가장 이른 시각. */
	private Instant nextFreeAt;
	/** 이 시각까지 모든 acquire를 멈춘다. */
	private Instant pausedUntil;

	public PushRateLimiter(int ratePerSecond, int rampUpSeconds, Clock clock, Sleeper sleeper) {
		this.ratePerSecond = ratePerSecond;
		this.rampUpSeconds = rampUpSeconds;
		this.clock = clock;
		this.sleeper = sleeper;
		this.startedAt = clock.instant();
		this.nextFreeAt = startedAt;
		this.pausedUntil = startedAt;
	}

	/**
	 * {@code tokens}개를 보낼 수 있을 때까지 기다린다. 0 이하면 바로 돌아간다.
	 *
	 * @throws InterruptedException 기다리는 중 인터럽트되면. 예약한 허용량은 돌려받지 않는다
	 */
	public void acquire(int tokens) throws InterruptedException {
		if (tokens <= 0) {
			return;
		}
		Instant readyAt = reserve(tokens);
		sleepUntil(readyAt);
		// 예약한 뒤 다른 스레드가 건 멈춤도 지킨다.
		while (true) {
			Instant until = pausedUntil();
			if (!clock.instant().isBefore(until)) {
				return;
			}
			sleepUntil(until);
		}
	}

	/**
	 * 지금부터 {@code duration} 동안 모든 {@link #acquire}를 멈춘다. 이미 더 늦게 끝나는 멈춤이 있으면 그대로 둔다.
	 */
	public synchronized void pauseFor(Duration duration) {
		Instant until = clock.instant().plus(duration);
		if (until.isAfter(pausedUntil)) {
			pausedUntil = until;
		}
	}

	private synchronized Instant reserve(int tokens) {
		Instant from = latest(nextFreeAt, clock.instant(), pausedUntil);
		double fromSeconds = secondsSinceStart(from);
		double toSeconds = elapsedAt(allowanceAt(fromSeconds) + tokens);
		Instant readyAt = startedAt.plusNanos(Math.round(toSeconds * NANOS_PER_SECOND));
		nextFreeAt = readyAt;
		return readyAt;
	}

	private synchronized Instant pausedUntil() {
		return pausedUntil;
	}

	private void sleepUntil(Instant until) throws InterruptedException {
		Duration wait = Duration.between(clock.instant(), until);
		if (wait.isPositive()) {
			sleeper.sleep(wait);
		}
	}

	/**
	 * 시작부터 경과 {@code e}초까지의 누적 허용량(속도의 적분).
	 */
	double allowanceAt(double e) {
		double initialRate = ratePerSecond / rampUpSeconds;
		if (e <= 1) {
			return initialRate * e;
		}
		if (e <= rampUpSeconds) {
			return initialRate + ratePerSecond * (e * e - 1) / (2 * rampUpSeconds);
		}
		return allowanceAtRampEnd() + ratePerSecond * (e - rampUpSeconds);
	}

	/**
	 * {@link #allowanceAt}의 역함수: 누적 허용량이 {@code allowance}가 되는 경과 초.
	 */
	double elapsedAt(double allowance) {
		double initialRate = ratePerSecond / rampUpSeconds;
		if (allowance <= initialRate) {
			return allowance / initialRate;
		}
		if (allowance <= allowanceAtRampEnd()) {
			return Math.sqrt(2 * rampUpSeconds * allowance / ratePerSecond - 1);
		}
		return rampUpSeconds + (allowance - allowanceAtRampEnd()) / ratePerSecond;
	}

	private double allowanceAtRampEnd() {
		// rampUp이 1이면 e ≤ 1 구간에서 이미 최대 속도이므로 1초 시점의 값과 같다.
		return ratePerSecond / rampUpSeconds
				+ ratePerSecond * (rampUpSeconds * rampUpSeconds - 1) / (2 * rampUpSeconds);
	}

	private double secondsSinceStart(Instant instant) {
		return Duration.between(startedAt, instant).toNanos() / NANOS_PER_SECOND;
	}

	private static Instant latest(Instant a, Instant b, Instant c) {
		Instant max = a.isAfter(b) ? a : b;
		return max.isAfter(c) ? max : c;
	}

	/**
	 * 기다리기. 운영에서는 {@code Thread::sleep}, 테스트에서는 가짜 시계를 옮기는 구현을 넣는다.
	 */
	@FunctionalInterface
	public interface Sleeper {

		void sleep(Duration duration) throws InterruptedException;
	}
}
