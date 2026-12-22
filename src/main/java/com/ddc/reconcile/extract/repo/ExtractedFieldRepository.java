package com.ddc.reconcile.extract.repo;

import com.ddc.reconcile.extract.entity.ExtractedFieldEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface ExtractedFieldRepository extends JpaRepository<ExtractedFieldEntity, Long> {
    List<ExtractedFieldEntity> findByDocumentId(Long documentId);
    List<ExtractedFieldEntity> findByDocumentIdIn(java.util.Collection<Long> documentIds);

    @Transactional
    void deleteByDocumentId(Long documentId);
}
