package com.ddc.reconcile.worker;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.auth.UserPrincipal;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.ecus.EcusInvoiceEntity;
import com.ddc.reconcile.ecus.EcusInvoiceRepository;
import com.ddc.reconcile.ecus.EcusBatchService;
import com.ddc.reconcile.ecus.EcusWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Patch 37.63.7: Endpoints cho WORKER tool (role WORKER/ADMIN).
 *
 * Hiện có:
 *  - POST /api/worker/invoice/{id}/progress — relay progress ECUS automation
 *    lên backend → backend broadcast WS → USER tool realtime update UI.
 *
 * SecurityConfig đã protect `/api/worker/**` cho role WORKER + ADMIN.
 */
@Slf4j
@RestController
@RequestMapping("/api/worker")
@RequiredArgsConstructor
public class WorkerApiController {

    private final EcusInvoiceRepository invoiceRepo;
    private final EcusWebSocketHandler wsHandler;

    public record ProgressBody(String step, Float pct, String stage, String message) {}
    public record SubmitBody(java.util.List<String> invoice_nos) {}
    private final ObjectMapper om = new ObjectMapper();
    private final com.ddc.reconcile.ecus.EcusBatchRepository batchRepo;
    private final com.ddc.reconcile.notification.UserNotificationRepository notifRepo;
    private final com.ddc.reconcile.notification.UserNotificationService notificationService;
    @org.springframework.beans.factory.annotation.Value("${ecus.storage.dir:./ecus_storage}")
    private String storageDir;

    /**
     * Patch 37.63.27: Reset toàn bộ data cho dev test. Xóa tất cả invoice, batch,
     * notification + storage folder. Broadcast WS "invoice_deleted" cho mọi tool để
     * clear local.
     *
     * CẨN THẬN: không dùng ở production! Chỉ dev. Role WORKER/ADMIN được phép.
     */
    @PostMapping("/reset-all")
    public ApiResponse<Map<String, Object>> resetAll() {
        UserPrincipal p = AuthUtil.current();
        long nInv = invoiceRepo.count();
        long nBat = batchRepo.count();
        long nNotif = notifRepo.count();
        // Collect invoice IDs + nos để broadcast WS cho tool clear local
        List<EcusInvoiceEntity> all = invoiceRepo.findAll();
        java.util.List<Long> allIds = new java.util.ArrayList<>();
        java.util.List<String> allNos = new java.util.ArrayList<>();
        java.util.Map<Long, java.util.List<Long>> perOwner = new java.util.LinkedHashMap<>();
        java.util.Map<Long, java.util.List<String>> perOwnerNos = new java.util.LinkedHashMap<>();
        for (EcusInvoiceEntity inv : all) {
            allIds.add(inv.getId());
            allNos.add(inv.getInvoiceNo());
            perOwner.computeIfAbsent(inv.getOwnerId(), k -> new java.util.ArrayList<>()).add(inv.getId());
            perOwnerNos.computeIfAbsent(inv.getOwnerId(), k -> new java.util.ArrayList<>()).add(inv.getInvoiceNo());
        }
        // Xóa storage folder (giữ root)
        try {
            Path root = Paths.get(storageDir);
            if (Files.exists(root)) {
                try (var stream = Files.walk(root)) {
                    stream.sorted(java.util.Comparator.reverseOrder())
                            .filter(p2 -> !p2.equals(root))
                            .forEach(p2 -> { try { Files.deleteIfExists(p2); } catch (Exception ignored) {} });
                }
            }
        } catch (Exception e) {
            log.warn("Delete storage fail: {}", e.getMessage());
        }
        // Xóa DB
        invoiceRepo.deleteAll();
        batchRepo.deleteAll();
        notifRepo.deleteAll();
        // Broadcast cho từng owner (để USER tool nhận + clear local của mình)
        for (var entry : perOwner.entrySet()) {
            try {
                wsHandler.broadcastInvoiceDeleted(entry.getKey(), entry.getValue(),
                        perOwnerNos.get(entry.getKey()));
            } catch (Exception ignored) {}
        }
        log.warn("RESET ALL by user={}: invoices={} batches={} notifs={}",
                p.id(), nInv, nBat, nNotif);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("invoices", nInv);
        out.put("batches", nBat);
        out.put("notifications", nNotif);
        return ApiResponse.ok(out, String.format(
                "Reset xong: %d invoice, %d batch, %d notification", nInv, nBat, nNotif));
    }

