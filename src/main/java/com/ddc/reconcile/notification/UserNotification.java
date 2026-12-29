package com.ddc.reconcile.notification;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Patch 37.63: Notification lưu DB cho user khi offline.
 *
 * Mỗi khi WORKER xử lý xong 1 lượt batch cho invoice của user X → service tạo 1 record
 * ở đây. Lần sau user X mở tool / đăng nhập → tool gọi GET /api/user/notifications
 * lấy các record read_at=null → show popup.
 *
 * Nếu user đang online + WS connected khi event xảy ra → vẫn tạo notification (để
 * user mở lần sau vẫn thấy), nhưng FE/tool có thể ignore hoặc auto-mark-read sau khi
 * popup hiển thị xong.
 */
@Entity
@Table(name = "user_notifications", indexes = {
        @Index(name = "idx_un_user_unread", columnList = "userId, readAt"),
        @Index(name = "idx_un_created", columnList = "createdAt"),
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserNotification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    /**
     * Loại notification — để UI biết render icon/màu nào:
     *  - "batch_done"        : batch AI đã xong (có thể có success + error mix)
     *  - "ecus_done"         : ECUS automation đã xong
     *  - "batch_warning"     : batch có invoice WARNING (vd số vận đơn mismatch)
     *  - "batch_error"       : batch fail toàn bộ
     *  - "info"              : thông báo general
     */
    @Column(nullable = false, length = 32)
    private String type;

    /** Tiêu đề ngắn (vd "Đã xử lý xong 4 invoice"). */
    @Column(nullable = false, length = 200)
    private String title;

    /** Mô tả dài hơn (vd "3 thành công, 1 lỗi: XYZ..."). */
    @Column(columnDefinition = "TEXT")
    private String body;

    /**
     * Payload JSON tùy chọn, UI dùng để render chi tiết:
     *   {"batch_id":123,"invoice_ids":[1,2,3,4],"succeeded":3,"errored":1,"errors":[...]}
     */
    @Column(columnDefinition = "TEXT")
    private String payloadJson;

    @Column(nullable = false)
    private Instant createdAt;

    /** NULL = chưa đọc. Set khi user mark-read. */
    private Instant readAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
