package com.ddc.reconcile.masterdata;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface MasterDataRepository extends JpaRepository<MasterDataEntity, Long> {

    List<MasterDataEntity> findByOwnerId(Long ownerId);

    long countByOwnerId(Long ownerId);

    @Transactional
    void deleteByOwnerId(Long ownerId);

    // ---- per-flow (IMPORT / EXPORT la 2 kho RIENG) ----
    List<MasterDataEntity> findByOwnerIdAndFlow(Long ownerId, String flow);

    long countByOwnerIdAndFlow(Long ownerId, String flow);

    @Transactional
    void deleteByOwnerIdAndFlow(Long ownerId, String flow);
}

