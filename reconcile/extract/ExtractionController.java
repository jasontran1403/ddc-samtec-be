package com.ddc.reconcile.extract;

import com.ddc.reconcile.common.dto.ApiResponse;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/extract")
@RequiredArgsConstructor
public class ExtractionController {

    private final ProcessingQueueService queue;
    private final ExtractionResetService reset;

    @Data
    public static class StartRequest {
        private String scope;          // ALL | SELECTED
        private List<Long> folderIds;  // khi SELECTED
    }

    @PostMapping("/start")
    public ApiResponse<ProcessStatus> start(@RequestBody StartRequest req) {
        return ApiResponse.ok(queue.start(req.getScope(), req.getFolderIds()), "Đã bắt đầu xử lý");
    }

    /** Feature D: retry cac lo SAI (xoa data cu + doc lai bang AI, chay nen). */
    @PostMapping("/retry")
    public ApiResponse<ProcessStatus> retry(@RequestBody StartRequest req) {
        return ApiResponse.ok(queue.startRetry(req.getFolderIds()), "Đang retry các lô sai");
    }

    @GetMapping("/status")
    public ApiResponse<ProcessStatus> status() {
        return ApiResponse.ok(queue.status());
    }

    /** Xoa data xu ly cua 1 file (giu file goc) -> se xu ly lai o lan sau. */
    @DeleteMapping("/reset/file")
    public ApiResponse<Map<String, Object>> resetFile(@RequestParam String path) {
        boolean ok = reset.resetFile(path);
        return ApiResponse.ok(Map.of("removed", ok),
                ok ? "Đã xóa data xử lý của file" : "File chưa có data xử lý");
    }

    /** Xoa data xu ly cua toan bo folder (de quy). */
    @DeleteMapping("/reset/folder")
    public ApiResponse<Map<String, Object>> resetFolder(@RequestParam Long folderId) {
        int n = reset.resetFolder(folderId);
        return ApiResponse.ok(Map.of("removed", n), "Đã xóa data xử lý của " + n + " file");
    }
}
