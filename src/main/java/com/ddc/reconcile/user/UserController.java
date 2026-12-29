package com.ddc.reconcile.user;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.auth.UserPrincipal;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.ecus.EcusInvoiceEntity;
import com.ddc.reconcile.ecus.EcusInvoiceRepository;
import com.ddc.reconcile.ecus.EcusWebSocketHandler;
import com.ddc.reconcile.notification.UserNotification;
import com.ddc.reconcile.notification.UserNotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Patch 37.63: Endpoint cho role USER.
 *
 *  GET  /api/user/invoices                 → list invoice CỦA MÌNH (mọi flow, mọi status)
 *  GET  /api/user/notifications?unread=true → list notification (default unread only)
 *  POST /api/user/notifications/{id}/read  → mark 1 notification read
 *  POST /api/user/notifications/read-all   → mark tất cả read
 *  GET  /api/user/me/summary               → tổng quan: unread_count + processing_count
 *  POST /api/user/invoices/delete-batch    → xóa batch theo invoice_nos (hoặc ids legacy)
 *
 * Tất cả endpoint lấy userId từ JWT (AuthUtil.current()). Không cho query user khác.
 */
@Slf4j
@RestController
@RequestMapping("/api/user")
@RequiredArgsConstructor
public class UserController {

    private final UserNotificationService notifSvc;
    private final EcusInvoiceRepository invoiceRepo;
    // Patch 37.63.8: broadcast WS invoice_deleted → WORKER tool sync local DB
    private final EcusWebSocketHandler wsHandler;

    // ────── Invoices ──────

    @GetMapping("/invoices")
    public ApiResponse<List<Map<String, Object>>> myInvoices() {
        UserPrincipal p = AuthUtil.current();
        List<EcusInvoiceEntity> list = invoiceRepo.findByOwnerIdOrderByCreatedAtAsc(p.id());
        List<Map<String, Object>> out = list.stream().map(this::toRow).toList();
        return ApiResponse.ok(out);
    }

    private Map<String, Object> toRow(EcusInvoiceEntity inv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", inv.getId());
        m.put("invoice_no", inv.getInvoiceNo());
        m.put("flow", inv.getFlow());
        m.put("folder_name", inv.getFolderName());
        m.put("carrier", inv.getCarrier());
        m.put("status", inv.getStatus());
        m.put("owner_id", inv.getOwnerId());
        m.put("has_ai_data", inv.getAiDataJson() != null && !inv.getAiDataJson().isBlank());
        m.put("error_message", inv.getErrorMessage());
        m.put("created_at", inv.getCreatedAt());
        m.put("updated_at", inv.getUpdatedAt());
        m.put("processed_at", inv.getProcessedAt());
        m.put("ma_loai_hinh", inv.getMaLoaiHinh());
        // Patch 37.63.31: trả so_to_khai để USER UI render badge "📋 Tờ khai #<stt>"
        m.put("so_to_khai", inv.getSoToKhai());
        // HANDOFF v5 (M4 — R-M4-5): cờ khóa để USER UI disable tick/untick khi đang tạo tờ khai.
        m.put("locked_for_processing", inv.isLockedForProcessing());
        return m;
    }

    /**
     * Patch 37.63.19: Lấy JSON AI data đã trích xuất cho 1 invoice (chỉ của chính USER).
     * USER UI click badge folder (khi AI xong) → gọi endpoint này → hiện modal JSON.
     *
     * GET /api/user/invoice/{invoiceNo}/ai-data
     * Response.data = raw JSON object từ ai_data_json (parse rồi).
     */
    @GetMapping("/invoice/{invoiceNo}/ai-data")
    public ApiResponse<Object> myInvoiceAiData(@PathVariable String invoiceNo) {
        UserPrincipal p = AuthUtil.current();
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        if (!p.id().equals(inv.getOwnerId())) {
            throw ApiException.forbidden("Không có quyền xem invoice này");
        }
        String raw = inv.getAiDataJson();
        if (raw == null || raw.isBlank()) {
            return ApiResponse.ok(Map.of("has_data", false), "Chưa có AI data");
        }
        try {
            Object parsed = new com.fasterxml.jackson.databind.ObjectMapper().readValue(raw, Object.class);
            return ApiResponse.ok(parsed);
        } catch (Exception e) {
            log.warn("Parse ai_data_json fail inv={}: {}", invoiceNo, e.getMessage());
            // Fallback: trả raw string nếu parse fail
            return ApiResponse.ok(Map.of("raw", raw, "parse_error", e.getMessage()));
        }
    }

