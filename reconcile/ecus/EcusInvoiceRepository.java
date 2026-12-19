package com.ddc.reconcile.ecus;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface EcusInvoiceRepository extends JpaRepository<EcusInvoiceEntity, Long> {
    Optional<EcusInvoiceEntity> findByInvoiceNo(String invoiceNo);
    List<EcusInvoiceEntity> findByFlowOrderByCreatedAtDesc(String flow);
    List<EcusInvoiceEntity> findByStatus(String status);
    List<EcusInvoiceEntity> findByBatchId(Long batchId);
    Optional<EcusInvoiceEntity> findByBatchCustomId(String batchCustomId);
}
