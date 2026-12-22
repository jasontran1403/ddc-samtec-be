package com.ddc.reconcile.extract.repo;

import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ExtractedDocumentRepository extends JpaRepository<ExtractedDocumentEntity, Long> {
    Optional<ExtractedDocumentEntity> findByRelativePath(String relativePath);
    List<ExtractedDocumentEntity> findByFolderId(Long folderId);
    List<ExtractedDocumentEntity> findByFolderIdIn(java.util.Collection<Long> folderIds);
    long countByOwnerIdAndStatus(Long ownerId, String status);
}
