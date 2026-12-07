package kusitms.spin.tikitak.domain.notification.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import kusitms.spin.tikitak.domain.notification.enums.NotificationBatchRunStatus;
import kusitms.spin.tikitak.domain.notification.enums.NotificationType;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 알림 배치 1회(type, 실행 날짜)의 진행 기록. 같은 날 중복 발송 방지, 인스턴스 간 실행 선점, 재개 커서를 함께 맡는다.
 * 행은 {@code ON CONFLICT DO NOTHING} native INSERT로만 만들고, 상태는 조건부 UPDATE로만 바꾼다
 * ({@code NotificationBatchRunRepository}). 시각은 앱 Clock 기준이다.
 */
@Entity
@Table(name = "notification_batch_run")
@Getter
@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class NotificationBatchRun {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 50)
	private NotificationType type;

	@Column(nullable = false)
	private LocalDate runDate;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 20)
	private NotificationBatchRunStatus status;

	/** 앞에서부터 연속으로 끝난 청크의 마지막 회원 id. 재개하면 이 다음 회원부터 읽는다. */
	@Column(nullable = false)
	private long lastCompletedMemberId;

	/** 선점으로 이어 보낸 횟수(오래 멈춘 RUNNING, FAILED 모두 센다). */
	@Column(nullable = false)
	private int resumeCount;

	@Column(nullable = false)
	private LocalDateTime startedAt;

	/** 선점·커서 전진·종료 때 갱신한다. 조건부 선점 UPDATE의 비교 값이기도 하다. */
	@Column(nullable = false)
	private LocalDateTime heartbeatAt;

	private LocalDateTime completedAt;
}
