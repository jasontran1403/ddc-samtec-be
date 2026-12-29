package com.ddc.reconcile.masterdata;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * HANDOFF v5 (M1 — B-M1-3): Lookup master_data GLOBAL theo `type` cho luong build xlsx.
 *   - NK: key = part_raw   (idx_md_nk: type,part_raw)
 *   - XK: key = description_of_goods (idx_md_xk: type,description_of_goods)
 * Trung key → lay record created_at MOI NHAT (repo tra OrderByCreatedAtDesc → putIfAbsent).
 *
 * Dung boi:
 *   - MasterDataApiController.lookupBatch (REST, cho tool/debug).
 *   - M3 EcusXlsxBuildService (build HANG NHAP/XUAT.xlsx).
 */
@Service
@RequiredArgsConstructor
public class MasterLookupService {

    private final MasterDataRepository repo;

    /** Gia tri master tra ve cho 1 key (cac cot dung de dien xlsx). */
    public record MasterHit(
            String partRaw,
            String hsCode,
            String declareToCustoms,
            String unit,
            String descriptionOfGoods
    ) {
        static MasterHit of(MasterDataEntity e) {
            return new MasterHit(
                    e.getPartRaw(), e.getHsCode(), e.getDeclareToCustoms(),
                    e.getUnit() == null ? "PCE" : e.getUnit(),
                    e.getDescriptionOfGoods());
        }
    }

    /** NK: map part_raw → record moi nhat. */
    public Map<String, MasterHit> lookupNhap(Collection<String> partRaws) {
        List<String> keys = clean(partRaws);
        Map<String, MasterHit> out = new LinkedHashMap<>();
        if (keys.isEmpty()) return out;
        for (MasterDataEntity e : repo.findByTypeAndPartRawInOrderByCreatedAtDesc(
                MasterDataUploadService.TYPE_NHAP, keys)) {
            if (e.getPartRaw() != null) out.putIfAbsent(e.getPartRaw(), MasterHit.of(e)); // dau tien = moi nhat
        }
        return out;
    }

    /** XK: map description_of_goods → record moi nhat (part_raw lay tu record canonical). */
    public Map<String, MasterHit> lookupXuat(Collection<String> descriptions) {
        List<String> keys = clean(descriptions);
        Map<String, MasterHit> out = new LinkedHashMap<>();
        if (keys.isEmpty()) return out;
        for (MasterDataEntity e : repo.findByTypeAndDescriptionOfGoodsInOrderByCreatedAtDesc(
                MasterDataUploadService.TYPE_XUAT, keys)) {
            if (e.getDescriptionOfGoods() != null)
                out.putIfAbsent(e.getDescriptionOfGoods(), MasterHit.of(e));
        }
        return out;
    }

    private static List<String> clean(Collection<String> in) {
        if (in == null) return List.of();
        LinkedHashSet<String> s = new LinkedHashSet<>();
        for (String k : in) if (k != null && !k.isBlank()) s.add(k.trim());
        return new ArrayList<>(s);
    }
}
