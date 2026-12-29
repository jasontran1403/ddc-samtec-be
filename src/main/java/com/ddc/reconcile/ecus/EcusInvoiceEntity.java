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

    /**
     * HANDOFF v5 (Phase #5): kết quả PaddleOCR cho chứng từ SCAN (AWB) — text + tọa độ
     * chuẩn hoá 0..1. Dạng: {"AWB":{"width":..,"height":..,"words":[{"text","box_norm","cy"}...]}}.
     * Reconcile dựng OcrWordIndex từ đây để fuzzy-match giá trị AI → bbox highlight.
     * NULL khi chưa chạy/không có AWB.
     */
    @Column(columnDefinition = "TEXT")
    private String ocrJson;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    @Column(nullable = false)
    private Long ownerId;

    // ===== Batch tracking =====
    @Column
    private Long batchId;

    @Column(length = 50)
    private String batchCustomId;

    /**
     * HANDOFF v5: version của DATA invoice — tăng mỗi lần user GHI ĐÈ (upload lại
     * cùng folder lên invoice đã có data / đã/đang xử lý AI). batchCustomId được
     * nhúng version này ("inv-{id}-v{dataVersion}") nên kết quả batch AI của lần
     * upload CŨ (nếu còn in-flight) trả về với custom_id version cũ sẽ KHÔNG còn
     * match entity (đã mang version mới) → bị DISCARD, không đạp lên data mới.
     */
    @Column(nullable = false)
    @Builder.Default
    private Integer dataVersion = 1;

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

    /**
     * Patch 37.63.31: Số tờ khai do ECUS5 sinh ra sau khi WORKER tạo tờ khai xong.
     * Null khi chưa có (status != done, hoặc done nhưng không đọc được STT).
     */
    @Column(length = 50)
    private String soToKhai;

    // ────── HANDOFF v5 (M4 — B-M4-1): khóa invoice khi tạo tờ khai ──────
    /**
     * TRUE khi USER đã bấm "Tạo tờ khai" và invoice đang nằm trong queue WORKER
     * (hoặc đang chạy ECUS). Dùng để KHÓA tick/untick ở UI USER + tránh gửi lại.
     * Rollback về false khi Ngưng hoặc tạo xong.
     * (Trạng thái "chờ làm/đang làm/xong/lỗi" dùng lại cột `status`: ready/ecus_processing/done/error.)
     */
    @Column(nullable = false, columnDefinition = "BOOLEAN DEFAULT FALSE")
    @Builder.Default
    private boolean lockedForProcessing = false;

    /** Worker (user id) đang/đã nhận xử lý invoice này. NULL khi chưa ai nhận. */
    @Column
    private Long claimedByWorkerId;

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
