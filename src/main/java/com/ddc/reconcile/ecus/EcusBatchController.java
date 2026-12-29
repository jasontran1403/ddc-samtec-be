package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.util.*;

/**
 * Batch upload endpoint cho Rust tool.
 *
 * POST /api/ecus/batch
 *   Multipart body:
 *     - flow        (text): "IMPORT" | "EXPORT"
 *     - items       (text, JSON array): [
 *           {"folderName":"...","carrier":"UPS","tentativeInvoiceNo":"13774357","filePartName":"file_0"},
 *           {"folderName":"...","carrier":"UPS","tentativeInvoiceNo":"13774358","filePartName":"file_1"}
 *         ]
 *     - file_0, file_1, ... (binary): PDF files, part name khớp filePartName
 *   Response:
 *     { "success": true, "batch_id": 42, "invoice_count": 2, "skipped": [...] }
 *
 * GET /api/ecus/batch/{id}
 *   Response:
 *     { "found": true, "id":42, "anthropic_batch_id":"msgbatch_...",
 *       "status":"in_progress", "invoice_count":2, "done_count":1, "error_count":0,
 *       "pending_count":1, "invoices":[...] }
 */
@Slf4j
@RestController
@RequestMapping("/api/ecus")
@RequiredArgsConstructor
public class EcusBatchController {

    private final EcusBatchService batchService;
    private final ObjectMapper om = new ObjectMapper();

    @PostMapping("/batch")
    public ResponseEntity<?> createBatch(MultipartHttpServletRequest req) {
        try {
            String flow = req.getParameter("flow");
            String itemsJson = req.getParameter("items");
            if (flow == null || itemsJson == null) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "Thiếu field 'flow' hoặc 'items'"
                ));
            }

            List<EcusBatchService.BatchItemInput> items = om.readValue(
                    itemsJson,
                    new TypeReference<>() {}
            );

            Map<String, MultipartFile> filesByPartName = new HashMap<>();
            for (var entry : req.getFileMap().entrySet()) {
                filesByPartName.put(entry.getKey(), entry.getValue());
            }

            // Patch 37.63.18: query param `?autostart=true|false`. Default FALSE
            // (USER upload = chỉ lưu file, KHÔNG tự chạy AI). WORKER sẽ trigger sau.
            String autostartParam = req.getParameter("autostart");
            boolean autostart = "true".equalsIgnoreCase(autostartParam);
            EcusBatchService.BatchCreateResult r =
                    batchService.createBatch(flow, items, filesByPartName, autostart);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("batch_id", r.batchId());
            resp.put("invoice_count", r.invoiceCount());
            resp.put("skipped", r.skipped());
            resp.put("warnings", r.warnings());
            return ResponseEntity.ok(resp);
        } catch (IOException e) {
            log.error("batch upload fail", e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", "Upload lỗi: " + e.getMessage()
            ));
        } catch (Exception e) {
            log.error("batch upload fail", e);
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "Parse items JSON lỗi: " + e.getMessage()
            ));
        }
    }

    @GetMapping("/batch/{id}")
    public ResponseEntity<?> getBatch(@PathVariable("id") Long id) {
        return ResponseEntity.ok(batchService.getBatchDetail(id));
    }

    /**
     * Patch 37.37: Hủy 1 batch đang chạy trên Anthropic.
     * Tool gọi khi user bấm Ngưng để không consume tiếp AI credits.
     * Fire-and-forget: trả OK ngay, broadcast job_done qua WS để tool reset UI.
     */
    @PostMapping("/batch/{id}/cancel")
    public ResponseEntity<?> cancelBatch(@PathVariable("id") Long id) {
        try {
            Map<String, Object> result = batchService.cancelBatch(id);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Cancel batch {} fail", id, e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false, "message", "Cancel lỗi: " + e.getMessage()
            ));
        }
    }

    /** Get status của 1 invoice (dùng cho recovery sau khi tool restart) */
    @GetMapping("/status")
    public ResponseEntity<?> getStatus(@RequestParam("inv") String invoiceNo) {
        return ResponseEntity.ok(batchService.getInvoiceStatus(invoiceNo));
    }

    /** Get AI data của 1 invoice (sau khi đã done) */
    @GetMapping("/data")
    public ResponseEntity<?> getData(@RequestParam("inv") String invoiceNo) {
        return batchService.getInvoiceData(invoiceNo)
                .map(dto -> ResponseEntity.ok((Object) dto))
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of(
                        "success", false, "message", "Chưa có AI data"
                )));
    }

    /** Xoá 1 invoice (chỉ owner). Clean cả file storage. */
    @DeleteMapping("/invoice/{invoiceNo}")
    public ResponseEntity<?> deleteInvoice(@PathVariable("invoiceNo") String invoiceNo) {
        try {
            boolean ok = batchService.deleteInvoice(invoiceNo);
            if (!ok) {
                return ResponseEntity.status(404).body(Map.of(
                        "success", false, "message", "Không tìm thấy invoice"
                ));
            }
            return ResponseEntity.ok(Map.of("success", true));
        } catch (RuntimeException e) {
            return ResponseEntity.status(403).body(Map.of(
                    "success", false, "message", e.getMessage()
            ));
        }
    }
}
