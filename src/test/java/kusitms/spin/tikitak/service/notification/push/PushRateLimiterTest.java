package kusitms.spin.tikitak.service.notification.push;

import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class PushRateLimiterTest extends UnitTest {

	private static final Instant START = Instant.parse("2030-01-01T00:00:00Z");

	private final FakeClock clock = new FakeClock(START);
	/** sleep 요청 기록. 가짜 시계를 그만큼 옮긴다. */
	private final List<Duration> sleeps = new ArrayList<>();
	private final PushRateLimiter.Sleeper sleeper = duration -> {
		sleeps.add(duration);
		clock.advance(duration);
	};

	@Test
	@DisplayName("램프업 중(1초 전, 1초~램프업)과 뒤의 누적 허용량이 식과 맞다: rate 100, 램프업 10초")
	void cumulativeAllowanceFollowsLinearRampUp() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 10, clock, sleeper);

		// 1초 전: 속도 100 × 1/10 = 10/s → 10개는 1초
		limiter.acquire(10);
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(1));
		// 1초~10초: 누적 10 + 100(e² - 1)/20. 25개가 되는 e = 2
		limiter.acquire(15);
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(2));
		// 램프업 끝(10초)의 누적은 10 + 100 × 99 / 20 = 505
		limiter.acquire(480);
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(10));
		// 뒤로는 100/s → 200개는 2초
		limiter.acquire(200);
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(12));
	}

	@Test
	@DisplayName("1개씩 끊임없이 받으면 각 시점까지 돌려준 토큰 수가 누적 허용량 식의 값과 1개 안에서 맞는다")
	void cumulativeAllowanceMatchesFormulaTokenByToken() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 10, clock, sleeper);

		for (int consumed = 1; consumed <= 800; consumed++) {
			limiter.acquire(1);
			double e = seconds(elapsed());
			assertThat((double)consumed).as("consumed at %.6fs", e).isCloseTo(allowance(100, 10, e), within(1e-3));
		}
		// 800 = 505 + 100 × (e - 10) → e = 12.95
		assertThat(seconds(elapsed())).isCloseTo(12.95, within(1e-6));
	}

	@Test
	@DisplayName("램프업이 1초면 처음부터 최대 속도다")
	void rampUpOfOneSecondStartsAtFullRate() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 1, clock, sleeper);

		limiter.acquire(50);
		assertThat(elapsed()).isEqualTo(Duration.ofMillis(500));
		limiter.acquire(150);
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(2));
	}

	@Test
	@DisplayName("쉬는 동안 허용량은 쌓이지 않는다: 오래 쉰 뒤에도 바로 한꺼번에 나가지 않는다")
	void doesNotAccumulateAllowanceWhileIdle() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 1, clock, sleeper);
		clock.advance(Duration.ofSeconds(30));

		limiter.acquire(100);

		assertThat(sleeps).containsExactly(Duration.ofSeconds(1));
	}

	@Test
	@DisplayName("pauseFor 동안 acquire가 기다리고, 멈춘 뒤 예약은 멈춤이 끝난 시각부터 시작한다")
	void acquireWaitsWhilePaused() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 1, clock, sleeper);

		limiter.pauseFor(Duration.ofSeconds(5));
		limiter.acquire(100);

		// 5초 멈춤 + 100개(100/s) 1초. 멈춘 동안의 허용량 500개는 쓰지 않는다.
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(6));
		assertThat(sleeps).containsExactly(Duration.ofSeconds(6));
	}

	@Test
	@DisplayName("늦게 끝나는 pause가 이긴다: 10초 멈춤 뒤 3초 멈춤을 걸어도 10초까지 기다린다")
	void laterPauseWins() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 1, clock, sleeper);

		limiter.pauseFor(Duration.ofSeconds(10));
		clock.advance(Duration.ofSeconds(1));
		limiter.pauseFor(Duration.ofSeconds(3));
		limiter.acquire(1);

		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(10).plusMillis(10));
	}

	@Test
	@DisplayName("늦게 끝나는 pause가 이긴다: 3초 멈춤 뒤 더 늦게 끝나는 10초 멈춤을 걸면 10초까지 기다린다")
	void laterPauseExtendsEarlierPause() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 1, clock, sleeper);

		limiter.pauseFor(Duration.ofSeconds(3));
		limiter.pauseFor(Duration.ofSeconds(10));
		limiter.acquire(1);

		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(10).plusMillis(10));
	}

	@Test
	@DisplayName("예약하고 기다리는 동안 다른 쪽이 pause를 걸면, 돌아가기 전에 멈춤이 끝날 때까지 더 기다린다")
	void reservedAcquireAlsoWaitsForPauseSetWhileSleeping() throws InterruptedException {
		List<Duration> recorded = new ArrayList<>();
		PushRateLimiter[] holder = new PushRateLimiter[1];
		PushRateLimiter.Sleeper pausingSleeper = duration -> {
			recorded.add(duration);
			if (recorded.size() == 1) {
				// 첫 대기(0.5초) 도중 다른 작업이 429를 받아 지금부터 4초 멈춤을 건 상황
				holder[0].pauseFor(Duration.ofSeconds(4));
			}
			clock.advance(duration);
		};
		holder[0] = new PushRateLimiter(100, 1, clock, pausingSleeper);

		holder[0].acquire(50);

		assertThat(recorded).containsExactly(Duration.ofMillis(500), Duration.ofMillis(3500));
		assertThat(elapsed()).isEqualTo(Duration.ofSeconds(4));
	}

	@Test
	@DisplayName("0개 이하를 요청하면 기다리지 않는다")
	void doesNotWaitForNonPositiveTokens() throws InterruptedException {
		PushRateLimiter limiter = new PushRateLimiter(100, 10, clock, sleeper);

		limiter.acquire(0);
		limiter.acquire(-1);

		assertThat(sleeps).isEmpty();
	}

	@Test
	@DisplayName("기다리는 중 인터럽트되면 InterruptedException을 그대로 던진다")
	void propagatesInterruptedException() {
		InterruptedException interrupted = new InterruptedException("stop");
		PushRateLimiter limiter = new PushRateLimiter(100, 10, clock, duration -> {
			throw interrupted;
		});

		assertThatThrownBy(() -> limiter.acquire(10)).isSameAs(interrupted);
	}

	private Duration elapsed() {
		return Duration.between(START, clock.instant());
	}

	private static double seconds(Duration duration) {
		return duration.toNanos() / 1_000_000_000d;
	}

	/** 계약의 속도 식 rate × max(1, e)/rampUp(e < rampUp), 그 뒤 rate를 0부터 e까지 적분한 값. */
	private static double allowance(double rate, double rampUp, double e) {
		if (e <= 1) {
			return rate / rampUp * e;
		}
		if (e <= rampUp) {
			return rate / rampUp + rate * (e * e - 1) / (2 * rampUp);
		}
		return allowance(rate, rampUp, rampUp) + rate * (e - rampUp);
	}

	private static final class FakeClock extends Clock {

		private Instant now;

		private FakeClock(Instant now) {
			this.now = now;
		}

		void advance(Duration duration) {
			now = now.plus(duration);
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}
}
