package com.ddc.reconcile.declaration.repo;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface StoredFileRepository extends JpaRepository<StoredFileEntity, Long> {

    Optional<StoredFileEntity> findByRelativePath(String relativePath);

    boolean existsByRelativePath(String relativePath);

    List<StoredFileEntity> findByFolderIdOrderByFileNameAsc(Long folderId);

    List<StoredFileEntity> findByFolderIdIn(java.util.Collection<Long> folderIds);

    // Tim file theo ten (trong 1 luong) cho o tim kiem cay thu muc
    List<StoredFileEntity> findByFlowAndFileNameContainingIgnoreCaseOrderByFileNameAsc(FlowType flow, String keyword);

    // --- theo owner (co lap du lieu) ---
    List<StoredFileEntity> findByFlowAndOwnerIdAndFileNameContainingIgnoreCaseOrderByFileNameAsc(
            FlowType flow, Long ownerId, String keyword);

    List<StoredFileEntity> findByOwnerId(Long ownerId);

    long countByOwnerId(Long ownerId);

    // Bang to khai: tim theo flow + docType = DECLARATION, co the loc theo ten
    List<StoredFileEntity> findByFlowAndDocTypeAndFileNameContainingIgnoreCaseOrderByFileNameAsc(
            FlowType flow, DocType docType, String keyword);

    List<StoredFileEntity> findByFlowAndDocTypeOrderByFileNameAsc(FlowType flow, DocType docType);
}
