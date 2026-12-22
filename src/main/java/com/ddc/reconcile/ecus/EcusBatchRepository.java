package com.ddc.reconcile.ecus;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EcusBatchRepository extends JpaRepository<EcusBatchEntity, Long> {

    Optional<EcusBatchEntity> findByAnthropicBatchId(String anthropicBatchId);

    /** Lấy các batch chưa xử lý xong để scheduler poll */
    List<EcusBatchEntity> findByStatusIn(List<String> statuses);
}
