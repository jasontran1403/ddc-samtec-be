package com.ddc.reconcile.masterdata;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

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

    // ═══════════ HANDOFF v5 (M1): luong build xlsx moi — GLOBAL theo `type` ═══════════
    // KHONG scope owner_id (master_data dung chung toan he thong). Trung -> service lay
    // record created_at moi nhat.

    /** NK: upsert key = (type='nhap', part_raw). Record moi nhat truoc. */
    Optional<MasterDataEntity> findFirstByTypeAndPartRawOrderByCreatedAtDesc(String type, String partRaw);

    /** XK: upsert key = (type='xuat', description_of_goods). Record moi nhat truoc. */
    Optional<MasterDataEntity> findFirstByTypeAndDescriptionOfGoodsOrderByCreatedAtDesc(
            String type, String descriptionOfGoods);

    /** NK batch lookup (build xlsx): tra HET record khop → service dedup giu moi nhat. */
    List<MasterDataEntity> findByTypeAndPartRawInOrderByCreatedAtDesc(
            String type, Collection<String> partRaws);

    /** XK batch lookup (build xlsx): tra HET record khop → service dedup giu moi nhat. */
    List<MasterDataEntity> findByTypeAndDescriptionOfGoodsInOrderByCreatedAtDesc(
            String type, Collection<String> descriptions);

    long countByType(String type);
}
