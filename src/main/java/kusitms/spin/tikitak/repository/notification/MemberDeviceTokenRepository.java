package kusitms.spin.tikitak.repository.notification;

import kusitms.spin.tikitak.domain.notification.entity.MemberDeviceToken;
import kusitms.spin.tikitak.repository.notification.projection.DeviceTokenRow;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface MemberDeviceTokenRepository extends JpaRepository<MemberDeviceToken, Long> {

	Optional<MemberDeviceToken> findByFcmToken(String fcmToken);

	List<MemberDeviceToken> findAllByMemberId(Long memberId);

	@Query("""
			select t.id as id, t.member.id as memberId, t.fcmToken as fcmToken
			from MemberDeviceToken t
			where t.member.id in :memberIds
			order by t.id
			""")
	List<DeviceTokenRow> findTokenRowsByMemberIds(@Param("memberIds") Collection<Long> memberIds);

	void deleteAllByMemberId(Long memberId);

	void deleteByFcmTokenAndMemberId(String fcmToken, Long memberId);
}
