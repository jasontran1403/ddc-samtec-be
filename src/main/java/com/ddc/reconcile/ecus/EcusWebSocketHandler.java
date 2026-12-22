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
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "job_progress");
            event.put("batch_id", batchId);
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
