package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket handler broadcast event cho tool Rust.
 * Tool subscribe tại ws://host/api/ecus/ws → nhận realtime update.
 *
 * ──────────────── v1.4 JOB-based events ────────────────
 *
 * Event JSON format:
 *   // Khi batch đã submit lên Anthropic
 *   { "event": "job_progress", "batch_id": 5, "stage": "submitted",
 *     "succeeded": 0, "errored": 0, "total": 14, "message": "Đã gửi 14 PDF" }
 *
 *   // Progress khi backend poll Anthropic
 *   { "event": "job_progress", "batch_id": 5, "stage": "in_progress",
 *     "succeeded": 5, "errored": 0, "total": 14 }
 *
 *   // Khi batch hoàn tất — SINGLE event với toàn bộ data
 *   { "event": "job_done", "batch_id": 5, "total": 14, "succeeded": 14, "errored": 0,
 *     "invoices": [
 *       { "invoice_no": "13774357", "status": "done", "data": { ... } },
 *       { "invoice_no": "13774358", "status": "error", "message": "..." }
 *     ]}
 *
 * ──────────────── Legacy per-invoice events (deprecated) ────────────────
 *   Giữ `broadcast` / `broadcastWithData` cho các flow chưa migrate sang JOB.
 *   KHÔNG dùng trong EcusBatchRunner nữa (v1.4+).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EcusWebSocketHandler extends TextWebSocketHandler {

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final ObjectMapper om = new ObjectMapper();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.put(session.getId(), session);
        log.info("WS connected: {}", session.getId());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        log.info("WS closed: {} ({})", session.getId(), status);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // Client có thể gửi "ping" → reply "pong" (optional)
        log.debug("WS recv from {}: {}", session.getId(), message.getPayload());
    }

    // ──────────────── JOB-level events (v1.4+) ────────────────

    /**
     * Broadcast JOB-level progress event.
     *
     * @param batchId    FK ecus_batch.id — tool dùng để route tới subscriber
     * @param stage      "submitted" | "in_progress" | "ended"
     * @param succeeded  số invoice đã done
     * @param errored    số invoice đã error (incl. canceled/expired)
     * @param total      tổng invoice trong batch
     * @param message    optional human-readable note (null được)
     */
    public void broadcastJobProgress(Long batchId, String stage,
                                     int succeeded, int errored, int total,
                                     String message) {
        broadcastJobProgress(batchId, null, stage, succeeded, errored, total, message);
    }

    /**
     * Patch 37.63: overload có ownerId để USER tool filter local.
     * Nếu ownerId == null → event broadcast cho tất cả (ADMIN/WORKER tool).
     */
    public void broadcastJobProgress(Long batchId, Long ownerId, String stage,
                                     int succeeded, int errored, int total,
                                     String message) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "job_progress");
            event.put("batch_id", batchId);
            if (ownerId != null) event.put("owner_id", ownerId);
            event.put("stage", stage);
            event.put("succeeded", succeeded);
            event.put("errored", errored);
            event.put("total", total);
            if (message != null && !message.isBlank()) event.put("message", message);

            sendToAll(om.writeValueAsString(event));
        } catch (Exception e) {
            log.error("broadcastJobProgress fail batch={}", batchId, e);
        }
    }

    /**
     * Broadcast JOB done event với toàn bộ invoices + AI data.
     * Tool nhận SINGLE event → save data cho tất cả invoice, không cần HTTP fetch thêm.
     *
     * Mỗi map trong `invoices` phải có:
     *   - "invoice_no" (String, bắt buộc)
     *   - "status"     ("done" | "error", bắt buộc)
     *   - "data"       (String JSON hoặc JsonNode, optional — chỉ cho status=done)
     *   - "message"    (String, optional — error message cho status=error)
     *
     * Nếu "data" là String JSON, nó được parse thành JsonNode (tránh double-escape).
     * succeeded/errored counts được tính tự động từ list.
     */
    public void broadcastJobDone(Long batchId, List<Map<String, Object>> invoices) {
        broadcastJobDone(batchId, null, invoices);
    }

    /**
     * Patch 37.63: overload có ownerId của batch (nếu batch thuộc 1 user duy nhất).
     * Mỗi invoice trong list cũng có thể có "owner_id" riêng — USER tool sẽ filter
     * cục bộ: chỉ xử lý các invoice có owner_id = chính mình.
     */
    public void broadcastJobDone(Long batchId, Long batchOwnerId, List<Map<String, Object>> invoices) {
        try {
            int succeeded = 0;
            int errored = 0;
            List<Map<String, Object>> normalized = new ArrayList<>(invoices.size());

            for (Map<String, Object> inv : invoices) {
                Map<String, Object> m = new LinkedHashMap<>(inv);

                // Parse "data" nếu là String JSON → JsonNode
                Object data = m.get("data");
                if (data instanceof String s) {
                    if (s.isBlank()) {
                        m.remove("data");
                    } else {
                        try {
                            m.put("data", om.readTree(s));
                        } catch (Exception parseEx) {
                            log.warn("broadcastJobDone: data of inv={} không parse được JSON, drop",
                                    m.get("invoice_no"));
                            m.remove("data");
                        }
                    }
                }

                String st = String.valueOf(m.get("status"));
                if ("done".equals(st)) succeeded++;
                else if ("error".equals(st)) errored++;

                normalized.add(m);
            }

            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "job_done");
            event.put("batch_id", batchId);
            if (batchOwnerId != null) event.put("owner_id", batchOwnerId);
            event.put("total", invoices.size());
            event.put("succeeded", succeeded);
            event.put("errored", errored);
            event.put("invoices", normalized);

            sendToAll(om.writeValueAsString(event));
            log.info("WS job_done batch={}: total={} done={} err={}",
                    batchId, invoices.size(), succeeded, errored);
        } catch (Exception e) {
            log.error("broadcastJobDone fail batch={}", batchId, e);
        }
    }

    // ──────────────── Patch 37.63.8: invoice_deleted event ────────────────

    /**
     * Broadcast khi USER xóa invoice → WORKER tool xóa local DB để sync.
     *
     * Payload:
     *   { "event": "invoice_deleted", "owner_id": 5, "invoice_ids": [1,2,3] }
     */
    public void broadcastInvoiceDeleted(Long ownerId, java.util.List<Long> invoiceIds) {
        broadcastInvoiceDeleted(ownerId, invoiceIds, null);
    }

    /**
     * Patch 37.63.17: overload có invoice_nos để WORKER tool match local SQLite
     * (backend ID ≠ local ID sau upsert_from_backend, nên WORKER phải xóa bằng invoice_no).
     *
     * Payload:
     *   { "event": "invoice_deleted", "owner_id": 5,
     *     "invoice_ids": [1,2,3], "invoice_nos": ["13774357","13774520","13774353"] }
     */
    public void broadcastInvoiceDeleted(Long ownerId, java.util.List<Long> invoiceIds,
                                        java.util.List<String> invoiceNos) {
        try {
            if ((invoiceIds == null || invoiceIds.isEmpty())
                    && (invoiceNos == null || invoiceNos.isEmpty())) return;
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "invoice_deleted");
            event.put("owner_id", ownerId);
            if (invoiceIds != null) event.put("invoice_ids", invoiceIds);
            if (invoiceNos != null && !invoiceNos.isEmpty())
                event.put("invoice_nos", invoiceNos);
            sendToAll(om.writeValueAsString(event));
            log.info("WS invoice_deleted owner={} ids={} nos={}", ownerId, invoiceIds, invoiceNos);
        } catch (Exception e) {
            log.error("broadcastInvoiceDeleted fail", e);
        }
    }

    // ──────────────── Patch 37.63.7: ecus_progress event (WORKER → USER) ────────────────

    /**
     * Broadcast progress của ECUS automation realtime. WORKER tool POST tới
     * backend sau mỗi step → backend broadcast → USER tool lọc theo owner_id
     * → update bảng Chi tiết/Tiến độ realtime.
     *
     * Payload:
     *   { "event": "ecus_progress", "owner_id": 5, "invoice_id": 101,
     *     "invoice_no": "13774357", "step": "Nhập Hóa đơn", "pct": 45.0,
     *     "stage": "ecus_processing" }
     *
     * `stage` chỉ ra giai đoạn — UI dùng để chọn icon:
     *   "ai_extracting" | "ecus_processing" | "ecus_done" | "ecus_error"
     */
    public void broadcastEcusProgress(Long ownerId, Long invoiceId, String invoiceNo,
                                      String step, Float pct, String stage, String message) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "ecus_progress");
            if (ownerId != null) event.put("owner_id", ownerId);
            if (invoiceId != null) event.put("invoice_id", invoiceId);
            if (invoiceNo != null) event.put("invoice_no", invoiceNo);
            if (step != null) event.put("step", step);
            if (pct != null) event.put("pct", pct);
            if (stage != null) event.put("stage", stage);
            if (message != null) event.put("message", message);
            sendToAll(om.writeValueAsString(event));
        } catch (Exception e) {
            log.error("broadcastEcusProgress fail", e);
        }
    }

    // ──────────────── Patch 37.63.3: new_upload event cho WORKER tool ────────────────

    /**
     * Broadcast khi USER vừa upload folder mới.
     * - WORKER tool nhận → nếu scheduler Running + Sleeping → trigger scan sớm (reset next_scan_at).
     * - WORKER tool nếu Running + job_running = true → chỉ log (đang xử lý lô khác).
     * - WORKER tool nếu Idle (user chưa Start) → chỉ log để user biết có folder mới.
     * - USER tool (chính chủ) nhận → refetch danh sách invoice để UI hiện ngay.
     *
     * Payload:
     *   { "event": "new_upload", "owner_id": 5, "flow": "IMPORT",
     *     "invoice_ids": [101, 102], "folder_name": "LG12345..." }
     */
    public void broadcastNewUpload(Long ownerId, String flow,
                                   java.util.List<Long> invoiceIds, String folderName) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "new_upload");
            event.put("owner_id", ownerId);
            event.put("flow", flow);
            event.put("invoice_ids", invoiceIds == null ? java.util.List.of() : invoiceIds);
            event.put("folder_name", folderName);
            sendToAll(om.writeValueAsString(event));
            log.info("WS new_upload owner={} flow={} count={} folder={}",
                    ownerId, flow, invoiceIds == null ? 0 : invoiceIds.size(), folderName);
        } catch (Exception e) {
            log.error("broadcastNewUpload fail", e);
        }
    }

    /**
     * Patch 37.63.41: Broadcast khi WORKER hoàn tất 1 batch ECUS cho invoice của 1 user.
     * USER tool (chính chủ) → render popup "🏁 Hoàn tất tạo tờ khai" với stats + first_error.
     *
     * Payload:
     *   { "event": "ecus_batch_done", "owner_id": 5,
     *     "success_count": 3, "failed_count": 1, "total_ms": 125000,
     *     "first_error_invoice_no": "13774357",
     *     "first_error_message": "ECUS_VERSION_UNSUPPORTED:6.0.270" }
     */
    public void broadcastEcusBatchDone(Long ownerId, int successCount, int failedCount,
                                       String firstErrorInvoiceNo, String firstErrorMessage,
                                       Long totalMs) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "ecus_batch_done");
            event.put("owner_id", ownerId);
            event.put("success_count", successCount);
            event.put("failed_count", failedCount);
            event.put("total_ms", totalMs);
            event.put("first_error_invoice_no", firstErrorInvoiceNo);
            event.put("first_error_message", firstErrorMessage);
            sendToAll(om.writeValueAsString(event));
            log.info("WS ecus_batch_done owner={} success={} failed={} totalMs={}",
                    ownerId, successCount, failedCount, totalMs);
        } catch (Exception e) {
            log.error("broadcastEcusBatchDone fail", e);
        }
    }

    // ──────────────── HANDOFF v5 (M4): create / stop tạo tờ khai ────────────────

    /**
     * USER bấm "Tạo tờ khai" → backend đẩy WS cho WORKER tool nhận → tạo queue chạy ECUS.
     * Payload:
     *   { "event": "create_tokhai_request", "owner_id": 5, "invoice_ids": [101,102],
     *     "invoice_nos": ["13774357","13774520"] }
     */
    public void broadcastCreateTokhaiRequest(Long ownerId, java.util.List<Long> invoiceIds,
                                             java.util.List<String> invoiceNos) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "create_tokhai_request");
            event.put("owner_id", ownerId);
            event.put("invoice_ids", invoiceIds == null ? java.util.List.of() : invoiceIds);
            event.put("invoice_nos", invoiceNos == null ? java.util.List.of() : invoiceNos);
            sendToAll(om.writeValueAsString(event));
            log.info("WS create_tokhai_request owner={} count={}",
                    ownerId, invoiceIds == null ? 0 : invoiceIds.size());
        } catch (Exception e) {
            log.error("broadcastCreateTokhaiRequest fail", e);
        }
    }

    /**
     * USER bấm "Ngưng" → WORKER ngưng JOB đang chạy cho owner này.
     * Payload:
     *   { "event": "stop_tokhai", "owner_id": 5, "invoice_nos": ["13774357",...] }
     * invoice_nos có thể rỗng = ngưng toàn bộ JOB của owner.
     */
    public void broadcastStopTokhai(Long ownerId, java.util.List<String> invoiceNos) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "stop_tokhai");
            event.put("owner_id", ownerId);
            event.put("invoice_nos", invoiceNos == null ? java.util.List.of() : invoiceNos);
            sendToAll(om.writeValueAsString(event));
            log.info("WS stop_tokhai owner={} count={}",
                    ownerId, invoiceNos == null ? 0 : invoiceNos.size());
        } catch (Exception e) {
            log.error("broadcastStopTokhai fail", e);
        }
    }

    // ──────────────── HANDOFF v5 (tối ưu upload): tiến độ nạp master data ────────────────

    /**
     * Broadcast tiến độ insert/update master data để USER tool hiển thị "X/total".
     * Payload: { "event":"master_upload_progress", "owner_id":5, "succeeded":1200, "total":5000 }
     */
    public void broadcastMasterUploadProgress(Long ownerId, int done, int total) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "master_upload_progress");
            if (ownerId != null) event.put("owner_id", ownerId);
            event.put("succeeded", done);
            event.put("total", total);
            sendToAll(om.writeValueAsString(event));
        } catch (Exception e) {
            log.error("broadcastMasterUploadProgress fail", e);
        }
    }

    // ──────────────── Legacy per-invoice (deprecated — giữ cho back-compat) ────────────────

    /** @deprecated Dùng broadcastJobProgress / broadcastJobDone (v1.4+). */
    @Deprecated
    public void broadcast(String invoiceNo, String status, String errorMessage) {
        broadcastWithData(invoiceNo, status, errorMessage, null);
    }

    /** @deprecated Dùng broadcastJobDone với invoices list (v1.4+). */
    @Deprecated
    public void broadcastWithData(String invoiceNo, String status, String errorMessage, String aiDataJson) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "status_changed");
            event.put("invoice_no", invoiceNo);
            event.put("status", status);
            if (errorMessage != null) event.put("message", errorMessage);
            if (aiDataJson != null && !aiDataJson.isBlank()) {
                event.put("data", om.readTree(aiDataJson));
            }
            sendToAll(om.writeValueAsString(event));
        } catch (Exception e) {
            log.error("broadcast fail", e);
        }
    }

    // ──────────────── internal ────────────────

    private void sendToAll(String json) {
        TextMessage msg = new TextMessage(json);
        for (WebSocketSession s : sessions.values()) {
            if (!s.isOpen()) continue;
            try {
                synchronized (s) { s.sendMessage(msg); }
            } catch (IOException ex) {
                log.warn("WS send fail to {}: {}", s.getId(), ex.getMessage());
            }
        }
    }
}
