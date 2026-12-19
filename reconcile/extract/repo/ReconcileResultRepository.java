package com.ddc.reconcile.extract.repo;

import com.ddc.reconcile.extract.entity.ReconcileResultEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface ReconcileResultRepository extends JpaRepository<ReconcileResultEntity, Long> {
    List<ReconcileResultEntity> findByFolderId(Long folderId);

    List<ReconcileResultEntity> findByFolderIdIn(Collection<Long> folderIds);

    @Transactional
    void deleteByFolderId(Long folderId);
}