    // ────── Notifications ──────

    @GetMapping("/notifications")
    public ApiResponse<Map<String, Object>> notifications(
            @RequestParam(name = "unread", defaultValue = "true") boolean unreadOnly) {
        UserPrincipal p = AuthUtil.current();
        List<UserNotification> list = unreadOnly
                ? notifSvc.listUnread(p.id())
                : notifSvc.listAll(p.id());
        long unreadCount = notifSvc.countUnread(p.id());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unread_count", unreadCount);
        out.put("items", list.stream().map(this::toNotifRow).toList());
        return ApiResponse.ok(out);
    }

    private Map<String, Object> toNotifRow(UserNotification n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", n.getId());
        m.put("type", n.getType());
        m.put("title", n.getTitle());
        m.put("body", n.getBody());
        m.put("payload_json", n.getPayloadJson());
        m.put("created_at", n.getCreatedAt());
        m.put("read_at", n.getReadAt());
        return m;
    }

    @PostMapping("/notifications/{id}/read")
    public ApiResponse<Map<String, Object>> markRead(@PathVariable Long id) {
        UserPrincipal p = AuthUtil.current();
        int n = notifSvc.markOneRead(id, p.id());
        return ApiResponse.ok(Map.of("updated", n));
    }

    @PostMapping("/notifications/read-all")
    public ApiResponse<Map<String, Object>> markAllRead() {
        UserPrincipal p = AuthUtil.current();
        int n = notifSvc.markAllRead(p.id());
        return ApiResponse.ok(Map.of("updated", n, "ts", Instant.now()));
    }

    // ────── Delete invoices (Patch 37.63.6 → 37.63.14) ──────

    /**
     * Xóa 1 invoice (chỉ invoice của chính user).
     * Xóa cả bản ghi DB + file trên disk (main pdf + extras).
     */
    @DeleteMapping("/invoices/{id}")
    public ApiResponse<Map<String, Object>> deleteOne(@PathVariable Long id) {
        UserPrincipal p = AuthUtil.current();
        EcusInvoiceEntity inv = invoiceRepo.findById(id)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice"));
        if (!p.id().equals(inv.getOwnerId())) {
            throw ApiException.forbidden("Không có quyền xóa invoice này");
        }
        if (isProcessing(inv.getStatus())) {
            throw ApiException.badRequest(
                    "Tờ khai đang được xử lý (" + inv.getStatus() + ") — không thể xóa. "
                            + "Chờ WORKER xử lý xong rồi thử lại.");
        }
        String inoNo = inv.getInvoiceNo();
        deleteInvoiceFiles(inv);
        invoiceRepo.delete(inv);
        // Patch 37.63.8 → 37.63.17: báo WORKER tool xóa local (cả id và invoice_no).
        try {
            wsHandler.broadcastInvoiceDeleted(p.id(), List.of(id),
                    inoNo == null ? List.of() : List.of(inoNo));
        } catch (Exception ignored) {}
        return ApiResponse.ok(Map.of("deleted", 1, "id", id), "Đã xóa");
    }

    /**
     * Patch 37.63.7 → 37.63.22: Status "đang xử lý" — KHÔNG CHO XÓA.
     *
     * Quy tắc theo user spec: "đang xử lý là tính từ lúc chọn invoice → gửi AI →
     * lấy data về → tạo tờ khai lần lượt. Đến khi xong hết tờ khai mới cho xóa."
     *
     * → CHO phép xóa khi status ∈ {uploaded, ready, done, error, warning}:
     *   - uploaded  : chưa process gì
     *   - ready     : AI xong data, CHỜ WORKER tạo tờ khai — USER được xóa ở trạng thái này
     *   - done      : đã tạo tờ khai thành công (có số tờ khai)
     *   - error     : lỗi, cho xóa để làm lại
     *   - warning   : AI có data cảnh báo, cho xóa để làm lại
     *
     * → BLOCK status ĐANG CHẠY THẬT: queued, ai_processing, ecus_processing.
     *   (AI đang chạy hoặc ECUS automation đang chạy — xóa giữa chừng sẽ hỏng tiến trình.)
     */
    private boolean isProcessing(String status) {
        if (status == null) return false;
        boolean deletable = "uploaded".equals(status)
                || "ready".equals(status)   // chờ tạo tờ khai → cho xóa
                || "done".equals(status)
                || "error".equals(status)
                || "warning".equals(status);
        return !deletable;
    }

