package com.ddc.reconcile.ecus;

import com.ddc.reconcile.ai.AnthropicProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Runner xử lý Anthropic Message Batches API cho ECUS.
 *
 * Patch 37.32:
 *   - buildBatchRequestItem() route theo flow:
 *       EXPORT → EcusExtractionPrompt + render main PDF to images
 *       IMPORT → EcusExtractionPromptImport + render SCI+AWB PDFs + extract DOCX text
 *   - handleResultLine() trim so_hoa_don + so_van_don (strip ALL whitespace) trước khi lưu DB.
 *   - Arrival Notice DOCX được extract text bằng Apache POI XWPFDocument (không cần
 *     LibreOffice) → nhanh hơn, chính xác hơn vì DOCX là text editable.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EcusBatchRunner {

    private final AnthropicProperties props;
    private final EcusBatchRepository batchRepo;
    private final EcusInvoiceRepository invoiceRepo;
    private final EcusWebSocketHandler wsHandler;
    // Patch 37.63: tạo notification cho user khi batch done (offline persistence).
    private final com.ddc.reconcile.notification.UserNotificationService notifSvc;
    // HANDOFF v5 (M3): build HANG NHAP/XUAT.xlsx từ dòng hàng AI + master_data.
    private final EcusXlsxBuildService xlsxBuilder;
    // HANDOFF v5 (Phase #5): OCR AWB song song với batch AI → lấy tọa độ cho reconcile.
    private final OcrClient ocrClient;
    private final ObjectMapper om = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(60))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private static final String BATCHES_ENDPOINT = "https://api.anthropic.com/v1/messages/batches";

    // ──────────────── SUBMIT ────────────────

    @Async
    public void submitAsync(Long batchId) {
        EcusBatchEntity batch = batchRepo.findById(batchId).orElse(null);
        if (batch == null) {
            log.warn("Batch id={} không tồn tại", batchId);
            return;
        }

        List<EcusInvoiceEntity> invoices;
        try {
            invoices = invoiceRepo.findByBatchId(batchId);
            if (invoices.isEmpty()) throw new RuntimeException("Batch rỗng");

            log.info("Submit batch id={} với {} invoices → Anthropic", batchId, invoices.size());

            // HANDOFF v5 (Phase #5): bắn OCR AWB SONG SONG (thread riêng) — không chặn submit AI.
            // Reconcile đọc ocr_json lúc mở; nếu OCR chưa xong/kịp thì field AWB tạm chưa có bbox.
            for (EcusInvoiceEntity inv : invoices) {
                Long invId = inv.getId();
                if ("IMPORT".equalsIgnoreCase(inv.getFlow())) {
                    // IMPORT: OCR file AWB (scan) → bbox cho reconcile.
                    Thread t = new Thread(() -> ocrClient.ocrAndStore(invId), "ocr-" + invId);
                    t.setDaemon(true);
                    t.start();
                } else {
                    // EXPORT (Cách B): OCR bundle scan → phân loại trang → bbox CARRIER + MAIN.
                    Thread t = new Thread(() -> ocrClient.ocrAndStoreExport(invId), "ocr-xk-" + invId);
                    t.setDaemon(true);
                    t.start();
                }
            }

            ArrayNode requests = om.createArrayNode();
            int renderErrors = 0;
            for (EcusInvoiceEntity inv : invoices) {
                try {
                    requests.add(buildBatchRequestItem(inv));
                    inv.setStatus("processing");
                    invoiceRepo.save(inv);
                } catch (Exception ex) {
                    log.error("Build request item fail for inv={}", inv.getInvoiceNo(), ex);
                    inv.setStatus("error");
                    inv.setErrorMessage("Render/extract lỗi: " + ex.getMessage());
                    invoiceRepo.save(inv);
                    renderErrors++;
                }
            }

            if (requests.isEmpty()) {
                throw new RuntimeException("Tất cả invoice đều fail khi render/extract");
            }

            ObjectNode body = om.createObjectNode();
            body.set("requests", requests);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(BATCHES_ENDPOINT))
                    .header("x-api-key", props.getApiKey())
                    .header("anthropic-version", "2023-06-01")
                    .header("content-type", "application/json")
                    .timeout(Duration.ofSeconds(300))
                    .POST(HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body)))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new RuntimeException("Anthropic batch submit HTTP " + resp.statusCode() + ": " + resp.body());
            }

            JsonNode root = om.readTree(resp.body());
            String anthropicBatchId = root.path("id").asText();
            String processingStatus = root.path("processing_status").asText();

            batch.setAnthropicBatchId(anthropicBatchId);
            batch.setStatus(processingStatus.equals("ended") ? "ended" : "submitted");
            batch.setSubmittedAt(Instant.now());
            batchRepo.save(batch);

            log.info("Batch submitted: id={}, anthropic_id={}, status={}",
                    batchId, anthropicBatchId, processingStatus);

            int total = invoices.size();
            wsHandler.broadcastJobProgress(
                    batchId, "submitted",
                    0, renderErrors, total,
                    "Đã gửi " + requests.size() + "/" + total + " invoice lên Anthropic"
            );

        } catch (Exception ex) {
            log.error("Batch submit fail for id={}", batchId, ex);
            batch.setStatus("failed");
            batch.setErrorMessage(ex.getMessage());
            batchRepo.save(batch);

            List<Map<String, Object>> invoicesList = new ArrayList<>();
            List<EcusInvoiceEntity> all = invoiceRepo.findByBatchId(batchId);
            for (EcusInvoiceEntity inv : all) {
                if (!"done".equals(inv.getStatus())) {
                    inv.setStatus("error");
                    inv.setErrorMessage("Batch submit fail: " + ex.getMessage());
                    invoiceRepo.save(inv);
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("invoice_no", inv.getInvoiceNo());
                m.put("status", inv.getStatus());
                if ("error".equals(inv.getStatus()) && inv.getErrorMessage() != null) {
                    m.put("message", inv.getErrorMessage());
                } else if ("done".equals(inv.getStatus()) && inv.getAiDataJson() != null) {
                    m.put("data", inv.getAiDataJson());
                }
                invoicesList.add(m);
            }
            wsHandler.broadcastJobDone(batchId, invoicesList);
        }
    }

    /**
     * Patch 37.32: Build request item theo flow.
     * EXPORT: 1 PDF merged → images + EcusExtractionPrompt.
     * IMPORT: SCI PDF images + AWB PDF images + NOTICE text + EcusExtractionPromptImport.
     */
    private ObjectNode buildBatchRequestItem(EcusInvoiceEntity inv) throws Exception {
        boolean isImport = "IMPORT".equalsIgnoreCase(inv.getFlow());

        ObjectNode params = om.createObjectNode();
        params.put("model", props.getModel());
        // HANDOFF v5 (M3): thêm trích xuất danh sách dòng hàng (items[]) → cần nhiều token
        // output hơn (2048 cũ dễ bị cắt khi invoice nhiều dòng).
        params.put("max_tokens", 8192);
        params.put("system", isImport ? EcusExtractionPromptImport.SYSTEM
                : EcusExtractionPrompt.SYSTEM);

        // tool (schema khác nhau theo flow)
        ArrayNode tools = om.createArrayNode();
        ObjectNode tool = om.createObjectNode();
        String toolName = isImport ? EcusExtractionPromptImport.TOOL_NAME
                : EcusExtractionPrompt.TOOL_NAME;
        String toolSchema = isImport ? EcusExtractionPromptImport.TOOL_SCHEMA_JSON
                : EcusExtractionPrompt.TOOL_SCHEMA_JSON;
        tool.put("name", toolName);
        tool.put("description", "Emit extracted ECUS fields");
        tool.set("input_schema", om.readTree(toolSchema));
        tools.add(tool);
        params.set("tools", tools);

        ObjectNode toolChoice = om.createObjectNode();
        toolChoice.put("type", "tool");
        toolChoice.put("name", toolName);
        params.set("tool_choice", toolChoice);

        // messages
        ArrayNode messages = om.createArrayNode();
        ObjectNode userMsg = om.createObjectNode();
        userMsg.put("role", "user");
        ArrayNode content = om.createArrayNode();

        if (isImport) {
            buildImportContent(content, inv);
        } else {
            buildExportContent(content, inv);
        }

        userMsg.set("content", content);
        messages.add(userMsg);
        params.set("messages", messages);

        ObjectNode item = om.createObjectNode();
        item.put("custom_id", inv.getBatchCustomId());
        item.set("params", params);
        return item;
    }

    private void buildExportContent(ArrayNode content, EcusInvoiceEntity inv) throws Exception {
        ObjectNode instr = om.createObjectNode();
        instr.put("type", "text");
        instr.put("text", EcusExtractionPrompt.USER_INSTRUCTIONS);
        content.add(instr);

        List<String> images = renderPdfToBase64Png(Path.of(inv.getPdfStoredPath()));
        if (images.isEmpty()) throw new RuntimeException("PDF rỗng");
        for (String b64 : images) addImageBlock(content, b64);
    }

    /**
     * IMPORT content layout:
     *   1. Instructions text + ma_loai_hinh hint
     *   2. "=== A. Commercial Invoice (SCI) ===" + SCI PDF images
     *   3. "=== B. Airway Bill (AWB) ===" + AWB PDF images  (nếu có)
     *   4. "=== C. Arrival Notice (text) ===" + plaintext extracted từ DOCX  (nếu có)
     */
    private void buildImportContent(ArrayNode content, EcusInvoiceEntity inv) throws Exception {
        // 1) Instructions + hint
        StringBuilder instrText = new StringBuilder(EcusExtractionPromptImport.USER_INSTRUCTIONS);
        if (inv.getMaLoaiHinh() != null && !inv.getMaLoaiHinh().isBlank()) {
            instrText.append("\n\nHINT: Mã loại hình cho invoice này đã được xác định từ tên file xlsx = ")
                    .append(inv.getMaLoaiHinh())
                    .append(" (Rust sẽ dùng giá trị này trực tiếp; bạn không cần extract).");
        }
        addTextBlock(content, instrText.toString());

        // 2) SCI (main pdf)
        addTextBlock(content, "\n=== A. Commercial Invoice (SCI) ===");
        List<String> sciImgs = renderPdfToBase64Png(Path.of(inv.getPdfStoredPath()));
        if (sciImgs.isEmpty()) throw new RuntimeException("SCI PDF rỗng");
        for (String b64 : sciImgs) addImageBlock(content, b64);

        // 3) Extras: AWB (pdf→images) + NOTICE (docx→text)
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            JsonNode extras = om.readTree(inv.getExtraFilesJson());
            if (extras.isArray()) {
                // AWB trước, NOTICE sau (theo thứ tự prompt liệt kê)
                for (JsonNode ef : extras) {
                    String role = ef.path("role").asText("");
                    String path = ef.path("path").asText("");
                    if (path.isBlank()) continue;
                    if ("AWB".equalsIgnoreCase(role)) {
                        addTextBlock(content, "\n=== B. Airway Bill (AWB) ===");
                        try {
                            List<String> awbImgs = renderPdfToBase64Png(Path.of(path));
                            for (String b64 : awbImgs) addImageBlock(content, b64);
                        } catch (Exception e) {
                            addTextBlock(content, "(AWB render fail: " + e.getMessage() + ")");
                            log.warn("IMPORT inv={} AWB render fail: {}", inv.getInvoiceNo(), e.getMessage());
                        }
                    }
                }
                for (JsonNode ef : extras) {
                    String role = ef.path("role").asText("");
                    String path = ef.path("path").asText("");
                    if (path.isBlank()) continue;
                    if ("NOTICE".equalsIgnoreCase(role)) {
                        addTextBlock(content, "\n=== C. Arrival Notice (text) ===");
                        String text = extractDocLikeText(Path.of(path));
                        if (text.isBlank()) text = "(no text extracted)";
                        addTextBlock(content, text);
                    }
                }
            }
        } else {
            addTextBlock(content, "\n(Không có file AWB / Arrival Notice — extract từ SCI thôi.)");
        }
    }

    private void addTextBlock(ArrayNode content, String text) {
        ObjectNode n = om.createObjectNode();
        n.put("type", "text");
        n.put("text", text);
        content.add(n);
    }

    private void addImageBlock(ArrayNode content, String base64Png) {
        ObjectNode img = om.createObjectNode();
        img.put("type", "image");
        ObjectNode src = om.createObjectNode();
        src.put("type", "base64");
        src.put("media_type", "image/png");
        src.put("data", base64Png);
        img.set("source", src);
        content.add(img);
    }

    // ──────────────── POLL (every 20s) ────────────────

    @Scheduled(fixedDelay = 20_000, initialDelay = 10_000)
    public void pollScheduled() {
        List<EcusBatchEntity> active = batchRepo.findByStatusIn(List.of("submitted", "in_progress"));
        if (active.isEmpty()) return;
        for (EcusBatchEntity batch : active) {
            try { pollOne(batch); }
            catch (Exception ex) { log.error("Poll batch id={} fail", batch.getId(), ex); }
        }
    }

    private void pollOne(EcusBatchEntity batch) throws Exception {
        if (batch.getAnthropicBatchId() == null) return;

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BATCHES_ENDPOINT + "/" + batch.getAnthropicBatchId()))
                .header("x-api-key", props.getApiKey())
                .header("anthropic-version", "2023-06-01")
                .timeout(Duration.ofSeconds(30))
                .GET().build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            log.warn("Poll batch {} HTTP {}: {}", batch.getAnthropicBatchId(), resp.statusCode(), resp.body());
            return;
        }

        JsonNode root = om.readTree(resp.body());
        String processingStatus = root.path("processing_status").asText();
        JsonNode counts = root.path("request_counts");
        int succeeded = counts.path("succeeded").asInt(0);
        int errored = counts.path("errored").asInt(0)
                + counts.path("canceled").asInt(0)
                + counts.path("expired").asInt(0);
        int total = succeeded + errored + counts.path("processing").asInt(0);
        if (total == 0) total = invoiceRepo.findByBatchId(batch.getId()).size();

        batch.setSucceededCount(succeeded);
        batch.setErroredCount(errored);

        if ("in_progress".equals(processingStatus)) {
            batch.setStatus("in_progress");
            batchRepo.save(batch);
            wsHandler.broadcastJobProgress(batch.getId(), "in_progress", succeeded, errored, total, null);
            return;
        }

        if ("ended".equals(processingStatus)) {
            String resultsUrl = root.path("results_url").asText(null);
            batch.setResultsUrl(resultsUrl);
            batch.setEndedAt(Instant.now());
            batch.setStatus("ended");
            batchRepo.save(batch);

            if (resultsUrl != null && !resultsUrl.isBlank()) {
                processResults(batch, resultsUrl);
                batch.setStatus("processed");
                batchRepo.save(batch);
            } else {
                log.warn("Batch {} ended nhưng không có results_url", batch.getAnthropicBatchId());
                emitJobDone(batch.getId(), "Batch ended không có results_url");
            }
        }
    }

    // ──────────────── PROCESS RESULTS (JSONL) ────────────────

    private void processResults(EcusBatchEntity batch, String resultsUrl) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(resultsUrl))
                .header("x-api-key", props.getApiKey())
                .header("anthropic-version", "2023-06-01")
                .timeout(Duration.ofSeconds(180))
                .GET().build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Download results HTTP " + resp.statusCode() + ": " + resp.body());
        }

        String body = resp.body();
        int line = 0;
        for (String rawLine : body.split("\n")) {
            if (rawLine.isBlank()) continue;
            line++;
            try { handleResultLine(rawLine); }
            catch (Exception ex) { log.error("Parse result line {} fail: {}", line, ex.getMessage()); }
        }
        log.info("Processed {} result lines for batch {}", line, batch.getAnthropicBatchId());
        emitJobDone(batch.getId(), null);
    }

    /**
     * Patch 37.37: Gửi POST /v1/messages/batches/{id}/cancel lên Anthropic.
     * Fire-and-forget: log lỗi nhưng không throw (tránh fail cancel request từ tool).
     * Anthropic sẽ transition batch sang "canceling" rồi "canceled"; poll loop sẽ
     * xử lý tiếp (có thể vẫn có partial results từ các request đã succeed trước cancel).
     */
    public void cancelAnthropicBatch(EcusBatchEntity batch) {
        if (batch.getAnthropicBatchId() == null) {
            log.warn("Cancel: batch id={} chưa có anthropic_batch_id (chưa submit)", batch.getId());
            return;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(BATCHES_ENDPOINT + "/" + batch.getAnthropicBatchId() + "/cancel"))
                    .header("x-api-key", props.getApiKey())
                    .header("anthropic-version", "2023-06-01")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                log.info("🛑 Anthropic cancel OK batch={} anthropic_id={}",
                        batch.getId(), batch.getAnthropicBatchId());
            } else {
                // 404 nếu batch đã kết thúc; 409 nếu đã canceling — vẫn log warn, không throw
                log.warn("Anthropic cancel HTTP {}: {}", resp.statusCode(), resp.body());
            }
        } catch (Exception e) {
            log.warn("Anthropic cancel fail (fire-and-forget): {}", e.getMessage());
        }
    }

    /** Patch 37.37: Expose emitJobDone cho EcusBatchService.cancelBatch gọi sau khi mark invoices error. */
    public void emitJobDonePublic(Long batchId) {
        emitJobDone(batchId, null);
    }

    private void emitJobDone(Long batchId, String extraMessageForUnknown) {
        List<EcusInvoiceEntity> all = invoiceRepo.findByBatchId(batchId);
        List<Map<String, Object>> invoicesList = new ArrayList<>(all.size());
        // Patch 37.63: Group theo owner để tạo notification mỗi user.
        Map<Long, List<EcusInvoiceEntity>> byOwner = new LinkedHashMap<>();

        for (EcusInvoiceEntity inv : all) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("invoice_no", inv.getInvoiceNo());
            // Patch 37.63: owner_id gắn vào từng item → USER tool filter local
            if (inv.getOwnerId() != null) m.put("owner_id", inv.getOwnerId());

            String st = inv.getStatus();
            if (!"done".equals(st) && !"error".equals(st)) {
                if (extraMessageForUnknown != null) {
                    inv.setStatus("error");
                    inv.setErrorMessage(extraMessageForUnknown);
                    invoiceRepo.save(inv);
                    st = "error";
                }
            }
            m.put("status", st);

            if ("done".equals(st) && inv.getAiDataJson() != null) {
                m.put("data", inv.getAiDataJson());
            } else if ("error".equals(st) && inv.getErrorMessage() != null) {
                m.put("message", inv.getErrorMessage());
            }
            invoicesList.add(m);

            if (inv.getOwnerId() != null) {
                byOwner.computeIfAbsent(inv.getOwnerId(), k -> new ArrayList<>()).add(inv);
            }
        }

        // Nếu batch thuộc 1 user duy nhất → gắn ownerId vào event để USER tool filter nhanh.
        Long singleOwner = byOwner.size() == 1 ? byOwner.keySet().iterator().next() : null;
        wsHandler.broadcastJobDone(batchId, singleOwner, invoicesList);

        // Patch 37.63: Lưu notification cho từng user (để lần sau login thấy nếu offline).
        for (Map.Entry<Long, List<EcusInvoiceEntity>> e : byOwner.entrySet()) {
            Long userId = e.getKey();
            List<EcusInvoiceEntity> invs = e.getValue();
            int succ = 0, err = 0, warn = 0;
            List<Long> ids = new ArrayList<>(invs.size());
            for (EcusInvoiceEntity inv : invs) {
                ids.add(inv.getId());
                String st = inv.getStatus();
                // Patch 37.63.43: "ready" = AI xong thành công (chờ WORKER tạo tờ khai).
                // "done" = sau khi WORKER tạo tờ khai. Cả 2 đều tính succ ở notification
                // "AI trích xuất xong" (trước đó chỉ đếm done → luôn hiện 0 hồ sơ).
                if ("ready".equals(st) || "done".equals(st)) succ++;
                else if ("error".equals(st)) err++;
                else if ("warning".equals(st)) warn++;
            }
            try {
                notifSvc.createBatchDone(userId, batchId, succ, err, warn, ids);
            } catch (Exception ex) {
                log.warn("Create notification fail user={} batch={}: {}",
                        userId, batchId, ex.getMessage());
            }
        }
    }

    private void handleResultLine(String jsonLine) throws Exception {
        JsonNode root = om.readTree(jsonLine);
        String customId = root.path("custom_id").asText();
        EcusInvoiceEntity inv = invoiceRepo.findByBatchCustomId(customId).orElse(null);
        if (inv == null) {
            // HANDOFF v5: custom_id nhúng dataVersion ("inv-{id}-v{n}"). Nếu invoice đã bị
            // GHI ĐÈ (user upload lại folder) → dataVersion tăng → batchCustomId mới. Kết quả
            // batch của lần upload CŨ trả về với custom_id version cũ sẽ KHÔNG match → DISCARD
            // (đúng ý: data folder cũ không được cập nhật cho invoice đã ghi đè).
            log.warn("DISCARD kết quả batch custom_id={} — invoice đã ghi đè (version mới) "
                    + "hoặc đã xóa. Bỏ qua, không cập nhật data.", customId);
            return;
        }

        JsonNode result = root.path("result");
        String type = result.path("type").asText();

        if (!"succeeded".equals(type)) {
            String err = result.path("error").path("message").asText("Batch item failed: " + type);
            inv.setStatus("error");
            inv.setErrorMessage(err);
            invoiceRepo.save(inv);
            return;
        }

        JsonNode message = result.path("message");
        JsonNode blocks = message.path("content");
        if (!blocks.isArray()) throw new RuntimeException("Response không có content array");

        EcusExportDto dto = null;
        for (JsonNode block : blocks) {
            if ("tool_use".equals(block.path("type").asText())) {
                JsonNode input = block.get("input");
                dto = om.treeToValue(input, EcusExportDto.class);
                break;
            }
        }

        if (dto == null) throw new RuntimeException("Không có tool_use block trong response");

        // ───── Patch 37.32: TRIM so_hoa_don + so_van_don TRƯỚC KHI LƯU DB ─────
        // User spec: "trim HẾT khoảng trắng" → strip ALL whitespace (not just leading/trailing).
        if (dto.getSo_hoa_don() != null) {
            dto.setSo_hoa_don(stripAllWhitespace(dto.getSo_hoa_don()));
        }
        if (dto.getSo_van_don() != null) {
            dto.setSo_van_don(stripAllWhitespace(dto.getSo_van_don()));
        }

        // Patch 37.32: Echo ma_loai_hinh từ entity → DTO (AI không extract field này)
        if ("IMPORT".equalsIgnoreCase(inv.getFlow()) && inv.getMaLoaiHinh() != null) {
            dto.setMa_loai_hinh(inv.getMaLoaiHinh());
        }

        // Validate invoice_no khớp tên file
        String tentative = inv.getInvoiceNo();
        if (dto.getInvoice_no() == null || dto.getInvoice_no().isBlank()) {
            dto.setInvoice_no(tentative);
        } else {
            // Trim invoice_no cả 2 bên để so sánh an toàn
            String aiNo = dto.getInvoice_no().trim();
            if (!aiNo.equalsIgnoreCase(tentative)) {
                // Với IMPORT, SCI invoice number ("13770432") KHÁC với tên file "B13770432"
                // (có prefix "B") — accept nếu AI number là substring/suffix của tentative.
                boolean importMatch = "IMPORT".equalsIgnoreCase(inv.getFlow())
                        && (tentative.toUpperCase().endsWith(aiNo.toUpperCase())
                        || aiNo.toUpperCase().endsWith(tentative.toUpperCase()));
                if (!importMatch) {
                    String err = String.format(
                            "Số hóa đơn AI đọc (%s) KHÁC tên file (%s)",
                            dto.getInvoice_no(), tentative);
                    inv.setStatus("error");
                    inv.setErrorMessage(err);
                    invoiceRepo.save(inv);
                    return;
                }
                // Match → keep AI's invoice_no as source of truth for data lookups
                dto.setInvoice_no(tentative); // nhưng key vẫn là tentative để Rust tra đúng
            } else {
                dto.setInvoice_no(tentative);
            }
        }

        String aiJson = om.writeValueAsString(dto);
        inv.setAiDataJson(aiJson);

        // ───── HANDOFF v5 (M3 — B-M3-4/5/6): build HANG NHAP/XUAT.xlsx ngay sau AI ─────
        // Lookup master_data theo flow; thiếu HS code → mark invoice error, KHÔNG build.
        EcusXlsxBuildService.BuildResult br = xlsxBuilder.build(inv, dto);
        if (!br.ok()) {
            inv.setStatus("error");
            inv.setErrorMessage(br.error());
            inv.setProcessedAt(Instant.now());
            invoiceRepo.save(inv);
            log.warn("Invoice {} không build được xlsx: {}", inv.getInvoiceNo(), br.error());
            return;
        }
        inv.setXlsxStoredPath(br.xlsxPath());

        // Patch 37.63.16: AI xong = "ready" (CHƯA phải "done"). "done" chỉ dùng khi
        // WORKER chạy ECUS automation xong + có số tờ khai. Trước đây dùng "done" cho
        // AI xong gây hiểu nhầm UI hiển thị "Đã tạo tờ khai thành công" ngay sau AI.
        inv.setStatus("ready");
        inv.setProcessedAt(Instant.now());
        invoiceRepo.save(inv);
    }

    /** Patch 37.32: Strip ALL whitespace (not just trim). "126 692 177 3" → "1266921773". */
    private static String stripAllWhitespace(String s) {
        if (s == null) return null;
        return s.replaceAll("\\s+", "");
    }

    // ──────────────── Render / Extract ────────────────

    private List<String> renderPdfToBase64Png(Path pdf) throws Exception {
        List<String> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            PDFRenderer r = new PDFRenderer(doc);
            int n = doc.getNumberOfPages();
            for (int i = 0; i < n; i++) {
                BufferedImage img = r.renderImageWithDPI(i, 150, ImageType.RGB);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(img, "png", baos);
                out.add(Base64.getEncoder().encodeToString(baos.toByteArray()));
            }
        }
        return out;
    }

    /**
     * Patch 37.32: Extract text từ file DOCX / DOC / PDF (Arrival Notice).
     * DOCX: Apache POI XWPFDocument (paragraphs + tables cell-by-cell).
     * PDF:  PDFBox text extraction (fallback cho các notice ở dạng PDF).
     * DOC:  không support (DOC binary cần POI HWPF — ít gặp trong practice).
     */
    private String extractDocLikeText(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        try {
            if (name.endsWith(".docx")) {
                return extractDocxText(file);
            } else if (name.endsWith(".pdf")) {
                return extractPdfText(file);
            } else if (name.endsWith(".doc")) {
                log.warn("Arrival notice .doc (legacy binary) không được hỗ trợ: {}", file);
                return "(unsupported .doc format — please re-save as .docx)";
            } else {
                log.warn("Unknown notice extension: {}", file);
                return "(unsupported file type)";
            }
        } catch (Exception e) {
            log.error("Extract notice text fail: {}", file, e);
            return "(extract fail: " + e.getMessage() + ")";
        }
    }

    private String extractDocxText(Path file) throws Exception {
        StringBuilder sb = new StringBuilder(4096);
        try (InputStream is = Files.newInputStream(file);
             XWPFDocument doc = new XWPFDocument(is)) {
            // Paragraphs (theo thứ tự trong body)
            for (XWPFParagraph p : doc.getParagraphs()) {
                String t = p.getText();
                if (t != null && !t.isBlank()) sb.append(t.trim()).append('\n');
            }
            // Tables (Arrival Notice chứa bảng chính với key-value)
            for (XWPFTable tbl : doc.getTables()) {
                sb.append("\n[TABLE]\n");
                for (XWPFTableRow row : tbl.getRows()) {
                    List<String> cells = new ArrayList<>();
                    for (XWPFTableCell cell : row.getTableCells()) {
                        String ct = cell.getText();
                        cells.add(ct == null ? "" : ct.replaceAll("\\s+", " ").trim());
                    }
                    sb.append(String.join(" | ", cells)).append('\n');
                }
                sb.append("[/TABLE]\n");
            }
        }
        return sb.toString();
    }

    private String extractPdfText(Path file) throws Exception {
        try (PDDocument doc = Loader.loadPDF(file.toFile())) {
            org.apache.pdfbox.text.PDFTextStripper stripper = new org.apache.pdfbox.text.PDFTextStripper();
            return stripper.getText(doc);
        }
    }
}
