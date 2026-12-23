// 단계별 RPS 계획: ramping-arrival-rate 단계, 요청의 stage 태그, 단계 구간 시각 (#250에서 read-api-baseline.js의 ramp 코드를 옮김)
//
// 첫 단계는 rates[0]로 stageSeconds 유지, 그 뒤 단계마다 transitionSeconds 선형 전환 + stageSeconds 유지.
// stage 태그: 유지 구간은 <prefix><rate 3자리>(예: r025, p001), 전환 구간은 transition.
import exec from 'k6/execution';

export function createStagePlan({ rates, stageSeconds, transitionSeconds, prefix }) {
	function label(rate) {
		return `${prefix}${String(rate).padStart(3, '0')}`;
	}

	// 시나리오 시작 기준 경과 초로 단계 태그를 정한다.
	// 0~STAGE: 첫 단계, 이후 (TRANSITION + STAGE) 주기로 전환 구간과 유지 구간이 번갈아 온다.
	// 지금 실행 중인 시나리오(exec.scenario)의 시작 시각 기준이다. 같은 계획을 쓰는 시나리오는 시작 시각을 같게 둔다.
	function current() {
		const elapsed = (Date.now() - exec.scenario.startTime) / 1000;
		if (elapsed < stageSeconds) {
			return label(rates[0]);
		}
		const period = transitionSeconds + stageSeconds;
		const k = elapsed - stageSeconds;
		const i = Math.floor(k / period);
		if (i + 1 >= rates.length) {
			return label(rates[rates.length - 1]); // gracefulStop 구간
		}
		return k - (i * period) < transitionSeconds ? 'transition' : label(rates[i + 1]);
	}

	// [{ stage, fromSeconds, toSeconds, rate }] (전환 구간 포함)
	function schedule() {
		const out = [];
		let t = 0;
		rates.forEach((rate, i) => {
			if (i > 0) {
				out.push({ stage: 'transition', fromSeconds: t, toSeconds: t + transitionSeconds, rate: `${rates[i - 1]}->${rate}` });
				t += transitionSeconds;
			}
			out.push({ stage: label(rate), fromSeconds: t, toSeconds: t + stageSeconds, rate });
			t += stageSeconds;
		});
		return out;
	}

	// ramping-arrival-rate의 stages (startRate는 rates[0])
	function executorStages() {
		const stages = [{ target: rates[0], duration: `${stageSeconds}s` }];
		for (const rate of rates.slice(1)) {
			stages.push({ target: rate, duration: `${transitionSeconds}s` });
			stages.push({ target: rate, duration: `${stageSeconds}s` });
		}
		return stages;
	}

	// 단계 구간의 절대 시각 CSV. 시작 기준은 setup() 끝 시각(시나리오 시작과 거의 같다).
	// scripts/run-measure.sh가 이 파일로 Hikari CSV를 단계별로 나눠 최대값을 낸다.
	function scheduleCsv(startedAtMs) {
		const lines = ['stage,rate,from_epoch_ms,to_epoch_ms'];
		for (const s of schedule()) {
			lines.push(`${s.stage},${s.rate},${startedAtMs + (s.fromSeconds * 1000)},${startedAtMs + (s.toSeconds * 1000)}`);
		}
		return `${lines.join('\n')}\n`;
	}

	const totalSeconds = (rates.length * stageSeconds) + ((rates.length - 1) * transitionSeconds);

	return { rates, label, labels: () => rates.map(label), current, schedule, executorStages, scheduleCsv, totalSeconds };
}
