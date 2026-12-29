package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * HANDOFF v5 (Phase #5) — Client gọi PaddleOCR service (chạy trên Mac mini M4) để lấy
 * TEXT + TỌA ĐỘ cho AWB (bản scan, không có text-layer). SCI/Notice có text-layer → KHÔNG
 * cần OCR (đã dùng EcusSciParser / PdfWordIndex). Vì vậy client CHỈ gửi file AWB.
 *
 * Kết quả lưu ở cột ocr_json của invoice dạng:  { "AWB": { "width":.., "height":.., "words":[..] } }
 * Reconcile đọc cột này dựng {@link OcrWordIndex} để fuzzy-match giá trị AI → bbox.
 *
 * Gọi KHÔNG chặn luồng AI: fire ở thread riêng, lỗi chỉ log (reconcile vẫn chạy, chỉ là
 * field AWB chưa định vị được).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OcrClient {

    private final EcusInvoiceRepository invoiceRepo;
    private final ObjectMapper om;

    @Value("${ocr.service-url:http://192.168.100.79:8077}")
    private String serviceUrl;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** Gọi OCR cho AWB của 1 invoice IMPORT rồi lưu ocr_json. An toàn với mọi lỗi. */
    public void ocrAndStore(Long invoiceId) {
        try {
            EcusInvoiceEntity inv = invoiceRepo.findById(invoiceId).orElse(null);
            if (inv == null || !"IMPORT".equalsIgnoreCase(inv.getFlow())) return;
            Path awb = resolveAwb(inv);
            if (awb == null || !Files.exists(awb)) {
                log.info("OCR skip inv={}: không có file AWB", inv.getInvoiceNo());
                return;
            }
            byte[] file = Files.readAllBytes(awb);
            String fname = inv.getInvoiceNo() + "/AWB.pdf"; // folder=invoiceNo, name=AWB.pdf

            String boundary = "----ocr" + System.nanoTime();
            byte[] body = multipartBody(boundary, "files", fname, file);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(serviceUrl.replaceAll("/+$", "") + "/ocr?with_image=1")) // kèm ảnh để preview khớp
                    .header("content-type", "multipart/form-data; boundary=" + boundary)
                    .timeout(Duration.ofMinutes(5)) // OCR blocking, scan có thể lâu
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("OCR service HTTP {} inv={}: {}", resp.statusCode(), inv.getInvoiceNo(),
                        resp.body() == null ? "" : resp.body().substring(0, Math.min(200, resp.body().length())));
                return;
            }

            JsonNode root = om.readTree(resp.body());
            JsonNode files = root.path("result").path("folders").path(inv.getInvoiceNo()).path("files");
            JsonNode awbNode = files.path("AWB.pdf");
            JsonNode pages = awbNode.path("pages");
            if (!pages.isArray() || pages.isEmpty()) {
                log.warn("OCR inv={}: response không có pages", inv.getInvoiceNo());
                return;
            }
            JsonNode page0 = pages.get(0);
            ObjectNode docNode = om.createObjectNode();
            docNode.put("width", page0.path("width").asInt());
            docNode.put("height", page0.path("height").asInt());
            docNode.set("words", page0.path("words"));
            // Lưu ẢNH OCR (đã xoay đúng chiều) cạnh file AWB → reconcile hiển thị ảnh này cho
            // AWB scan nên box_norm khớp mọi hướng (không dùng PDFBox render nữa).
            String b64 = page0.path("image_b64").asText("");
            if (!b64.isBlank()) {
                try {
                    byte[] png = java.util.Base64.getDecoder().decode(b64);
                    Path imgPath = awb.resolveSibling(stem(awb) + ".ocr.png");
                    Files.write(imgPath, png);
                    docNode.put("image_file", imgPath.toString());
                } catch (Exception ex) {
                    log.warn("OCR inv={} lưu ảnh AWB fail: {}", inv.getInvoiceNo(), ex.getMessage());
                }
            }
            ObjectNode ocr = om.createObjectNode();
            ocr.set("AWB", docNode);

            // CHỈ update cột ocr_json (KHÔNG save cả entity) → tránh ghi đè ngược status
            // "ready" mà handleResultLine đã set trong lúc OCR chạy nền. (Bug NK kẹt "đang xử lý".)
            invoiceRepo.updateOcrJson(inv.getId(), om.writeValueAsString(ocr));
            log.info("OCR inv={} AWB → {} vùng, đã lưu ocr_json", inv.getInvoiceNo(), page0.path("words").size());
        } catch (Exception e) {
            log.warn("OCR inv_id={} lỗi: {}", invoiceId, e.getMessage());
        }
    }

    /**
     * CÁCH B (xuất khẩu) — Gửi CẢ bundle scan cho OCR, PHÂN LOẠI từng trang theo text OCR
     * (carrier / invoice / packing), rồi lưu ocr_json {CARRIER:{...}, MAIN:{...}} cho 2 trang
     * cần. Không phụ thuộc thứ tự trang; fallback vị trí (trang 1=carrier, trang 2=invoice).
     */
    public void ocrAndStoreExport(Long invoiceId) {
        try {
            EcusInvoiceEntity inv = invoiceRepo.findById(invoiceId).orElse(null);
            if (inv == null || "IMPORT".equalsIgnoreCase(inv.getFlow())) return;
            if (inv.getPdfStoredPath() == null || inv.getPdfStoredPath().isBlank()) return;
            Path bundle = Path.of(inv.getPdfStoredPath());
            if (!Files.exists(bundle)) { log.info("OCR-XK skip inv={}: không có bundle", inv.getInvoiceNo()); return; }

            byte[] file = Files.readAllBytes(bundle);
            String fname = inv.getInvoiceNo() + "/BUNDLE.pdf";
            String boundary = "----ocr" + System.nanoTime();
            byte[] body = multipartBody(boundary, "files", fname, file);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(serviceUrl.replaceAll("/+$", "") + "/ocr?with_image=1"))
                    .header("content-type", "multipart/form-data; boundary=" + boundary)
                    .timeout(Duration.ofMinutes(8))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("OCR-XK HTTP {} inv={}", resp.statusCode(), inv.getInvoiceNo());
                return;
            }
            JsonNode pages = om.readTree(resp.body())
                    .path("result").path("folders").path(inv.getInvoiceNo())
                    .path("files").path("BUNDLE.pdf").path("pages");
            if (!pages.isArray() || pages.isEmpty()) {
                log.warn("OCR-XK inv={}: response không có pages", inv.getInvoiceNo());
                return;
            }

            // Phân loại từng trang → chọn carrier + invoice (fallback vị trí 0/1).
            int carrierPage = -1, invoicePage = -1;
            for (int p = 0; p < pages.size(); p++) {
                String cls = classifyPage(pages.get(p));
                if ("invoice".equals(cls) && invoicePage < 0) invoicePage = p;
                else if ("carrier".equals(cls) && carrierPage < 0) carrierPage = p;
            }
            if (invoicePage < 0) invoicePage = Math.min(1, pages.size() - 1);
            if (carrierPage < 0) carrierPage = (invoicePage == 0) ? Math.min(1, pages.size() - 1) : 0;
            log.info("OCR-XK inv={}: carrierPage={} invoicePage={} / {} trang",
                    inv.getInvoiceNo(), carrierPage, invoicePage, pages.size());

            ObjectNode ocr = om.createObjectNode();
            ocr.set("CARRIER", pageNode(pages.get(carrierPage), bundle, "carrier"));
            ocr.set("MAIN", pageNode(pages.get(invoicePage), bundle, "invoice"));
            invoiceRepo.updateOcrJson(inv.getId(), om.writeValueAsString(ocr));
            log.info("OCR-XK inv={} đã lưu ocr_json (CARRIER+MAIN)", inv.getInvoiceNo());
        } catch (Exception e) {
            log.warn("OCR-XK inv_id={} lỗi: {}", invoiceId, e.toString());
        }
    }

    /** Dựng node ocr cho 1 trang (width/height/words + lưu ảnh OCR cạnh bundle). */
    private ObjectNode pageNode(JsonNode page, Path bundle, String tag) {
        ObjectNode n = om.createObjectNode();
        n.put("width", page.path("width").asInt());
        n.put("height", page.path("height").asInt());
        n.set("words", page.path("words"));
        String b64 = page.path("image_b64").asText("");
        if (!b64.isBlank()) {
            try {
                byte[] png = java.util.Base64.getDecoder().decode(b64);
                Path imgPath = bundle.resolveSibling(stem(bundle) + "." + tag + ".ocr.png");
                Files.write(imgPath, png);
                n.put("image_file", imgPath.toString());
            } catch (Exception ex) {
                log.warn("OCR-XK lưu ảnh {} fail: {}", tag, ex.getMessage());
            }
        }
        return n;
    }

    /** Phân loại 1 trang theo text OCR: "invoice" / "carrier" / "packing" / "other". */
    private String classifyPage(JsonNode page) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode w : page.path("words")) sb.append(' ').append(w.path("text").asText(""));
        String t = sb.toString().toUpperCase().replaceAll("\\s+", " ");
        // invoice: ưu tiên dấu hiệu mạnh của Commercial Invoice.
        if (t.contains("COMMERCIAL INVOICE") || t.contains("INVOICE NUMBER")
                || t.contains("SHIPMENT TOTAL") || t.contains("INCO TERMS")) return "invoice";
        if (t.contains("PACKING LIST")) return "packing";
        // carrier: vận đơn / hãng chuyển phát.
        if (t.contains("WAYBILL") || t.contains("TRACKING") || t.contains("EXPRESS WORLDWIDE")
                || t.contains("UPS") || t.contains("DHL") || t.contains("FEDEX")
                || t.contains("SHIP WT") || t.contains("SHP WT")) return "carrier";
        return "other";
    }

    private static String stem(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    /** AWB path từ extraFilesJson (role=AWB). */
    private Path resolveAwb(EcusInvoiceEntity inv) {
        if (inv.getExtraFilesJson() == null || inv.getExtraFilesJson().isBlank()) return null;
        try {
            JsonNode arr = om.readTree(inv.getExtraFilesJson());
            if (arr.isArray()) for (JsonNode ef : arr) {
                if ("AWB".equalsIgnoreCase(ef.path("role").asText(""))) {
                    String p = ef.path("path").asText("");
                    if (!p.isBlank()) return Path.of(p);
                }
            }
        } catch (Exception ignore) { }
        return null;
    }

    /** Dựng body multipart/form-data cho 1 file. */
    private byte[] multipartBody(String boundary, String field, String filename, byte[] content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n";
        out.write(head.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        out.write(content);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}
