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
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Runner xử lý Anthropic Message Batches API cho ECUS.
 *
 * ──────────────── v1.4 JOB-based WS architecture ────────────────
 *
 * KHÔNG broadcast per-invoice nữa. Chỉ broadcast:
 *   - job_progress (stage=submitted) — ngay sau khi gửi lên Anthropic
 *   - job_progress (stage=in_progress, succeeded, errored) — mỗi lần poll
 *   - job_done (invoices[] đầy đủ data) — khi batch kết thúc (succeed hoặc fail)
 *
 * Tool subscribe BY batch_id, nhận SINGLE job_done event → save tất cả.
 *
 * Nếu batch submit FAIL (trước khi Anthropic nhận) → vẫn gửi job_done với
 * list tất cả invoice status="error" để tool reset UI (unstick processing state).
 *
 * ──────────────── Flow ────────────────
 *  1. submitAsync(batchId)
 *      - Load batch + invoices (by batchId)
 *      - Render từng PDF → base64 PNG list
 *      - Build request: 1 Messages request / invoice, custom_id = "inv-{id}"
 *      - POST /v1/messages/batches → nhận msgbatch_id
 *      - Update batch.status = submitted, batch.anthropicBatchId = ...
 *      - Broadcast job_progress stage=submitted
 *      - Nếu fail: broadcast job_done với toàn bộ invoice error
 *
 *  2. pollScheduled() (chạy mỗi 20s)
 *      - findByStatusIn(["submitted","in_progress"])
 *      - Với mỗi batch: GET /v1/messages/batches/{id} → check processing_status
 *      - Broadcast job_progress stage=in_progress sau mỗi poll
 *      - Khi ended → gọi processResults()
 *
 *  3. processResults(batch)
 *      - GET {results_url} (JSONL)
 *      - Từng line: parse custom_id → tìm invoice, parse tool_use output → save
 *      - KHÔNG broadcast per-invoice ở đây
 *      - Cuối cùng: broadcast SINGLE job_done với toàn bộ invoices list
 *
 * ──────────────── HTTP client (Bug 2 fix) ────────────────
 * ÉP HTTP/1.1 vì batch request body có thể lên tới 30-50MB (14 PDF × base64 PNG
 * 150dpi). HTTP/2 stream bị server reset với "RST_STREAM: Protocol error" khi
 * body quá to.
 *
 * Cost: Anthropic Batch API = 50% rẻ hơn sync Messages API.
 * Latency: thường vài phút, max 24h.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EcusBatchRunner {

    private final AnthropicProperties props;
    private final EcusBatchRepository batchRepo;
    private final EcusInvoiceRepository invoiceRepo;
    private final EcusWebSocketHandler wsHandler;
    private final ObjectMapper om = new ObjectMapper();

    /**
     * HTTP/1.1 is mandatory: large multipart batch bodies (~30-50MB) make
     * Java HttpClient's default HTTP/2 implementation throw
     * `IOException: Received RST_STREAM: Protocol error` on upload.
     */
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
            if (invoices.isEmpty()) {
                throw new RuntimeException("Batch rỗng");
            }

            log.info("Submit batch id={} với {} invoices → Anthropic", batchId, invoices.size());

            ArrayNode requests = om.createArrayNode();
            int renderErrors = 0;
            for (EcusInvoiceEntity inv : invoices) {
                try {
                    requests.add(buildBatchRequestItem(inv));
                    inv.setStatus("processing");
                    invoiceRepo.save(inv);
                    // NOTE: KHÔNG broadcast per-invoice (v1.4) — job_progress ở dưới sẽ cover
                } catch (Exception ex) {
                    log.error("Build request item fail for inv={}", inv.getInvoiceNo(), ex);
                    inv.setStatus("error");
                    inv.setErrorMessage("Render PDF lỗi: " + ex.getMessage());
                    invoiceRepo.save(inv);
                    renderErrors++;
                }
            }

            if (requests.isEmpty()) {
                throw new RuntimeException("Tất cả invoice đều fail khi render PDF");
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

            // Broadcast JOB-level "submitted" event
            int total = invoices.size();
            wsHandler.broadcastJobProgress(
                    batchId, "submitted",
                    0, renderErrors, total,
                    "Đã gửi " + requests.size() + "/" + total + " PDF lên Anthropic"
            );

        } catch (Exception ex) {
            log.error("Batch submit fail for id={}", batchId, ex);
            batch.setStatus("failed");
            batch.setErrorMessage(ex.getMessage());
            batchRepo.save(batch);

            // Mark all non-done invoices error + build list cho job_done
            // (KHÔNG broadcast per-invoice nữa — Bug 1 fix)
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

            // SINGLE job_done event để tool reset state cho tất cả invoice bị kẹt
            wsHandler.broadcastJobDone(batchId, invoicesList);
        }
    }

    /** Build 1 item cho batch requests array */
    private ObjectNode buildBatchRequestItem(EcusInvoiceEntity inv) throws Exception {
        List<String> images = renderPdfToBase64Png(Path.of(inv.getPdfStoredPath()));
        if (images.isEmpty()) throw new RuntimeException("PDF rỗng");

        ObjectNode params = om.createObjectNode();
        params.put("model", props.getModel());
        params.put("max_tokens", 2048);
        params.put("system", EcusExtractionPrompt.SYSTEM);

        // tools
        ArrayNode tools = om.createArrayNode();
        ObjectNode tool = om.createObjectNode();
        tool.put("name", EcusExtractionPrompt.TOOL_NAME);
        tool.put("description", "Emit extracted ECUS fields");
        tool.set("input_schema", om.readTree(EcusExtractionPrompt.TOOL_SCHEMA_JSON));
        tools.add(tool);
        params.set("tools", tools);

        ObjectNode toolChoice = om.createObjectNode();
        toolChoice.put("type", "tool");
        toolChoice.put("name", EcusExtractionPrompt.TOOL_NAME);
        params.set("tool_choice", toolChoice);

        // messages
        ArrayNode messages = om.createArrayNode();
        ObjectNode userMsg = om.createObjectNode();
        userMsg.put("role", "user");
        ArrayNode content = om.createArrayNode();
        ObjectNode instr = om.createObjectNode();
        instr.put("type", "text");
        instr.put("text", EcusExtractionPrompt.USER_INSTRUCTIONS);
        content.add(instr);
        for (String b64 : images) {
            ObjectNode img = om.createObjectNode();
            img.put("type", "image");
            ObjectNode src = om.createObjectNode();
            src.put("type", "base64");
            src.put("media_type", "image/png");
            src.put("data", b64);
            img.set("source", src);
            content.add(img);
        }
        userMsg.set("content", content);
        messages.add(userMsg);
        params.set("messages", messages);

        ObjectNode item = om.createObjectNode();
        item.put("custom_id", inv.getBatchCustomId());
        item.set("params", params);
        return item;
    }

    // ──────────────── POLL (every 20s) ────────────────

    @Scheduled(fixedDelay = 20_000, initialDelay = 10_000)
    public void pollScheduled() {
        List<EcusBatchEntity> active = batchRepo.findByStatusIn(List.of("submitted", "in_progress"));
        if (active.isEmpty()) return;

        for (EcusBatchEntity batch : active) {
            try {
                pollOne(batch);
            } catch (Exception ex) {
                log.error("Poll batch id={} fail", batch.getId(), ex);
            }
        }
    }

    private void pollOne(EcusBatchEntity batch) throws Exception {
        if (batch.getAnthropicBatchId() == null) return;

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BATCHES_ENDPOINT + "/" + batch.getAnthropicBatchId()))
                .header("x-api-key", props.getApiKey())
                .header("anthropic-version", "2023-06-01")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();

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
        int total = succeeded + errored
                + counts.path("processing").asInt(0);
        // Fallback: nếu Anthropic chưa trả `processing`, dùng DB count
        if (total == 0) {
            total = invoiceRepo.findByBatchId(batch.getId()).size();
        }

        batch.setSucceededCount(succeeded);
        batch.setErroredCount(errored);

        if ("in_progress".equals(processingStatus)) {
            batch.setStatus("in_progress");
            batchRepo.save(batch);
            wsHandler.broadcastJobProgress(
                    batch.getId(), "in_progress",
                    succeeded, errored, total, null
            );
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
                // Vẫn gửi job_done để unstick tool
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
                .GET()
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Download results HTTP " + resp.statusCode() + ": " + resp.body());
        }

        String body = resp.body();
        int line = 0;
        for (String rawLine : body.split("\n")) {
            if (rawLine.isBlank()) continue;
            line++;
            try {
                handleResultLine(rawLine);
            } catch (Exception ex) {
                log.error("Parse result line {} fail: {}", line, ex.getMessage());
            }
        }
        log.info("Processed {} result lines for batch {}", line, batch.getAnthropicBatchId());

        // SINGLE job_done event cho toàn batch (sau khi tất cả invoice đã lưu DB)
        emitJobDone(batch.getId(), null);
    }

    /**
     * Load toàn bộ invoices của batch từ DB → emit job_done event.
     * Dùng chung cho cả happy-path và các path lỗi (no results_url, etc).
     */
    private void emitJobDone(Long batchId, String extraMessageForUnknown) {
        List<EcusInvoiceEntity> all = invoiceRepo.findByBatchId(batchId);
        List<Map<String, Object>> invoicesList = new ArrayList<>(all.size());
        for (EcusInvoiceEntity inv : all) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("invoice_no", inv.getInvoiceNo());

            String st = inv.getStatus();
            if (!"done".equals(st) && !"error".equals(st)) {
                // Invoice còn kẹt "processing" / "queued" — force error để unstick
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
        }
        wsHandler.broadcastJobDone(batchId, invoicesList);
    }

    private void handleResultLine(String jsonLine) throws Exception {
        JsonNode root = om.readTree(jsonLine);
        String customId = root.path("custom_id").asText();
        EcusInvoiceEntity inv = invoiceRepo.findByBatchCustomId(customId).orElse(null);
        if (inv == null) {
            log.warn("Không tìm thấy invoice với custom_id={}", customId);
            return;
        }

        JsonNode result = root.path("result");
        String type = result.path("type").asText();

        if (!"succeeded".equals(type)) {
            String err = result.path("error").path("message").asText("Batch item failed: " + type);
            inv.setStatus("error");
            inv.setErrorMessage(err);
            invoiceRepo.save(inv);
            // NOTE: KHÔNG broadcast per-invoice (v1.4) — job_done sẽ cover
            return;
        }

        JsonNode message = result.path("message");
        JsonNode blocks = message.path("content");
        if (!blocks.isArray()) {
            throw new RuntimeException("Response không có content array");
        }

        EcusExportDto dto = null;
        for (JsonNode block : blocks) {
            if ("tool_use".equals(block.path("type").asText())) {
                JsonNode input = block.get("input");
                dto = om.treeToValue(input, EcusExportDto.class);
                break;
            }
        }

        if (dto == null) {
            throw new RuntimeException("Không có tool_use block trong response");
        }

        // Validate invoice_no khớp tên file
        String tentative = inv.getInvoiceNo();
        if (dto.getInvoice_no() == null || dto.getInvoice_no().isBlank()) {
            dto.setInvoice_no(tentative);
        } else if (!dto.getInvoice_no().equals(tentative)) {
            String err = String.format(
                    "Số hóa đơn AI đọc (%s) KHÁC tên file PDF (%s)",
                    dto.getInvoice_no(), tentative
            );
            inv.setStatus("error");
            inv.setErrorMessage(err);
            invoiceRepo.save(inv);
            // NOTE: KHÔNG broadcast per-invoice (v1.4) — job_done sẽ cover
            return;
        }

        String aiJson = om.writeValueAsString(dto);
        inv.setAiDataJson(aiJson);
        inv.setStatus("done");
        inv.setProcessedAt(Instant.now());
        invoiceRepo.save(inv);
        // NOTE: KHÔNG broadcast per-invoice (v1.4) — job_done sẽ cover với data đầy đủ
    }

    // ──────────────── PDF render ────────────────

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
}
