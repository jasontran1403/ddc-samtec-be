package com.ddc.reconcile.masterdata;

import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

/**
 * HANDOFF v5 (M1): endpoints MOI cho luong master_data build-xlsx.
 * Path "/api/master_data" (gach duoi) — TACH biet voi controller cu "/api/masterdata"
 * (luong Doi chieu, giu nguyen khong dong).
 *
 *   POST /api/master_data/upload        multipart(file) + param type=nhap|xuat
 *        → parse layout co dinh + upsert global → { inserted, updated, errors:[...] }
 *   POST /api/master_data/lookup_batch  body { type, keys:[...] }
 *        → { found: { key: {part_raw, hs_code, declare_to_customs, unit, description_of_goods} },
 *            missing: [key...] }
 */
@RestController
@RequestMapping("/api/master_data")
@RequiredArgsConstructor
public class MasterDataApiController {

    private final MasterDataUploadService uploadService;
    private final MasterLookupService lookupService;

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> upload(@RequestParam("type") String type,
                                                   @RequestPart("file") MultipartFile file) {
        Map<String, Object> res = uploadService.upload(type, file);
        String msg = String.format("Đã thêm %s, cập nhật %s, lỗi %s",
                res.get("inserted"), res.get("updated"),
                ((List<?>) res.getOrDefault("errors", List.of())).size());
        return ApiResponse.ok(res, msg);
    }

    @lombok.Data
    public static class LookupBatchRequest {
        /** "nhap" | "xuat" */
        private String type;
        /** NK: danh sach part_raw · XK: danh sach description_of_goods */
        private List<String> keys;
    }

    @PostMapping("/lookup_batch")
    public ApiResponse<Map<String, Object>> lookupBatch(@RequestBody LookupBatchRequest req) {
        if (req == null || req.getType() == null) throw ApiException.badRequest("Thiếu type.");
        List<String> keys = req.getKeys() == null ? List.of() : req.getKeys();
        String t = req.getType().trim().toLowerCase(Locale.ROOT);

        Map<String, MasterLookupService.MasterHit> hits;
        if (t.equals("nhap") || t.equals("import")) {
            hits = lookupService.lookupNhap(keys);
        } else if (t.equals("xuat") || t.equals("export")) {
            hits = lookupService.lookupXuat(keys);
        } else {
            throw ApiException.badRequest("type không hợp lệ (nhap/xuat): " + req.getType());
        }

        Map<String, Object> found = new LinkedHashMap<>();
        for (var e : hits.entrySet()) {
            MasterLookupService.MasterHit h = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("part_raw", h.partRaw());
            m.put("hs_code", h.hsCode());
            m.put("declare_to_customs", h.declareToCustoms());
            m.put("unit", h.unit());
            m.put("description_of_goods", h.descriptionOfGoods());
            found.put(e.getKey(), m);
        }
        List<String> missing = new ArrayList<>();
        for (String k : keys) {
            if (k == null || k.isBlank()) continue;
            if (!found.containsKey(k.trim())) missing.add(k.trim());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", found);
        out.put("missing", missing);
        return ApiResponse.ok(out);
    }
}
