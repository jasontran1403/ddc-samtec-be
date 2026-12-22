package com.ddc.reconcile.folder.repo;

import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FolderRepository extends JpaRepository<FolderEntity, Long> {

    Optional<FolderEntity> findByRelativePath(String relativePath);

    List<FolderEntity> findByParentIdOrderByNameAsc(Long parentId);

    List<FolderEntity> findByFlowAndLevelOrderByNameAsc(FlowType flow, FolderLevel level);

    List<FolderEntity> findByFlowOrderByRelativePathAsc(FlowType flow);

    boolean existsByRelativePath(String relativePath);

    // --- theo owner (co lap du lieu) ---
    List<FolderEntity> findByFlowAndOwnerIdOrderByRelativePathAsc(FlowType flow, Long ownerId);

    List<FolderEntity> findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType flow, FolderLevel level, Long ownerId);

    List<FolderEntity> findByOwnerId(Long ownerId);

    long countByFlowAndLevelAndOwnerId(FlowType flow, FolderLevel level, Long ownerId);
}
