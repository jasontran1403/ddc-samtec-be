package com.ddc.reconcile.notification;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface UserNotificationRepository extends JpaRepository<UserNotification, Long> {

    /** User mới login → lấy các notification chưa đọc, mới nhất trước. */
    List<UserNotification> findByUserIdAndReadAtIsNullOrderByCreatedAtDesc(Long userId);

    /** Lấy TẤT CẢ (đã đọc + chưa đọc) — dùng cho Settings/History view sau này. */
    List<UserNotification> findByUserIdOrderByCreatedAtDesc(Long userId);

    long countByUserIdAndReadAtIsNull(Long userId);

    @Modifying
    @Query("UPDATE UserNotification n SET n.readAt = :ts WHERE n.userId = :uid AND n.readAt IS NULL")
    int markAllAsRead(@Param("uid") Long userId, @Param("ts") Instant ts);

    @Modifying
    @Query("UPDATE UserNotification n SET n.readAt = :ts WHERE n.id = :id AND n.userId = :uid AND n.readAt IS NULL")
    int markOneAsRead(@Param("id") Long id, @Param("uid") Long userId, @Param("ts") Instant ts);
}
