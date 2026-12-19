package com.ddc.reconcile.ecus;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "ecus_invoice", indexes = {
        @Index(name = "idx_ecus_inv_no", columnList = "invoiceNo", unique = true),
        @Index(name = "idx_ecus_status", columnList = "status"),
        @Index(name = "idx_ecus_batch", columnList = "batchId"),
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EcusInvoiceEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 50)
    private String invoiceNo;

    @Column(nullable = false, length = 10)
    private String flow;              // IMPORT | EXPORT

    @Column(length = 10)
    private String carrier;

    @Column(nullable = false, length = 500)
    private String folderName;

    @Column(nullable = false, length = 500)
    private String pdfStoredPath;

    @Column(length = 500)
    private String xlsxStoredPath;

    @Column(nullable = false, length = 20)
    private String status;            // uploaded | queued | processing | done | error

    @Column(columnDefinition = "TEXT")
    private String aiDataJson;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    @Column(nullable = false)
    private Long ownerId;

    // ===== Batch tracking =====

    /** FK → ecus_batch.id (NULL = sync mode / chưa gán batch) */
    @Column
    private Long batchId;

    /**
     * custom_id gửi lên Anthropic Batches API để map response về invoice.
     * Convention: "inv-{entityId}". Set khi submit batch.
     */
    @Column(length = 50)
    private String batchCustomId;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private Instant processedAt;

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
