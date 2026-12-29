package com.ddc.reconcile.ecus;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface EcusInvoiceRepository extends JpaRepository<EcusInvoiceEntity, Long> {

    /**
     * HANDOFF v5 (Phase #8 fix): CHỈ cập nhật cột ocr_json — KHÔNG đụng status/field khác.
     * OCR chạy nền ~2-3 phút; nếu save() cả entity (đã fetch lúc status=processing) sẽ GHI ĐÈ
     * ngược status "ready" mà handleResultLine vừa set xong → invoice NK kẹt ở "đang xử lý".
     * Update targeted tránh hẳn race này.
     */
    @Modifying
    @Transactional
    @Query("update EcusInvoiceEntity e set e.ocrJson = :json, e.updatedAt = CURRENT_TIMESTAMP where e.id = :id")
    int updateOcrJson(@Param("id") Long id, @Param("json") String json);

    Optional<EcusInvoiceEntity> findByInvoiceNo(String invoiceNo);
    List<EcusInvoiceEntity> findByFlowOrderByCreatedAtDesc(String flow);
    List<EcusInvoiceEntity> findByStatus(String status);
    List<EcusInvoiceEntity> findByBatchId(Long batchId);
    Optional<EcusInvoiceEntity> findByBatchCustomId(String batchCustomId);

    // Patch 37.63: scoped-by-owner queries (USER role fetch state khi login)
    // Patch 37.63.31: ASC để USER UI hiển thị cùng thứ tự với WORKER (older first).
    List<EcusInvoiceEntity> findByOwnerIdOrderByCreatedAtAsc(Long ownerId);
    long countByOwnerIdAndStatusIn(Long ownerId, List<String> statuses);
    List<EcusInvoiceEntity> findByBatchIdAndOwnerId(Long batchId, Long ownerId);

    // Patch 37.63.14: xóa batch theo invoice_no (match giữa local tool + backend).
    List<EcusInvoiceEntity> findByInvoiceNoInAndOwnerId(Collection<String> invoiceNos, Long ownerId);

    // Patch 37.63.18: WORKER trigger submit — tìm invoice theo invoice_no bất kể owner.
    List<EcusInvoiceEntity> findByInvoiceNoIn(Collection<String> invoiceNos);
}
