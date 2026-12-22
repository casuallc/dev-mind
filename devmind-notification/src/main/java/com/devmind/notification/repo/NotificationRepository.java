package com.devmind.notification.repo;

import com.devmind.notification.model.NotificationEntity;
import com.devmind.notification.model.NotificationLevel;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface NotificationRepository extends JpaRepository<NotificationEntity, Long> {

    /** 可见性条件（CAP-62 FR-04）：广播（recipient 空）或定向本人。 */
    String VISIBLE_TO_USER = "(n.recipient is null or n.recipient = :user)";

    @Query("select n from NotificationEntity n where " + VISIBLE_TO_USER + " order by n.createdAt desc")
    List<NotificationEntity> listVisible(@Param("user") String user);

    @Query("select n from NotificationEntity n where n.readAt is null and " + VISIBLE_TO_USER
            + " order by n.createdAt desc")
    List<NotificationEntity> listUnreadVisible(@Param("user") String user);

    @Query("select n from NotificationEntity n where n.level = :level and " + VISIBLE_TO_USER
            + " order by n.createdAt desc")
    List<NotificationEntity> listVisibleByLevel(@Param("level") NotificationLevel level, @Param("user") String user);

    @Query("select n from NotificationEntity n where n.level = :level and n.readAt is null and " + VISIBLE_TO_USER
            + " order by n.createdAt desc")
    List<NotificationEntity> listUnreadVisibleByLevel(@Param("level") NotificationLevel level,
                                                      @Param("user") String user);

    @Query("select count(n) from NotificationEntity n where n.readAt is null and " + VISIBLE_TO_USER)
    long countUnreadVisible(@Param("user") String user);

    /** WS 快照专用：无会话身份，只推广播未读（定向通知走 REST 列表，防串号泄漏）。 */
    List<NotificationEntity> findByReadAtIsNullAndRecipientIsNullOrderByCreatedAtDesc();

    /** 去重：同事件类型 + 同实体 + 同接收人，指定时间窗内是否已存在（FR-05）。 */
    @Query("select count(n) from NotificationEntity n where n.eventType = :eventType and n.entityId = :entityId"
            + " and n.createdAt > :after"
            + " and ((n.recipient is null and cast(:recipient as string) is null) or n.recipient = :recipient)")
    long countDuplicates(@Param("eventType") String eventType, @Param("entityId") String entityId,
                         @Param("after") Instant after, @Param("recipient") String recipient);
}
