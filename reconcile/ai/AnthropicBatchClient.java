package com.ddc.reconcile.ai;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.extract.ExtractedValue;
import com.ddc.reconcile.preview.PdfConversionService;
import com.ddc.reconcile.usage.UsageService;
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
import java.util.*;

/**
 * Trich xuat field + bbox tu file (PDF, va xlsx/docx qua convert PDF) bang Claude qua Batch API.
 * - Prompt rieng theo docType (invoice/awb/arrival/master) de lay dung field.
 * - Structured output bang tool (tool_choice) -> parse chac chan.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AnthropicBatchClient {

    private final AnthropicProperties props;
    private final PdfConversionService pdfConversion; // de convert xlsx/docx -> PDF roi render anh
    private final UsageService usageService;
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    /** 1 file can trich xuat. */
    public record FileReq(Path path, DocType docType) {}

    /** Ket qua 1 file: data + token da dung (de log/chi phi theo TUNG file). */
    public record FileRes(List<ExtractedValue> values, long inTokens, long outTokens, long durationMs) {}

    private static final String TOOL_NAME = "emit_extraction";
    private static final String TOOL_SCHEMA = """
        {
          "type":"object",
          "properties":{
            "fields":{"type":"array","items":{"type":"object","properties":{
              "key":{"type":"string","description":"one of the requested field keys"},
              "value":{"type":"string"},
              "page":{"type":"integer","description":"0-based image index"},
              "bbox":{"type":"array","items":{"type":"number"},"description":"[x,y,w,h] fractions 0..1"}
            },"required":["key","value"]}},
            "items":{"type":"array","items":{"type":"object","properties":{
              "ma_hs":{"type":"string","description":"HS code / HTS number"},
              "part_no":{"type":"string","description":"part number / product code (before any #)"},
              "so_luong":{"type":"string","description":"quantity"},
              "tri_gia":{"type":"string","description":"line total value"},
              "xuat_xu":{"type":"string","description":"country of origin of THIS row (US/CN/MY...), NOT the ECCN/License code"},
              "page":{"type":"integer"},"bbox":{"type":"array","items":{"type":"number"}}
            }}}
          },
          "required":["fields"]
        }""";

    private static final String SYSTEM = """
        You extract structured data from Vietnamese customs documents: the customs declaration
        (to khai), commercial invoices, air waybills (AWB) and arrival notices (thong bao hang den).
        Every supplier/courier uses a DIFFERENT layout and scans may be rotated, skewed or low quality.

        Rules:
        - Read by MEANING, not by fixed position. A value can be anywhere on the page.
        - Copy the value VERBATIM, keeping its original number/letter format. Do NOT reformat, round,
          convert currency, add/remove separators, or translate it.
        - A field may appear several times (e.g. in an address, a legal clause, a logo). Return the
          ONE that is the real field value, not an incidental match elsewhere.
        - For every value give a bounding box [x,y,w,h] as fractions 0..1 of the page image
          (top-left origin), tightly enclosing ONLY the exact characters you copied - not the label,
          not the whole row/line, not a surrounding block. Locate it on the image AS DISPLAYED, even
          if the page is rotated. If you are not certain of the exact spot, OMIT the bbox (do not guess).
        - Set 'page' to the 0-based index of the image the value is on.
        - Omit any field that is not present. NEVER invent a value.
        - You MUST reply with exactly ONE call to the tool 'emit_extraction'. Do not write any plain-text
          answer or explanation; the tool call is your ONLY output.
        """;

    private static final String KEYS =
            "Allowed keys for fields[].key: so_van_don, diem_luu_kho, phuong_tien, ngay_hang_den, "
                    + "so_kien, tong_trong_luong, so_hoa_don, tong_tri_gia_hoa_don, inco_terms.\n";

    /** Chi dan trich xuat theo loai tai lieu (dua tren mau thuc te). */
    private String instruction(DocType type) {
        String focus = switch (type == null ? DocType.UNKNOWN : type) {
            case DECLARATION -> """
                This is a Vietnamese customs declaration (to khai hang hoa nhap khau).
                Extract:
                - so_van_don: 'So van don' (first bill-of-lading number).
                - diem_luu_kho: 'Dia diem luu kho' (e.g. 06DSED1).
                - phuong_tien: 'Phuong tien van chuyen' (e.g. LD0561/04DEC).
                - ngay_hang_den: 'Ngay hang den' (e.g. 04/12/2026).
                - so_kien: 'So luong' near 'Tong trong luong' (packages, e.g. '1 PK').
                - tong_trong_luong: 'Tong trong luong hang (Gross)' (e.g. 3,3).
                - so_hoa_don: 'So hoa don' (e.g. 'A - 13761873').
                - tong_tri_gia_hoa_don: 'Tong tri gia hoa don' (e.g. 654,83).
                - xuat_xu: 'Nuoc xuat xu' (country of origin, e.g. 'US', 'MY', 'CN').
                Line items: each product block '<01>','<02>'... -> one item:
                  ma_hs='Ma so hang hoa', part_no=code before '#' in 'Mo ta hang hoa',
                  so_luong='So luong (1)', tri_gia='Tri gia hoa don' of that block.""";
            case AWB, INVOICE_AWB -> """
                This is an Air Waybill (AWB) / courier shipping label, often a SCAN that may be rotated.
                - so_van_don (REQUIRED): the AIR WAYBILL number used for customs. The label often has TWO
                  barcodes - pick the right one:
                  * UPS: the '1Z' + 16 chars value (e.g. 1Z47EE40E100920689), NOT the 'MAWB' master number.
                  * DHL: the number labelled 'WAYBILL' (a 10-digit number, often printed as
                    'WAYBILL 11 4495 0973' => 1144950973). Do NOT use the 'Shipment ID#' / 'Ref No' barcode
                    (which may start with a letter, e.g. B13756372) - that is the invoice/shipment id, not
                    the waybill.
                  * Others: the number labelled 'Waybill' / 'HAWB' / 'AWB No', usually 10-11 digits.
                  Rule of thumb: prefer the value next to the word 'WAYBILL'/'AWB'; avoid 'Shipment ID',
                  'Ref No' and 'MAWB'. Give a tight bbox on that printed number (read the barcode area even
                  if the page is rotated). Do NOT omit the so_van_don bbox.
                - tong_trong_luong: the gross weight in kg. If a CONFIRMED WEIGHT STAMP is present
                  (often a red stamp containing 'Xac Nhan Trong Luong Lo Hang' and a number + 'Kgs',
                  or 'Professional Seal'), use the number INSIDE that stamp. Otherwise use the printed
                  'Gross Weight' / 'G/W' value. Prefer the stamped weight over any printed/declared weight.
                  bbox on that number only.
                - so_kien: number of pieces ('No of Pieces RCP', 'Pieces', 'Total Pieces').
                Read the barcode/stamp area regardless of page rotation. Return so_van_don even if nothing
                else is readable.""";
            case INVOICE -> """
                This is a Commercial Invoice. Suppliers use MANY different layouts (SAMTEC, UGM,
                Yi Kai How, KC Tech, Shen Zhen, HAODI, ...), so find each value by its MEANING wherever
                it appears on the page, not by a fixed position. Do NOT read the bill-of-lading /
                airway-bill number here (that comes only from the AWB). Extract:
                - so_hoa_don: the invoice number. Labels vary a lot: 'Commercial Invoice Number',
                  'Invoice Number', 'Invoice No.', or 'NO:' in the top-right block (e.g. 'SAM26-107'),
                  or a bare reference number in the top-right (e.g. '2026/0563', '202612010002',
                  'CH2026120104', 'VN2-20261203'). Do NOT use 'Shipment ID' or the tracking number.
                  bbox tight on the number only.
                - tong_tri_gia_hoa_don: the GRAND TOTAL invoice value. Prefer 'Shipment Total' when it
                  exists (it already includes insurance/freight) over 'Product Total'. Otherwise use the
                  overall total of the amount column: 'Total Amount', 'TOTAL AMOUNT', 'Total Value',
                  'Total Declared Value', or the total under 'AMOUNT(USD)' / 'AMOUNT (JPY)' / 'USD'
                  (e.g. 108.90, 975.00, 407,689, 1,314.00, 739.3200, 384.1900). bbox on that total only
                  (NOT Product Total / Insurance / Freight rows). For a MULTI-PAGE invoice the grand total
                  is usually at the bottom of the LAST page - use that final total, not a per-page subtotal.
                - so_kien: number of packages/cartons/cases if present ('Total Packages', 'CASE',
                  'C/No', 'BOX#', 'Total Pieces').
                - tong_trong_luong: gross weight in Kg if present ('Gross Weight', 'G/W (kg)', 'Total
                  Gross Weight'); bbox on that Kg number only (NOT legal/declaration text).
                - inco_terms: the delivery term (Incoterm). Labels vary: 'INCO Terms', 'Incoterm:',
                  'INCOTERM:', 'Delivery Terms', 'Terms of:', or 'International trade methods:'
                  (e.g. 'FCA TAINAN'). Value is a 3-letter code or its full name: 'DAP',
                  'DELIVERED AT PLACE', 'DAP-Delivered at Place', 'FCA'. Do NOT use the manufacturer
                  name, 'Ship From', 'Manufacturer', or carrier/dock text like 'FREE CARRIER SAMTEC DOCK'.
                  bbox tight on that value only.
                Line items table -> one item per PRODUCT ROW (one per 'Order #'/'PO #'). Do NOT extract any
                HS/HTS code. In this SAMTEC layout, each product's Quantity, Country of Origin, Unit Price
                and Total Price are ALWAYS on the SAME horizontal line as that row's 'Order #/PO #' and
                Part Number; the description text ('METAL STAMPING/PINS', 'PLASTIC HOUSINGS'...) is just
                below on the next line. Read each row straight across its FIRST line:
                  part_no = the product/part code on that row ('Part Number'/'Customer Part #'/'Cust P/No.',
                    e.g. 'TST-20-D-.VN', 'C-261-01-S-.VN'),
                  so_luong = the 'Quantity' number on that SAME row (drop any 'PCS'/'PCE' unit,
                    e.g. '2210 PCS' -> 2210; a quantity may wrap as '397800' then 'PCS' -> 397800),
                  tri_gia = the 'Total Price' amount on that SAME row (the RIGHT-MOST money column,
                    NOT the smaller 'Unit Price' like 0.0090),
                  xuat_xu = the 'Country of Origin' / 'COO' code on that SAME row (US/CN/MY/TW/JP...),
                    NOT the 'License #/ECCN #' column (C33/EAR99).
                Keep each row's Quantity/Total/Origin with its OWN part - never take them from the row above
                or below. Return EVERY row and a bbox for every value.""";
            case ARRIVAL_NOTICE -> """
                This is a Vietnamese arrival notice (Thong bao hang den) from a courier (UPS/DHL/...).
                The values usually sit INSIDE sentences and the wording varies, so read by meaning:
                - so_van_don: the AWB / tracking number (after 'AWB', 'So van don', 'Van don').
                - diem_luu_kho: the WAREHOUSE CODE after 'Dia diem luu kho' (e.g. 06DSED2). Return only the
                  code; ignore the warehouse name in brackets.
                - phuong_tien: the FLIGHT NUMBER. It follows wording like 'chuyen bay so', 'so hieu chuyen
                  bay', 'theo chuyen bay', 'chuyen bay' or 'flight' (e.g. SQ0184). Return just the flight
                  code (letters+digits), WITHOUT the date after it.
                - ngay_hang_den: the arrival date dd/MM/yyyy stated near the flight, or after 'ngay den',
                  'hang ve ngay', 'du kien den', 'ngay:' (e.g. 02/12/2026).
                - so_kien: number of pieces ('Tong so kien', 'So kien', 'Pieces', 'So luong kien').
                - tong_trong_luong: gross weight in kg ('Gross weight', 'Trong luong', 'Tong trong luong').
                Give a tight bbox for each value found.""";
            default -> "Extract any of the allowed keys that appear.";
        };
        return KEYS + focus + "\nCall the tool 'emit_extraction' with the result.";
    }

    /** files: custom_id -> FileReq. userId de ghi usage token. */
    public Map<String, FileRes> extract(Map<String, FileReq> files, Long userId) throws Exception {
        if (!props.isConfigured()) {
            throw new IllegalStateException("Chưa cấu hình API key Anthropic (ddc.anthropic.api-key).");
        }
        if (files.isEmpty()) return Map.of();

        ArrayNode requests = om.createArrayNode();
        Map<String, FileRes> out = new HashMap<>();
        for (var e : files.entrySet()) {
            try {
                Path pdf = pdfConversion.toPdf(e.getValue().path()); // PDF giu nguyen; xlsx/docx -> convert
                List<byte[]> pages = renderPdf(pdf);
                if (!pages.isEmpty()) requests.add(buildRequest(e.getKey(), pages, e.getValue().docType()));
                else out.put(e.getKey(), new FileRes(List.of(), 0, 0, 0)); // scan trang / convert loi -> coi nhu khong co data
            } catch (Exception ex) {
                log.warn("Chuan bi file {} loi: {}", e.getKey(), ex.getMessage());
                out.put(e.getKey(), new FileRes(List.of(), 0, 0, 0));
            }
        }
        if (requests.isEmpty()) return out;

        ObjectNode body = om.createObjectNode();
        body.set("requests", requests);

        long batchStart = System.currentTimeMillis();
        HttpResponse<String> created = send("POST", props.getBaseUrl() + "/v1/messages/batches",
                om.writeValueAsString(body));
        if (created.statusCode() / 100 != 2) {
            throw new RuntimeException("Submit batch lỗi " + created.statusCode() + ": " + created.body());
        }
        String batchId = om.readTree(created.body()).path("id").asText();
        log.info("Submitted batch {} with {} file", batchId, requests.size());

        long deadline = System.currentTimeMillis() + props.getTimeoutMinutes() * 60_000L;
        String resultsUrl = null;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(props.getPollSeconds() * 1000L);
            HttpResponse<String> st = send("GET", props.getBaseUrl() + "/v1/messages/batches/" + batchId, null);
            JsonNode node = om.readTree(st.body());
            if ("ended".equals(node.path("processing_status").asText())) {
                resultsUrl = node.path("results_url").asText(null);
                break;
            }
        }
        if (resultsUrl == null) throw new RuntimeException("Batch quá thời gian chờ");

        HttpResponse<String> res = send("GET", resultsUrl, null);
        long batchMs = System.currentTimeMillis() - batchStart;
        long perFileMs = batchMs / Math.max(1, requests.size()); // chia deu -> tong = thoi gian batch
        for (String line : res.body().split("\\r?\\n")) {
            if (line.isBlank()) continue;
            JsonNode r = om.readTree(line);
            String customId = r.path("custom_id").asText();
            JsonNode result = r.path("result");
            if (!"succeeded".equals(result.path("type").asText())) {
                log.warn("Batch item {} loi: {}", customId, result.path("type").asText());
                continue;
            }
            JsonNode msg = result.path("message");
            long mIn = msg.path("usage").path("input_tokens").asLong(0);
            long mOut = msg.path("usage").path("output_tokens").asLong(0);
            JsonNode input = findToolInput(msg.path("content"));
            out.put(customId, new FileRes(input == null ? List.of() : parseFields(input), mIn, mOut, perFileMs));
        }
        return out;
    }

    /**
     * Trich xuat DONG BO (goi /v1/messages truc tiep, tung file) - tra ve ngay, khong qua batch.
     * Dung khi user bam Doi chieu 1 lo can ket qua lien. Dat hon batch ~2 lan nhung nhanh.
     */
    public Map<String, FileRes> extractSync(Map<String, FileReq> files, Long userId) throws Exception {
        if (!props.isConfigured()) {
            throw new IllegalStateException("Chưa cấu hình API key Anthropic (ddc.anthropic.api-key).");
        }
        Map<String, FileRes> out = new HashMap<>();
        for (var e : files.entrySet()) {
            try {
                Path pdf = pdfConversion.toPdf(e.getValue().path());
                List<byte[]> pages = renderPdf(pdf);
                if (pages.isEmpty()) { out.put(e.getKey(), new FileRes(List.of(), 0, 0, 0)); continue; }
                ObjectNode req = buildRequest(e.getKey(), pages, e.getValue().docType());
                ObjectNode params = (ObjectNode) req.get("params"); // body cho /v1/messages
                long t0 = System.currentTimeMillis();
                HttpResponse<String> r = send("POST", props.getBaseUrl() + "/v1/messages",
                        om.writeValueAsString(params));
                long dur = System.currentTimeMillis() - t0; // thoi gian phan hoi cua file nay
                if (r.statusCode() / 100 != 2) {
                    log.warn("Sync message {} loi {}: {}", e.getKey(), r.statusCode(), r.body());
                    out.put(e.getKey(), new FileRes(List.of(), 0, 0, dur));
                    continue;
                }
                JsonNode msg = om.readTree(r.body());
                long mIn = msg.path("usage").path("input_tokens").asLong(0);
                long mOut = msg.path("usage").path("output_tokens").asLong(0);
                JsonNode input = findToolInput(msg.path("content"));
                out.put(e.getKey(), new FileRes(input == null ? List.of() : parseFields(input), mIn, mOut, dur));
            } catch (Exception ex) {
                log.warn("Sync extract {} loi: {}", e.getKey(), ex.getMessage());
                out.put(e.getKey(), new FileRes(List.of(), 0, 0, 0));
            }
        }
        return out;
    }

    private ObjectNode buildRequest(String customId, List<byte[]> pages, DocType docType) {
        ObjectNode req = om.createObjectNode();
        req.put("custom_id", customId);
        ObjectNode params = req.putObject("params");
        params.put("model", props.getModel());
        params.put("max_tokens", props.getMaxTokens());
        params.put("system", SYSTEM);
        // effort thap -> giam token "thinking" (re hon nhieu tren Sonnet/Opus). De trong = dung mac dinh model.
        String effort = props.getEffort();
        if (effort != null && !effort.isBlank())
            params.putObject("output_config").put("effort", effort);

        // tool (structured output)
        ArrayNode tools = params.putArray("tools");
        ObjectNode tool = tools.addObject();
        tool.put("name", TOOL_NAME);
        tool.put("description", "Return extracted fields and line items.");
        try { tool.set("input_schema", om.readTree(TOOL_SCHEMA)); } catch (Exception ignored) {}
        // tool_choice = "auto" (KHONG ep "tool"/"any"): Sonnet 5.5 / Opus 5.5 / Fable tu choi forced tool
        // bang loi 400 (Haiku 5.5 thi chap nhan). Dung "auto" + SYSTEM yeu cau LUON goi emit_extraction
        // -> request chay dung tren MOI model, doi model khong can sua gi.
        params.putObject("tool_choice").put("type", "auto");

        ArrayNode messages = params.putArray("messages");
        ObjectNode userMsg = messages.addObject();
        userMsg.put("role", "user");
        ArrayNode content = userMsg.putArray("content");
        content.addObject().put("type", "text").put("text", instruction(docType));
        for (byte[] png : pages) {
            ObjectNode img = content.addObject();
            img.put("type", "image");
            ObjectNode src = img.putObject("source");
            src.put("type", "base64");
            src.put("media_type", "image/png");
            src.put("data", Base64.getEncoder().encodeToString(png));
        }
        return req;
    }

    private JsonNode findToolInput(JsonNode content) {
        if (content == null || !content.isArray()) return null;
        for (JsonNode block : content) {
            if ("tool_use".equals(block.path("type").asText()) && TOOL_NAME.equals(block.path("name").asText())) {
                return block.path("input");
            }
        }
        return null;
    }

    private List<ExtractedValue> parseFields(JsonNode root) {
        List<ExtractedValue> out = new ArrayList<>();
        for (JsonNode f : root.path("fields")) {
            ExtractedValue v = fromNode(f.path("key").asText(), null, f);
            if (v != null && v.getValue() != null && !v.getValue().isBlank()) out.add(v);
        }
        int i = 0;
        for (JsonNode it : root.path("items")) {
            addItem(out, "item.ma_hs", it.path("ma_hs").asText(""), i, it);
            addItem(out, "item.part_no", it.path("part_no").asText(""), i, it);
            addItem(out, "item.so_luong", it.path("so_luong").asText(""), i, it);
            addItem(out, "item.tri_gia", it.path("tri_gia").asText(""), i, it);
            addItem(out, "item.xuat_xu", it.path("xuat_xu").asText(""), i, it);
            i++;
        }
        return out;
    }

    private void addItem(List<ExtractedValue> out, String key, String value, int line, JsonNode node) {
        if (value == null || value.isBlank()) return;
        ExtractedValue v = fromNode(key, line, node);
        if (v != null) { v.setValue(value); out.add(v); }
    }

    private ExtractedValue fromNode(String key, Integer line, JsonNode node) {
        if (key == null || key.isBlank()) return null;
        ExtractedValue.ExtractedValueBuilder b = ExtractedValue.builder()
                .fieldKey(key).lineIndex(line).value(node.path("value").asText(""))
                .locType("PDF_BBOX").page(node.path("page").asInt(0));
        JsonNode bbox = node.path("bbox");
        if (bbox.isArray() && bbox.size() == 4) {
            b.bx(bbox.get(0).asDouble()).by(bbox.get(1).asDouble())
                    .bw(bbox.get(2).asDouble()).bh(bbox.get(3).asDouble());
        }
        return b.build();
    }

    /** Render PDF -> PNG. Neu TAT CA trang deu trang (scan loi) -> tra ve rong (bo qua file). */
    private List<byte[]> renderPdf(Path pdf) {
        List<byte[]> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            PDFRenderer r = new PDFRenderer(doc);
            int pages = Math.min(doc.getNumberOfPages(), props.getMaxPages());
            boolean anyContent = false;
            for (int i = 0; i < pages; i++) {
                BufferedImage img = r.renderImageWithDPI(i, props.getDpi(), ImageType.RGB);
                if (!isBlankImage(img)) anyContent = true;
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(img, "png", baos);
                out.add(baos.toByteArray());
            }
            if (!anyContent) {
                log.info("Bo qua file scan trang (khong co noi dung): {}", pdf.getFileName());
                return List.of();
            }
        } catch (Exception e) {
            log.warn("Render PDF {} loi: {}", pdf.getFileName(), e.getMessage());
        }
        return out;
    }

    /** Anh gan nhu trang: ti le diem anh khong-trang < 0.3%. */
    private boolean isBlankImage(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        if (w == 0 || h == 0) return true;
        int step = Math.max(1, Math.min(w, h) / 400);
        long nonWhite = 0, total = 0;
        for (int y = 0; y < h; y += step) {
            for (int x = 0; x < w; x += step) {
                total++;
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
                if (r < 235 || g < 235 || b < 235) nonWhite++;
            }
        }
        return total == 0 || (double) nonWhite / total < 0.003;
    }

    private HttpResponse<String> send(String method, String url, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .header("x-api-key", props.getApiKey())
                .header("anthropic-version", props.getVersion())
                .header("content-type", "application/json");
        if ("POST".equals(method)) b.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        else b.GET();
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