    /**
     * Patch 37.63.14: Request body chấp nhận CẢ HAI:
     *   - invoice_nos (ưu tiên): list invoice_no (string) — match local tool ↔ backend.
     *     Dùng khi local tool có row nhưng ID local ≠ ID backend (sau khi upload xong
     *     backend tạo entity với ID riêng; local SQLite không biết ID này).
     *   - ids (legacy): list long — chỉ dùng khi client chắc chắn ID là của backend.
     *
     *  Ví dụ: {"invoice_nos": ["13770432", "13774357"]}
     *      → backend tìm từng invoice_no + match owner_id → xóa.
     *      → Response.data.deleted_invoice_nos / not_found_invoice_nos / processing_invoice_nos
     *        để client biết:
     *          + deleted: đã xóa ở backend → client xóa local tương ứng
     *          + not_found: backend không có → client CŨNG xóa local (coi như đã sạch)
     *          + processing: backend chặn vì đang xử lý → client GIỮ local
     */
    public record DeleteBatchRequest(List<Long> ids, List<String> invoice_nos) {}

    @PostMapping("/invoices/delete-batch")
    public ApiResponse<Map<String, Object>> deleteBatch(@RequestBody DeleteBatchRequest req) {
        UserPrincipal p = AuthUtil.current();
        boolean byNo = req != null && req.invoice_nos() != null && !req.invoice_nos().isEmpty();
        boolean byId = req != null && req.ids() != null && !req.ids().isEmpty();
        if (!byNo && !byId) {
            throw ApiException.badRequest("Danh sách rỗng (cần invoice_nos hoặc ids)");
        }

        int deleted = 0;
        int skipped = 0;
        int processingBlocked = 0;
        List<Long> failedIds = new ArrayList<>();
        List<String> processingInvoiceNos = new ArrayList<>();
        List<Long> actuallyDeletedIds = new ArrayList<>();
        List<String> deletedInvoiceNos = new ArrayList<>();     // Patch 37.63.14
        List<String> notFoundInvoiceNos = new ArrayList<>();    // Patch 37.63.14

        if (byNo) {
            // ────── Mode A: lookup theo invoice_no ──────
            List<String> requestedNos = req.invoice_nos().stream()
                    .filter(s -> s != null && !s.isBlank()).distinct().toList();
            List<EcusInvoiceEntity> found =
                    invoiceRepo.findByInvoiceNoInAndOwnerId(requestedNos, p.id());
            java.util.Set<String> foundSet = new java.util.HashSet<>();
            for (EcusInvoiceEntity inv : found) foundSet.add(inv.getInvoiceNo());
            // Các inv_no gửi lên nhưng backend không có → báo lại để client xóa local.
            for (String no : requestedNos) {
                if (!foundSet.contains(no)) notFoundInvoiceNos.add(no);
            }
            for (EcusInvoiceEntity inv : found) {
                // Patch 37.63.22: log mỗi check để debug lý do block/pass
                log.info("DeleteCheck inv={} status={} → {}",
                        inv.getInvoiceNo(), inv.getStatus(),
                        isProcessing(inv.getStatus()) ? "BLOCK (đang xử lý)" : "ALLOW");
                if (isProcessing(inv.getStatus())) {
                    processingBlocked++;
                    processingInvoiceNos.add(inv.getInvoiceNo() + "(" + inv.getStatus() + ")");
                    failedIds.add(inv.getId());
                    continue;
                }
                try {
                    deleteInvoiceFiles(inv);
                    invoiceRepo.delete(inv);
                    deleted++;
                    actuallyDeletedIds.add(inv.getId());
                    deletedInvoiceNos.add(inv.getInvoiceNo());
                } catch (Exception e) {
                    log.warn("Delete invoice {} fail: {}", inv.getId(), e.getMessage());
                    failedIds.add(inv.getId());
                }
            }
            skipped = notFoundInvoiceNos.size();
        } else {
            // ────── Mode B: legacy — lookup theo ID ──────
            for (Long id : req.ids()) {
                EcusInvoiceEntity inv = invoiceRepo.findById(id).orElse(null);
                if (inv == null) { skipped++; continue; }
                if (!p.id().equals(inv.getOwnerId())) {
                    skipped++;
                    failedIds.add(id);
                    continue;
                }
                if (isProcessing(inv.getStatus())) {
                    processingBlocked++;
                    processingInvoiceNos.add(inv.getInvoiceNo());
                    failedIds.add(id);
                    continue;
                }
                try {
                    deleteInvoiceFiles(inv);
                    invoiceRepo.delete(inv);
                    deleted++;
                    actuallyDeletedIds.add(id);
                    deletedInvoiceNos.add(inv.getInvoiceNo());
                } catch (Exception e) {
                    log.warn("Delete invoice {} fail: {}", id, e.getMessage());
                    failedIds.add(id);
                }
            }
        }

        // Patch 37.63.17: broadcast WORKER tool xóa local — gửi CẢ ids và invoice_nos
        // (WORKER local SQLite có thể có ID khác backend sau upsert_from_backend).
        if (!actuallyDeletedIds.isEmpty() || !deletedInvoiceNos.isEmpty()) {
            try {
                wsHandler.broadcastInvoiceDeleted(p.id(), actuallyDeletedIds, deletedInvoiceNos);
            } catch (Exception ignored) {}
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", deleted);
        out.put("skipped", skipped);
        out.put("processing_blocked", processingBlocked);
        out.put("processing_invoice_nos", processingInvoiceNos);
        out.put("deleted_invoice_nos", deletedInvoiceNos);      // Patch 37.63.14
        out.put("not_found_invoice_nos", notFoundInvoiceNos);   // Patch 37.63.14
        out.put("failed_ids", failedIds);

        String msg;
        if (processingBlocked > 0) {
            msg = String.format("Đã xóa %d. BỊ CHẶN %d invoice đang xử lý: %s",
                    deleted, processingBlocked, String.join(", ", processingInvoiceNos));
        } else {
            msg = String.format("Đã xóa %d, bỏ qua %d", deleted, skipped);
        }
        return ApiResponse.ok(out, msg);
    }

    /** Xóa file vật lý của invoice. Fail-soft: lỗi IO log warn + continue. */
    private void deleteInvoiceFiles(EcusInvoiceEntity inv) {
        // Main PDF
        tryDeleteFile(inv.getPdfStoredPath());
        // Xlsx
        tryDeleteFile(inv.getXlsxStoredPath());
        // Extra files (AWB, NOTICE) — parse JSON
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                var nodes = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(inv.getExtraFilesJson());
                if (nodes.isArray()) {
                    for (var n : nodes) {
                        tryDeleteFile(n.path("path").asText(null));
                    }
                }
            } catch (Exception e) {
                log.warn("Parse extra_files_json fail for inv={}: {}",
                        inv.getId(), e.getMessage());
            }
        }
        // Thử xóa folder cha nếu rỗng (cleanup)
        try {
            if (inv.getPdfStoredPath() != null) {
                Path parent = Paths.get(inv.getPdfStoredPath()).getParent();
                if (parent != null && Files.isDirectory(parent)) {
                    try (var stream = Files.list(parent)) {
                        if (stream.findAny().isEmpty()) {
                            Files.delete(parent);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private void tryDeleteFile(String path) {
        if (path == null || path.isBlank()) return;
        try {
            Files.deleteIfExists(Paths.get(path));
        } catch (Exception e) {
            log.warn("Delete file fail: {} ({})", path, e.getMessage());
        }
    }

    // ────── Summary ──────

    @GetMapping("/me/summary")
    public ApiResponse<Map<String, Object>> summary() {
        UserPrincipal p = AuthUtil.current();
        long unread = notifSvc.countUnread(p.id());
        long processing = invoiceRepo.countByOwnerIdAndStatusIn(p.id(),
                // Patch 37.63.22: include "ready" — AI data đã có, CHỜ WORKER tạo tờ khai.
                // User không được xóa cho đến khi tạo tờ khai xong (done/error).
                List.of("queued", "ai_processing", "ready", "ecus_processing"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unread_notifications", unread);
        out.put("processing_invoices", processing);
        return ApiResponse.ok(out);
    }
}
