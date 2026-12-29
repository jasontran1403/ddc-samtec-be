package com.ddc.reconcile.ecus;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;

/**
 * HANDOFF v5 — Endpoint ĐỐI CHIẾU cho USER tool.
 *
 *  GET /api/user/reconcile/{invoiceNo}                  → ReconcileModel (field + nguồn + score + bbox)
 *  GET /api/user/reconcile/{invoiceNo}/page/{doc}/{page} → PNG 1 trang chứng từ (DPI chuẩn),
 *       dùng để preview + overlay bbox bên phải. doc ∈ SCI|AWB|NOTICE|MAIN, page 0-based.
 *
 * Chỉ cho chủ sở hữu invoice (ownerId == user hiện tại) truy cập.
 */
@Slf4j
@RestController
@RequestMapping("/api/user/reconcile")
@RequiredArgsConstructor
public class EcusReconcileController {

    private final EcusInvoiceRepository invoiceRepo;
    private final EcusReconcileService reconcileService;
    private final ObjectMapper om;
    private final com.ddc.reconcile.preview.PdfConversionService pdfConversion;
    private final EcusExportBundleSplitter bundleSplitter;

    @GetMapping("/{invoiceNo}")
    public ApiResponse<ReconcileModel> getModel(@PathVariable String invoiceNo) {
        EcusInvoiceEntity inv = requireOwned(invoiceNo);
        return ApiResponse.ok(reconcileService.build(inv));
    }

    @GetMapping("/{invoiceNo}/page/{doc}/{page}")
    public ResponseEntity<byte[]> getPage(@PathVariable String invoiceNo,
                                          @PathVariable String doc,
                                          @PathVariable int page) {
        EcusInvoiceEntity inv = requireOwned(invoiceNo);

        // Chứng từ SCAN có OCR (AWB nhập; CARRIER/MAIN xuất): phục vụ CHÍNH ẢNH OCR
        // (đã xoay đúng chiều) để box_norm khớp tuyệt đối.
        if (page == 0) {
            Path ocrImg = ocrDocImage(inv, doc);
            if (ocrImg != null && java.nio.file.Files.exists(ocrImg)) {
                try {
                    byte[] png = java.nio.file.Files.readAllBytes(ocrImg);
                    return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                            .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
                            .body(png);
                } catch (Exception ex) {
                    log.warn("Serve AWB OCR image fail inv={}: {}", invoiceNo, ex.getMessage());
                }
            }
        }

        Path raw = resolveDocPath(inv, doc);
        if (raw == null) throw ApiException.notFound("Không có chứng từ " + doc);
        // DOCX/DOC (Thông báo hàng đến) → convert sang PDF (cache) để render.
        Path pdf;
        String rawName = raw.getFileName().toString().toLowerCase();
        if (rawName.endsWith(".pdf")) {
            pdf = raw;
        } else {
            try { pdf = pdfConversion.toPdf(raw); }
            catch (Exception ex) { throw ApiException.notFound("Không convert được chứng từ " + doc + " sang PDF"); }
        }

        try (PDDocument pd = Loader.loadPDF(pdf.toFile())) {
            if (page < 0 || page >= pd.getNumberOfPages())
                throw ApiException.notFound("Trang " + page + " không tồn tại");
            PDFRenderer r = new PDFRenderer(pd);
            BufferedImage img = r.renderImageWithDPI(page, PdfWordIndex.DEFAULT_DPI, ImageType.RGB);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(img, "png", baos);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
                    .body(baos.toByteArray());
        } catch (ApiException ae) {
            throw ae;
        } catch (Exception e) {
            log.error("Render page fail inv={} doc={} page={}: {}", invoiceNo, doc, page, e.getMessage());
            throw ApiException.notFound("Render trang lỗi: " + e.getMessage());
        }
    }

    // ───────────────────────── helpers ─────────────────────────

    private EcusInvoiceEntity requireOwned(String invoiceNo) {
        EcusInvoiceEntity inv = invoiceRepo.findByInvoiceNo(invoiceNo)
                .orElseThrow(() -> ApiException.notFound("Không tìm thấy invoice " + invoiceNo));
        Long uid = AuthUtil.current().id();
        if (!uid.equals(inv.getOwnerId())) throw ApiException.forbidden("Không có quyền với invoice này");
        return inv;
    }

    /** Đường dẫn ảnh OCR của 1 role (ocr_json.<role>.image_file), null nếu chưa có. */
    private Path ocrDocImage(EcusInvoiceEntity inv, String role) {
        if (inv.getOcrJson() == null || inv.getOcrJson().isBlank() || role == null) return null;
        try {
            JsonNode f = om.readTree(inv.getOcrJson()).path(role.toUpperCase()).path("image_file");
            if (f.isTextual() && !f.asText().isBlank()) return Path.of(f.asText());
        } catch (Exception ignore) { }
        return null;
    }

    private Path resolveDocPath(EcusInvoiceEntity inv, String doc) {
        // XUẤT KHẨU (mọi flow ≠ IMPORT): CARRIER = trang 1, MAIN = trang Commercial Invoice.
        if (!"IMPORT".equalsIgnoreCase(inv.getFlow())
                && inv.getPdfStoredPath() != null && !inv.getPdfStoredPath().isBlank()
                && ("CARRIER".equalsIgnoreCase(doc) || "MAIN".equalsIgnoreCase(doc))) {
            EcusExportBundleSplitter.Split sp = bundleSplitter.split(Path.of(inv.getPdfStoredPath()));
            if (sp.ok()) return "CARRIER".equalsIgnoreCase(doc) ? sp.carrier() : sp.invoice();
        }
        if (("SCI".equalsIgnoreCase(doc) || "MAIN".equalsIgnoreCase(doc))
                && inv.getPdfStoredPath() != null && !inv.getPdfStoredPath().isBlank()) {
            return Path.of(inv.getPdfStoredPath());
        }
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                JsonNode arr = om.readTree(inv.getExtraFilesJson());
                if (arr.isArray()) {
                    for (JsonNode ef : arr) {
                        if (doc.equalsIgnoreCase(ef.path("role").asText(""))) {
                            String p = ef.path("path").asText("");
                            if (!p.isBlank()) return Path.of(p);
                        }
                    }
                }
            } catch (Exception ignore) { /* fallthrough */ }
        }
        return null;
    }
}