    /**
     * Patch 37.63.23: liệt kê file của 1 invoice (metadata). WORKER tool dùng để biết
     * cần download bao nhiêu file + tên + role.
     *
     * Response.data = {
     *   "invoice_no": "...",
     *   "flow": "EXPORT|IMPORT",
     *   "folder_name": "...",
     *   "files": [{"index": 0, "name": "...", "role": "MAIN|XLSX|AWB|NOTICE", "size": 12345}, ...]
     * }
     */
    @GetMapping("/invoice/{invoiceNo}/files")
    public ApiResponse<Map<String, Object>> listInvoiceFiles(@PathVariable String invoiceNo) {
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        List<Map<String, Object>> files = new ArrayList<>();
        int idx = 0;
        // MAIN file (pdfStoredPath — có thể là PDF hoặc XLSX tùy flow)
        if (inv.getPdfStoredPath() != null && !inv.getPdfStoredPath().isBlank()) {
            Path p = Paths.get(inv.getPdfStoredPath());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", idx++);
            m.put("name", p.getFileName().toString());
            m.put("role", "MAIN");
            m.put("size", safeSize(p));
            files.add(m);
        }
        if (inv.getXlsxStoredPath() != null && !inv.getXlsxStoredPath().isBlank()) {
            Path p = Paths.get(inv.getXlsxStoredPath());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", idx++);
            m.put("name", p.getFileName().toString());
            m.put("role", "XLSX");
            m.put("size", safeSize(p));
            files.add(m);
        }
        // Extras (AWB, NOTICE...)
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                JsonNode arr = om.readTree(inv.getExtraFilesJson());
                if (arr.isArray()) {
                    for (JsonNode node : arr) {
                        String path = node.path("path").asText(null);
                        if (path == null || path.isBlank()) continue;
                        Path p = Paths.get(path);
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("index", idx++);
                        m.put("name", p.getFileName().toString());
                        m.put("role", node.path("role").asText("EXTRA"));
                        m.put("size", safeSize(p));
                        files.add(m);
                    }
                }
            } catch (Exception e) {
                log.warn("Parse extra_files_json fail inv={}: {}", invoiceNo, e.getMessage());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("invoice_no", inv.getInvoiceNo());
        out.put("flow", inv.getFlow());
        out.put("folder_name", inv.getFolderName());
        out.put("files", files);
        return ApiResponse.ok(out);
    }

