package com.ddc.reconcile.ecus;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Tách BUNDLE chứng từ XUẤT KHẨU (nhiều trang, thường SCAN) thành 2 file 1-trang để reconcile
 * hiển thị 2 preview RIÊNG (không gộp 1 file nhiều trang):
 *   - CARRIER = trang 1 (đơn vị vận chuyển).
 *   - MAIN    = trang chứa "Commercial Invoice" (mặc định trang 2 nếu bản scan không có text).
 * Trang 3–4 (packing list) bị bỏ.
 *
 * File con được CACHE cạnh bundle ("<bundle>.carrier.pdf", "<bundle>.invoice.pdf") → idempotent,
 * không cần đổi DB. Cả service (dựng index/doc) lẫn controller (render page) đều gọi splitter này.
 */
@Slf4j
@Component
public class EcusExportBundleSplitter {

    public record Split(Path carrier, Path invoice, int carrierPage, int invoicePage,
                        int pageCount, boolean ok) {}

    /** Tách bundle (cache). Bundle null / 1 trang / lỗi → ok=false (dùng nguyên bundle). */
    public Split split(Path bundle) {
        if (bundle == null) return fail(bundle, 0);
        try {
            int n;
            int invoicePage;
            try (PDDocument src = Loader.loadPDF(bundle.toFile())) {
                n = src.getNumberOfPages();
                if (n <= 1) return fail(bundle, n);
                invoicePage = findInvoicePage(src, n);
            }
            // Quy ước: trang 1 = carrier, trang 2 = Commercial Invoice. Không tìm thấy text
            // (bản scan) hoặc tìm thấy ở trang 1 → mặc định invoice = trang 2 (index 1).
            int carrierPage = 0;
            if (invoicePage < 1) invoicePage = 1;
            invoicePage = Math.min(invoicePage, n - 1);

            // Ghi file con vào THƯ MỤC TẠM của hệ thống (chắc chắn ghi được) thay vì cạnh
            // bundle (thư mục upload có thể read-only). Tên theo hash đường dẫn tuyệt đối.
            Path dir = cacheDir();
            String base = Integer.toHexString(bundle.toAbsolutePath().toString().hashCode());
            Path carrier = dir.resolve(base + ".carrier.pdf");
            Path invoice = dir.resolve(base + ".invoice.pdf");
            long bundleMs = Files.getLastModifiedTime(bundle).toMillis();
            if (!fresh(carrier, bundleMs)) writePage(bundle, carrierPage, carrier);
            if (!fresh(invoice, bundleMs)) writePage(bundle, invoicePage, invoice);
            // Xác nhận 2 file con tồn tại & khác rỗng, nếu không → fallback bundle.
            if (!fresh(carrier, bundleMs) || !fresh(invoice, bundleMs)) {
                log.warn("Split output missing/empty, fallback bundle {}", bundle);
                return fail(bundle, n);
            }
            return new Split(carrier, invoice, carrierPage, invoicePage, n, true);
        } catch (Exception e) {
            log.warn("Split export bundle fail {}: {}", bundle, e.toString());
            return fail(bundle, 0);
        }
    }

    private Path cacheDir() throws Exception {
        Path dir = Path.of(System.getProperty("java.io.tmpdir", "/tmp"), "ecus_split");
        Files.createDirectories(dir);
        return dir;
    }

    /** Trang (0-based) đầu tiên có text "Commercial Invoice". Scan (không text) → -1. */
    private int findInvoicePage(PDDocument src, int n) {
        for (int p = 1; p <= n; p++) {
            try {
                PDFTextStripper st = new PDFTextStripper();
                st.setStartPage(p);
                st.setEndPage(p);
                String t = st.getText(src).replaceAll("\\s+", " ");
                if (t.toLowerCase().contains("commercial invoice")) return p - 1;
            } catch (Exception ignore) { /* next */ }
        }
        return -1; // không thấy → caller mặc định trang 2 (index 1)
    }

    /** Ghi 1 trang của bundle ra file PDF riêng. */
    private void writePage(Path bundle, int pageIdx, Path out) throws Exception {
        try (PDDocument src = Loader.loadPDF(bundle.toFile());
             PDDocument dst = new PDDocument()) {
            dst.importPage(src.getPage(pageIdx));
            dst.save(out.toFile());
        }
        log.info("Export split: trang {} → {}", pageIdx, out.getFileName());
    }

    private boolean fresh(Path f, long bundleMs) {
        try {
            return Files.exists(f) && Files.size(f) > 0
                    && Files.getLastModifiedTime(f).toMillis() >= bundleMs;
        } catch (Exception e) {
            return false;
        }
    }

    private Split fail(Path bundle, int n) {
        return new Split(bundle, bundle, 0, Math.min(1, Math.max(0, n - 1)), n, false);
    }
}
