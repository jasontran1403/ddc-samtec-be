package com.ddc.reconcile.upload;

import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.upload.dto.InitUploadRequest;
import com.ddc.reconcile.upload.dto.InitUploadResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@RestController
@RequestMapping("/api/uploads")
@RequiredArgsConstructor
public class UploadController {

    private final UploadSessionService uploadService;

    /** Khoi tao phien: khai bao danh sach file + dich den. */
    @PostMapping("/init")
    public ApiResponse<InitUploadResponse> init(@Valid @RequestBody InitUploadRequest req) {
        return ApiResponse.ok(uploadService.init(req));
    }

    /** Day 1 chunk cua 1 file. */
    @PostMapping("/{batchId}/files/{uploadId}/chunk")
    public ApiResponse<Map<String, Object>> chunk(@PathVariable String batchId,
                                                  @PathVariable String uploadId,
                                                  @RequestParam int chunkIndex,
                                                  @RequestPart("chunk") MultipartFile chunk) {
        long received = uploadService.appendChunk(batchId, uploadId, chunkIndex, chunk);
        return ApiResponse.ok(Map.of("received", received));
    }

    /** Danh dau 1 file da nhan du byte. */
    @PostMapping("/{batchId}/files/{uploadId}/complete")
    public ApiResponse<Void> completeFile(@PathVariable String batchId,
                                          @PathVariable String uploadId) {
        uploadService.completeFile(batchId, uploadId);
        return ApiResponse.ok(null);
    }

    /** Commit ca lo: di chuyen tat ca file vao Desktop + luu DB (all-or-nothing). */
    @PostMapping("/{batchId}/commit")
    public ApiResponse<Map<String, Object>> commit(@PathVariable String batchId) {
        return ApiResponse.ok(uploadService.commit(batchId), "Da luu toan bo file");
    }

    /** Huy phien: xoa staging, server khong luu gi. */
    @PostMapping("/{batchId}/abort")
    public ApiResponse<Void> abort(@PathVariable String batchId) {
        uploadService.abort(batchId);
        return ApiResponse.ok(null, "Da huy phien upload");
    }
}