    /**
     * Patch 37.63.23: serve raw bytes của 1 file của invoice theo index (xem endpoint
     * /files để lấy index). WORKER tool download + lưu vào temp dir local.
     */
    @GetMapping(value = "/invoice/{invoiceNo}/file/{index}",
            produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Resource> downloadInvoiceFile(@PathVariable String invoiceNo,
                                                        @PathVariable int index) {
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        List<Path> paths = collectAllFiles(inv);
        if (index < 0 || index >= paths.size()) {
            throw ApiException.notFound("File index " + index + " vượt phạm vi (có "
                    + paths.size() + " file)");
        }
        Path p = paths.get(index);
        if (!Files.exists(p)) {
            throw ApiException.notFound("File không tồn tại trên server: " + p);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + p.getFileName() + "\"")
                .body(new FileSystemResource(p.toFile()));
    }

    /**
     * Patch 37.63.24: WORKER lấy ai_data_json của 1 invoice (bất kể owner).
     * Dùng để save vào local SQLite WORKER → pipeline ECUS có data để điền form.
     * Nếu invoice chưa có AI data → {has_data: false}.
     */
    @GetMapping("/invoice/{invoiceNo}/ai-data")
    public ApiResponse<Object> workerInvoiceAiData(@PathVariable String invoiceNo) {
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        String raw = inv.getAiDataJson();
        if (raw == null || raw.isBlank()) {
            return ApiResponse.ok(Map.of("has_data", false), "Chưa có AI data");
        }
        try {
            Object parsed = om.readValue(raw, Object.class);
            return ApiResponse.ok(parsed);
        } catch (Exception e) {
            log.warn("Parse ai_data_json fail inv={}: {}", invoiceNo, e.getMessage());
            return ApiResponse.ok(Map.of("raw", raw, "parse_error", e.getMessage()));
        }
    }

    private List<Path> collectAllFiles(EcusInvoiceEntity inv) {
        List<Path> paths = new ArrayList<>();
        if (inv.getPdfStoredPath() != null && !inv.getPdfStoredPath().isBlank()) {
            paths.add(Paths.get(inv.getPdfStoredPath()));
        }
        if (inv.getXlsxStoredPath() != null && !inv.getXlsxStoredPath().isBlank()) {
            paths.add(Paths.get(inv.getXlsxStoredPath()));
        }
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                JsonNode arr = om.readTree(inv.getExtraFilesJson());
                if (arr.isArray()) {
                    for (JsonNode node : arr) {
                        String s = node.path("path").asText(null);
                        if (s != null && !s.isBlank()) paths.add(Paths.get(s));
                    }
                }
            } catch (Exception ignored) {}
        }
        return paths;
    }

    private long safeSize(Path p) {
        try { return Files.exists(p) ? Files.size(p) : 0L; }
        catch (Exception e) { return 0L; }
    }

    /**
     * Patch 37.63.13: WORKER tool fetch TẤT CẢ invoice trên backend (cross-user)
     * để sync vào local SQLite. Dùng khi:
     *  - WORKER vừa login → sync initial state
     *  - WORKER nhận WS new_upload event → refetch
     *  - WORKER periodic polling (fallback nếu WS miss)
     *
     * Trả về list giống format UserInvoiceRow để Rust share DTO.
     */
    @GetMapping("/invoices/all")
    public ApiResponse<java.util.List<java.util.Map<String, Object>>> allInvoices() {
        java.util.List<EcusInvoiceEntity> list = invoiceRepo.findAll();
        java.util.List<java.util.Map<String, Object>> out = list.stream().map(inv -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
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
            // HANDOFF v5 (M4): cờ khóa + worker đang nhận (cho WORKER tool queue/skip).
            m.put("locked_for_processing", inv.isLockedForProcessing());
            m.put("claimed_by_worker_id", inv.getClaimedByWorkerId());
            return m;
        }).toList();
        return ApiResponse.ok(out);
    }

    /**
     * WORKER tool gọi khi đang chạy ECUS automation, sau mỗi step. Backend:
     *  - Update status/current_step/progress_pct của invoice trong DB (optional)
     *  - Broadcast WS event ecus_progress → USER tool nhận + update bảng realtime
     *
     * Không yêu cầu invoice thuộc WORKER's ownerId — WORKER role được xử lý invoice
     * của mọi user.
     */
    /**
     * Patch 37.63.29: Overload nhận invoice_no (string) — WORKER tool local SQLite
     * có ID khác backend sau upsert_from_backend, nên không thể dùng ID. invoice_no
     * là key chung giữa WORKER local + backend.
     */
    @PostMapping("/invoice/by-no/{invoiceNo}/progress")
    public ApiResponse<Map<String, Object>> postProgressByNo(@PathVariable String invoiceNo,
                                                             @RequestBody ProgressBody body) {
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        log.info("ProgressByNo inv={} stage={} pct={} step={}",
                invoiceNo, body.stage(), body.pct(), body.step());
        return postProgressImpl(inv, body);
    }

    public record MarkDoneBody(String so_to_khai) {}
    public record DeleteSelectedBody(java.util.List<String> invoice_nos) {}

    /**
     * Patch 37.63.33: WORKER xóa invoice đã chọn (bất kể owner). Xóa:
     *  - DB record
     *  - File storage
     *  - Broadcast WS invoice_deleted theo owner → USER tool tự clear local
     */
    @PostMapping("/invoices/delete-selected")
    public ApiResponse<Map<String, Object>> deleteSelected(@RequestBody DeleteSelectedBody body) {
        if (body == null || body.invoice_nos() == null || body.invoice_nos().isEmpty()) {
            throw ApiException.badRequest("Danh sách rỗng");
        }
        java.util.List<String> nos = body.invoice_nos().stream()
                .filter(s -> s != null && !s.isBlank()).distinct().toList();
        java.util.List<EcusInvoiceEntity> found = invoiceRepo.findByInvoiceNoIn(nos);
        int deleted = 0;
        java.util.Map<Long, java.util.List<Long>> perOwner = new java.util.LinkedHashMap<>();
        java.util.Map<Long, java.util.List<String>> perOwnerNos = new java.util.LinkedHashMap<>();
        for (EcusInvoiceEntity inv : found) {
            try {
                // Xóa file storage
                deleteOneInvoiceFiles(inv);
                perOwner.computeIfAbsent(inv.getOwnerId(), k -> new java.util.ArrayList<>())
                        .add(inv.getId());
                perOwnerNos.computeIfAbsent(inv.getOwnerId(), k -> new java.util.ArrayList<>())
                        .add(inv.getInvoiceNo());
                invoiceRepo.delete(inv);
                deleted++;
            } catch (Exception e) {
                log.warn("Delete {} fail: {}", inv.getInvoiceNo(), e.getMessage());
            }
        }
        // Broadcast cho từng owner
        for (var entry : perOwner.entrySet()) {
            try {
                wsHandler.broadcastInvoiceDeleted(entry.getKey(), entry.getValue(),
                        perOwnerNos.get(entry.getKey()));
            } catch (Exception ignored) {}
        }
        log.info("WorkerDeleteSelected count={} nos={}", deleted, nos);
        return ApiResponse.ok(Map.of("deleted", deleted),
                "Đã xóa " + deleted + " invoice");
    }

    private void deleteOneInvoiceFiles(EcusInvoiceEntity inv) {
        for (String p : new String[]{inv.getPdfStoredPath(), inv.getXlsxStoredPath()}) {
            if (p != null && !p.isBlank()) {
                try { Files.deleteIfExists(Paths.get(p)); }
                catch (Exception e) { log.debug("delete file skip: {}", e.getMessage()); }
            }
        }
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                JsonNode arr = om.readTree(inv.getExtraFilesJson());
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String s = n.path("path").asText(null);
                        if (s != null && !s.isBlank()) {
                            try { Files.deleteIfExists(Paths.get(s)); }
                            catch (Exception ignored) {}
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        // Parent folder nếu rỗng
        try {
            if (inv.getPdfStoredPath() != null) {
                Path parent = Paths.get(inv.getPdfStoredPath()).getParent();
                if (parent != null && Files.isDirectory(parent)) {
                    try (var stream = Files.list(parent)) {
                        if (stream.findAny().isEmpty()) Files.delete(parent);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Patch 37.63.30: WORKER tool gọi khi ECUS automation xong + có số tờ khai.
     * Backend: setStatus("done") + lưu so_to_khai (nếu field có) + broadcast WS.
     * Dùng thay cho progress stage=done để chắc chắn status chuyển done + có so_to_khai.
     */
    @PostMapping("/invoice/by-no/{invoiceNo}/mark-done")
    public ApiResponse<Map<String, Object>> markDoneByNo(@PathVariable String invoiceNo,
                                                         @RequestBody(required = false) MarkDoneBody body) {
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        String sttMsg = body == null ? null : body.so_to_khai();
        inv.setStatus("done");
        if (sttMsg != null && !sttMsg.isBlank()) {
            inv.setSoToKhai(sttMsg);
        }
        inv.setErrorMessage(null);
        // HANDOFF v5 (M4): tạo xong → mở khóa để UI cho tick lại.
        inv.setLockedForProcessing(false);
        inv.setClaimedByWorkerId(null);
        inv.setProcessedAt(java.time.Instant.now());
        invoiceRepo.save(inv);
        log.info("MarkDone inv={} so_to_khai={}", invoiceNo, sttMsg);
        // Broadcast ecus_progress stage=done để USER tool update realtime
        wsHandler.broadcastEcusProgress(
                inv.getOwnerId(), inv.getId(), inv.getInvoiceNo(),
                "save_draft", 100.0f, "done",
                sttMsg != null ? "Số tờ khai: " + sttMsg : null
        );
        return ApiResponse.ok(Map.of("ok", true, "status", "done", "so_to_khai",
                sttMsg == null ? "" : sttMsg));
    }

    /**
     * Patch 37.63.42: WORKER báo đã hoàn tất 1 batch ECUS automation cho các invoice
     * của 1 USER (owner). Backend lưu notification + WS broadcast để USER tool render
     * popup "🏁 Hoàn tất tạo tờ khai".
     */
    @PostMapping("/notify-ecus-batch-done")
    public ApiResponse<Map<String, Object>> notifyEcusBatchDone(@RequestBody NotifyBatchDoneBody body) {
        // Patch 37.63.43: format thời gian VN cho body
        var vnNow = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"))
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy"));
        long secs = body.total_ms() / 1000;
        String durStr = (secs >= 60)
                ? String.format("%dm %02ds", secs / 60, secs % 60)
                : String.format("%ds", secs);
        // Save vào DB user_notifications
        String title;
        String content;
        if (body.failed_count() == 0) {
            title = "🏁 Hoàn tất tạo tờ khai: " + body.success_count() + " tờ thành công";
            content = "WORKER đã tạo xong " + body.success_count()
                    + " tờ khai. Tổng " + durStr + " · lúc " + vnNow;
        } else if (body.success_count() == 0) {
            title = "❌ Tạo tờ khai thất bại: " + body.failed_count() + " tờ";
            content = "Lỗi đầu tiên (invoice #" + body.first_error_invoice_no()
                    + "): " + body.first_error_message() + " · lúc " + vnNow;
        } else {
            title = "⚠ Tạo tờ khai: " + body.success_count() + "/"
                    + (body.success_count() + body.failed_count()) + " thành công";
            content = "Lỗi đầu tiên (invoice #" + body.first_error_invoice_no()
                    + "): " + body.first_error_message() + " · lúc " + vnNow;
        }
        try {
            String payload = om.writeValueAsString(Map.of(
                    "success_count", body.success_count(),
                    "failed_count", body.failed_count(),
                    "first_error_invoice_no",
                    body.first_error_invoice_no() == null ? "" : body.first_error_invoice_no(),
                    "first_error_message",
                    body.first_error_message() == null ? "" : body.first_error_message(),
                    "total_ms", body.total_ms()
            ));
            notificationService.save(body.owner_id(), "ecus_batch_done", title, content, payload);
        } catch (Exception e) {
            log.error("save ecus_batch_done notification fail", e);
        }
        // Broadcast WS realtime cho USER đang online
        wsHandler.broadcastEcusBatchDone(
                body.owner_id(), body.success_count(), body.failed_count(),
                body.first_error_invoice_no(), body.first_error_message(),
                body.total_ms()
        );
        return ApiResponse.ok(Map.of("ok", true));
    }

    public record NotifyBatchDoneBody(
            Long owner_id,
            int success_count,
            int failed_count,
            String first_error_invoice_no,
            String first_error_message,
            Long total_ms
    ) {}

    @PostMapping("/invoice/{id}/progress")
    public ApiResponse<Map<String, Object>> postProgress(@PathVariable Long id,
                                                         @RequestBody ProgressBody body) {
        EcusInvoiceEntity inv = invoiceRepo.findById(id)
                .orElseThrow(() -> ApiException.notFound("Invoice #" + id));
        return postProgressImpl(inv, body);
    }

    /**
     * Shared impl: update status + broadcast WS cho USER tool filter theo owner_id.
     * Patch 37.63.9/29.
     */
    private ApiResponse<Map<String, Object>> postProgressImpl(EcusInvoiceEntity inv,
                                                              ProgressBody body) {
        UserPrincipal p = AuthUtil.current();
        String newStatus = normalizeStage(body.stage());
        if (newStatus != null && !newStatus.equals(inv.getStatus())) {
            inv.setStatus(newStatus);
            // HANDOFF v5 (M4): done/error → mở khóa invoice.
            if ("done".equals(newStatus) || "error".equals(newStatus)) {
                inv.setLockedForProcessing(false);
                inv.setClaimedByWorkerId(null);
            }
            invoiceRepo.save(inv);
        }
        wsHandler.broadcastEcusProgress(
                inv.getOwnerId(), inv.getId(), inv.getInvoiceNo(),
                body.step(), body.pct(),
                body.stage() == null ? inv.getStatus() : body.stage(),
                body.message()
        );
        log.debug("Progress posted by user={} inv={} step={} pct={} stage={}",
                p.id(), inv.getInvoiceNo(), body.step(), body.pct(), body.stage());
        return ApiResponse.ok(Map.of("ok", true, "status", inv.getStatus()));
    }

    /**
     * Patch 37.63.18: WORKER tool gọi để KÍCH HOẠT backend chạy AI batch cho các
     * invoice ĐÃ UPLOAD (status="uploaded"). Backend tạo EcusBatchEntity gộp các
     * invoice theo flow + submitAsync. WORKER không cần upload lại file (file đã
     * trên backend storage).
     *
     * Body: { "invoice_nos": ["13774357", "13774520", ...] }
     * Response: { success, triggered, skipped, skipped_reasons, batch_ids:[...] }
     */
    private final EcusBatchService batchService;  // auto-wired (constructor via @RequiredArgsConstructor)

    @PostMapping("/invoices/submit")
    public ApiResponse<Map<String, Object>> triggerSubmit(@RequestBody SubmitBody body) {
        UserPrincipal p = AuthUtil.current();
        if (body == null || body.invoice_nos() == null || body.invoice_nos().isEmpty()) {
            throw ApiException.badRequest("Danh sách invoice_nos rỗng");
        }
        java.util.List<String> nos = body.invoice_nos().stream()
                .filter(s -> s != null && !s.isBlank()).distinct().toList();
        java.util.List<EcusInvoiceEntity> all = invoiceRepo.findByInvoiceNoIn(nos);

        // Group theo flow (EXPORT / IMPORT) để tạo batch riêng mỗi flow
        java.util.Map<String, java.util.List<EcusInvoiceEntity>> byFlow = new java.util.LinkedHashMap<>();
        java.util.List<String> skippedList = new java.util.ArrayList<>();
        int triggered = 0;
        for (EcusInvoiceEntity inv : all) {
            // Chỉ submit các invoice ở trạng thái "uploaded" (chưa xử lý AI).
            // Các status khác (queued/ai_processing/ready/done/error) → skip.
            if (!"uploaded".equals(inv.getStatus())) {
                skippedList.add(inv.getInvoiceNo() + "(status=" + inv.getStatus() + ")");
                continue;
            }
            byFlow.computeIfAbsent(inv.getFlow(), k -> new java.util.ArrayList<>()).add(inv);
        }
        java.util.List<Long> createdBatchIds = new java.util.ArrayList<>();
        for (var entry : byFlow.entrySet()) {
            String flow = entry.getKey();
            java.util.List<EcusInvoiceEntity> invs = entry.getValue();
            try {
                // Tạo batch gộp cho các invoice đã có sẵn trên backend. Không re-upload file.
                Long batchId = batchService.createSubmitBatchForExisting(flow, invs, p.id());
                createdBatchIds.add(batchId);
                triggered += invs.size();
            } catch (Exception e) {
                log.error("Trigger submit batch fail flow={}: {}", flow, e.getMessage(), e);
                for (EcusInvoiceEntity inv : invs) {
                    skippedList.add(inv.getInvoiceNo() + "(error: " + e.getMessage() + ")");
                }
            }
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("triggered", triggered);
        out.put("skipped", skippedList.size());
        out.put("skipped_reasons", skippedList);
        out.put("batch_ids", createdBatchIds);
        String msg = String.format("Đã trigger xử lý %d invoice (bỏ qua %d)",
                triggered, skippedList.size());
        return ApiResponse.ok(out, msg);
    }

    /** Map stage client gửi lên → status DB chuẩn. */
    private String normalizeStage(String stage) {
        if (stage == null || stage.isBlank()) return null;
        return switch (stage) {
            case "ecus_processing", "ai_extracting", "queued" -> stage;
            case "done", "ecus_done" -> "done";
            case "error", "ecus_error" -> "error";
            default -> null;  // unknown stage → giữ nguyên status cũ
        };
    }
}
