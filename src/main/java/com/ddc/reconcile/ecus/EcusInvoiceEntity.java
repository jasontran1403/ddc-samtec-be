package com.ddc.reconcile.ecus;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Entity lưu 1 invoice trong batch ECUS.
 *
 * Patch 37.32: Thêm 2 cột cho IMPORT:
 *   - ma_loai_hinh: parse từ tên xlsx (E11, B11, G21...) — do Rust gửi.
 *   - extra_files_json: JSON array [{role,path}] các file phụ (AWB, NOTICE)
 *     ngoài pdf_stored_path (= SCI với IMPORT, = file merged với EXPORT).
 * JPA `ddl-auto: update` tự add column nullable.
 */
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
    private String pdfStoredPath;     // MAIN: EXPORT = merged file; IMPORT = SCI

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
    @Column
    private Long batchId;

    @Column(length = 50)
    private String batchCustomId;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private Instant processedAt;

    // ────── Patch 37.32: IMPORT support ──────
    /** Mã loại hình nhập khẩu (E11, B11, G21...). NULL với EXPORT. */
    @Column(length = 10)
    private String maLoaiHinh;

    /**
     * JSON array các file phụ ngoài pdfStoredPath:
     *   [{"role":"AWB","path":"/.../awb.pdf"},{"role":"NOTICE","path":"/.../tbhd.docx"}]
     * NULL với EXPORT (chỉ có 1 file merged = pdfStoredPath).
     * Dùng TEXT vì danh sách ngắn (tối đa 2-3 file).
     */
    @Column(columnDefinition = "TEXT")
    private String extraFilesJson;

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
