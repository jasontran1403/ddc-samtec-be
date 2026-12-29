package com.ddc.reconcile.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Patch 37.63: Service quản lý notification cho user.
 *
 * Được gọi từ:
 *  - EcusBatchRunner khi batch done → createBatchDone(userId, batchId, ...)
 *  - EcusBatchRunner khi batch có warning → createBatchWarning(...)
 *  - UserNotificationController khi user call GET/mark-read
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserNotificationService {

    private final UserNotificationRepository repo;
    private final ObjectMapper om = new ObjectMapper();

    /** Tạo notification tổng kết batch AI done cho 1 user. */
    @Transactional
    public UserNotification createBatchDone(Long userId, Long batchId,
                                            int succeeded, int errored, int warning,
                                            List<Long> invoiceIds) {
        String title;
        String body;
        String type;
        int total = succeeded + errored + warning;
        if (errored == 0 && warning == 0) {
            type = "batch_done";
            // Patch 37.63.16: Nói rõ MỚI xong AI, chờ WORKER tạo tờ khai.
            title = "✅ AI đã trích xuất " + total + " hồ sơ";
            body = "Dữ liệu sẵn sàng. Chờ WORKER tạo tờ khai trên ECUS.";
        } else if (errored > 0 && succeeded == 0) {
            type = "batch_error";
            title = "❌ Xử lý thất bại " + errored + " hồ sơ";
            body = "Vui lòng xem chi tiết lỗi trong ứng dụng.";
        } else {
            type = "batch_warning";
            title = "⚠ AI xong " + succeeded + "/" + total + " (có " +
                    errored + " lỗi, " + warning + " cảnh báo)";
            body = "Có hồ sơ cần kiểm tra lại trước khi WORKER tạo tờ khai.";
        }
        String payload = toJson(Map.of(
                "batch_id", batchId,
                "invoice_ids", invoiceIds == null ? List.of() : invoiceIds,
                "succeeded", succeeded,
                "errored", errored,
                "warning", warning
        ));
        return save(userId, type, title, body, payload);
    }

    /** Tạo notification tổng kết ECUS automation xong cho 1 user. */
    @Transactional
    public UserNotification createEcusDone(Long userId, int succeeded, int errored,
                                           List<String> ecusNumbers) {
        int total = succeeded + errored;
        String title;
        String type;
        if (errored == 0) {
            title = "✅ Đã tạo tờ khai: " + succeeded + " tờ";
            type = "ecus_done";
        } else {
            title = "⚠ Tạo tờ khai: " + succeeded + "/" + total + " (lỗi " + errored + ")";
            type = "batch_warning";
        }
        String body = "Tờ khai đã cấp: " +
                (ecusNumbers == null || ecusNumbers.isEmpty() ? "(không có)"
                        : String.join(", ", ecusNumbers));
        String payload = toJson(Map.of(
                "succeeded", succeeded,
                "errored", errored,
                "to_khai_numbers", ecusNumbers == null ? List.of() : ecusNumbers
        ));
        return save(userId, type, title, body, payload);
    }

    /** Low-level create (expose để controller hoặc service khác gọi). */
    @Transactional
    public UserNotification save(Long userId, String type, String title, String body, String payloadJson) {
        UserNotification n = UserNotification.builder()
                .userId(userId)
                .type(type)
                .title(title)
                .body(body)
                .payloadJson(payloadJson)
                .createdAt(Instant.now())
                .build();
        repo.save(n);
        log.info("Notification created: user={} type={} title={}", userId, type, title);
        return n;
    }

    public List<UserNotification> listUnread(Long userId) {
        return repo.findByUserIdAndReadAtIsNullOrderByCreatedAtDesc(userId);
    }

    public List<UserNotification> listAll(Long userId) {
        return repo.findByUserIdOrderByCreatedAtDesc(userId);
    }

    public long countUnread(Long userId) {
        return repo.countByUserIdAndReadAtIsNull(userId);
    }

    @Transactional
    public int markAllRead(Long userId) {
        return repo.markAllAsRead(userId, Instant.now());
    }

    @Transactional
    public int markOneRead(Long id, Long userId) {
        return repo.markOneAsRead(id, userId, Instant.now());
    }

    private String toJson(Object obj) {
        try { return om.writeValueAsString(obj); }
        catch (Exception e) { return "{}"; }
    }
}