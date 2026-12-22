package com.ddc.reconcile.ecus;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * 1 batch job = nhóm invoice gửi chung lên Anthropic Message Batches API.
 * Mỗi batch chứa nhiều invoice (1 request / invoice).
 */
@Entity
@Table(name = "ecus_batch", indexes = {
        @Index(name = "idx_ecus_batch_status", columnList = "status"),
        @Index(name = "idx_ecus_batch_anthropic", columnList = "anthropicBatchId"),
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EcusBatchEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Anthropic batch id (msgbatch_xxx) */
    @Column(length = 100)
    private String anthropicBatchId;

    /**
     * created        - record đã tạo, chưa submit
     * submitted      - đã submit lên Anthropic, đang chờ
     * in_progress    - Anthropic báo đang xử lý
     * ended          - Anthropic báo xong (có cả fail + ok, cần parse results)
     * processed      - đã download results & phân phối về từng invoice
     * failed         - submit hoặc poll fail
     */
    @Column(nullable = false, length = 20)
    private String status;

    @Column(nullable = false)
    private Integer invoiceCount;

    @Column
    private Integer succeededCount;

    @Column
    private Integer erroredCount;

    @Column(length = 500)
    private String resultsUrl;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    @Column(nullable = false)
    private Long ownerId;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private Instant submittedAt;
    private Instant endedAt;

    @PrePersist
    void onCreate() {
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
