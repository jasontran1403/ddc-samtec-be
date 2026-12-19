package com.ddc.reconcile.masterdata;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.extract.ProcessingQueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * Master data (bang tra cuu HS/mo ta theo Part) o cap flow (Nhap-khau / Xuat-khau).
 * - /count            : so dong hien co (tong + tung luong)
 * - /reimport         : nap lai tu cac file bang tinh dang nam o flow root (lay het sheet)
 * - /preview + /import: NAP LAI co chon sheet (nut "Đẩy lại master data" tren UI).
 *   Nhap va Xuat la 2 kho RIENG.
 */
@RestController
@RequestMapping("/api/masterdata")
@RequiredArgsConstructor
public class MasterDataController {

    private final ProcessingQueueService queue;
    private final MasterDataService masterData;
    private final MasterUploadService masterUpload;

    /** So dong master data hien co cua user (tong + tung luong). */
    @GetMapping("/count")
    public ApiResponse<Map<String, Object>> count() {
        Long uid = AuthUtil.currentUserId();
        return ApiResponse.ok(Map.of(
                "count", masterData.count(uid),
                "import", masterData.count(uid, FlowType.IMPORT),
                "export", masterData.count(uid, FlowType.EXPORT)));
    }

    /** Nap lai master data tu cac file dang nam o flow root (xoa cu, lay het sheet). */
    @PostMapping("/reimport")
    public ApiResponse<Map<String, Object>> reimport() {
        String detail = queue.reimportMasterData();
        long n = masterData.count(AuthUtil.currentUserId());
        return ApiResponse.ok(Map.of("count", n, "detail", detail), detail);
    }

    /** B1: upload file master (xlsx/xlsb/xls/xlsm/csv) -> tra ve danh sach sheet de user chon. */
    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> preview(@RequestParam("flow") FlowType flow,
                                                    @RequestPart("files") MultipartFile[] files) {
        return ApiResponse.ok(masterUpload.preview(flow, files));
    }

    /** B2: chot nap — xoa master cu cua luong + nap tu cac sheet da chon (dong sau de dong truoc). */
    @PostMapping("/import")
    public ApiResponse<Map<String, Object>> importMaster(@RequestBody MasterImportRequest req) {
        Map<String, Object> res = masterUpload.importMaster(req.getPreviewId(), req.getSelections());
        return ApiResponse.ok(res, "Đã nạp lại master data (" + res.get("rows") + " dòng)");
    }

    /** Huy phien preview (xoa file tam). */
    @PostMapping("/preview/{previewId}/abort")
    public ApiResponse<Void> abortPreview(@PathVariable String previewId) {
        masterUpload.abort(previewId);
        return ApiResponse.ok(null);
    }

    @lombok.Data
    public static class MasterImportRequest {
        private String previewId;
        /** fileName -> danh sach sheet duoc chon; bo trong/khong co key = "lay het" sheet cua file do. */
        private Map<String, List<String>> selections;
    }
}

