package com.ddc.reconcile.extract;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Doc hoa don SAMTEC "SCI" (file <so>_SCI.pdf) TRUC TIEP tu text + toa do (PDFBox) - KHONG goi AI.
 * SCI la PDF so (chu that), bang cot co dinh -> lay part/so luong/tri gia/xuat xu + header CHINH XAC 100%,
 * on dinh moi lan, $0 token, co bbox de highlight dung o.
 * File SCAN (khong co text / khong doc duoc dong nao) -> tra ve rong -> luong goi fallback sang AI.
 *
 * Cot (ti le be rong trang - mau SCI Letter 612pt):
 *   Order# | Part# | HTS# | License# | COO | Quantity | UnitPrice | TotalPrice
 */
@Slf4j
@Component
public class SciInvoiceParser {

    private record Word(String text, float x0, float x1, float top, float bottom) {}

    private static final float PART_MIN = 0.16f, PART_MAX = 0.56f;
    private static final float COO_MIN = 0.72f, COO_MAX = 0.762f;  // COO (CN/US) x0~450-462 -> f<=0.755
    private static final float QTY_MIN = 0.762f, QTY_MAX = 0.86f;  // Quantity x0~471 -> f~0.77
    private static final float TOTAL_MIN = 0.91f;                  // Total dong hang x0>=562 -> f>=0.918

    /** Trich TAT CA truong invoice tu SCI. Loi / khong doc duoc dong nao -> List rong (fallback AI). */
    public List<ExtractedValue> parse(Path pdf) {
        List<ExtractedValue> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            int n = doc.getNumberOfPages();
            List<List<Word>> pages = new ArrayList<>();
            List<float[]> dims = new ArrayList<>();
            int li = 0;
            log.info("[SCI-DEBUG] {} pages={}", pdf.getFileName(), n);
            for (int p = 0; p < n; p++) {
                PDPage page = doc.getPage(p);
                float pw = page.getCropBox().getWidth(), ph = page.getCropBox().getHeight();
                if (pw <= 0 || ph <= 0) { pages.add(List.of()); dims.add(new float[]{1, 1}); continue; }
                List<Word> ws = words(doc, p + 1);
                pages.add(ws); dims.add(new float[]{pw, ph});
                log.info("[SCI-DEBUG] page {} pw={} ph={} words={}", p, (int) pw, (int) ph, ws.size());
                // Dump toan bo word: text | x0 | f=x0/pw | top  -> xem PDFBox doc dung chu & cot khong
                for (Word w : ws)
                    log.info("[SCI-DEBUG]   w='{}' x0={} f={} top={}", w.text(), (int) w.x0(),
                            String.format("%.3f", w.x0() / pw), (int) w.top());
                li = parsePage(ws, p, pw, ph, li, out);
            }
            log.info("[SCI-DEBUG] {} -> parsed {} dong hang", pdf.getFileName(), li);
            if (li == 0) return List.of(); // khong co dong hang -> coi nhu scan -> fallback AI
            // Header tu trang 0; tong tri gia (Shipment Total) tu trang cuoi.
            header(pages.get(0), dims.get(0)[0], dims.get(0)[1], out);
            int last = n - 1;
            shipmentTotal(pages.get(last), dims.get(last)[0], dims.get(last)[1], last, out);
        } catch (Exception e) {
            log.warn("SCI parse loi {}: {}", pdf.getFileName(), e.getMessage());
            return List.of();
        }
        return out;
    }

    /* ---------------- dong hang ---------------- */

    private int parsePage(List<Word> words, int page, float pw, float ph, int li, List<ExtractedValue> out) {
        for (Word o : words) {
            if (!(o.text().matches("\\d{6,9}") && o.x0() / pw < PART_MIN)) continue; // Order# cot trai
            float T = o.top();
            Word part = null, coo = null, qty = null, tot = null;
            for (Word w : words) {
                if (Math.abs(w.top() - T) > 5f) continue;
                float f = w.x0() / pw;
                if (f >= PART_MIN && f < PART_MAX) { if (part == null) part = w; }
                else if (f >= COO_MIN && f < COO_MAX) { if (coo == null) coo = w; }
                else if (f >= QTY_MIN && f < QTY_MAX) { if (qty == null) qty = w; }
                else if (f >= TOTAL_MIN) { tot = w; }
            }
            if (part == null && qty == null && tot == null) continue;
            log.info("[SCI-DEBUG]   ROW order={} part={} coo={} qty={} total={}", o.text(),
                    part == null ? "-" : part.text(), coo == null ? "-" : coo.text(),
                    qty == null ? "-" : qty.text(), tot == null ? "-" : tot.text());
            addItem(out, FieldCatalog.ITEM_PART, li, part == null ? null : part.text(), part, page, pw, ph);
            addItem(out, FieldCatalog.ITEM_QTY, li, qty == null ? null : digits(qty.text()), qty, page, pw, ph);
            addItem(out, FieldCatalog.ITEM_VALUE, li, tot == null ? null : tot.text(), tot, page, pw, ph);
            addItem(out, FieldCatalog.ITEM_XUATXU, li, coo == null ? null : coo.text(), coo, page, pw, ph);
            li++;
        }
        return li;
    }

    /* ---------------- header ---------------- */

    private void header(List<Word> ws, float pw, float ph, List<ExtractedValue> out) {
        Word inv = rightOf(ws, "CommercialInvoiceNumber"), inc = rightOf(ws, "INCOTerms");
        log.info("[SCI-DEBUG] header so_hoa_don={} inco={}", inv == null ? "-" : inv.text(), inc == null ? "-" : inc.text());
        addField(out, FieldCatalog.SO_HOA_DON, inv, pw, ph);
        addField(out, FieldCatalog.INCO_TERMS, inc, pw, ph);
    }

    /** Tong tri gia = so o cot tien ben phai, cung dong / ngay duoi nhan 'Shipment Total'. */
    private void shipmentTotal(List<Word> ws, float pw, float ph, int page, List<ExtractedValue> out) {
        Word label = find(ws, "ShipmentTotal");
        if (label == null) return;
        Word best = null; float bestDy = Float.MAX_VALUE;
        for (Word w : ws) {
            if (w.x0() / pw <= 0.84f) continue;                  // cot tien (phai)
            if (!w.text().matches("[\\d.,]+\\.\\d+")) continue;  // dang tien 60,462.43
            if (w.top() < label.top() - 2f) continue;            // cung dong hoac ben duoi
            float dy = Math.abs(w.top() - label.top());
            if (dy < bestDy) { bestDy = dy; best = w; }
        }
        log.info("[SCI-DEBUG] shipment_total={}", best == null ? "-" : best.text());
        ExtractedValue v = toField(FieldCatalog.TONG_TRI_GIA_HD, best, pw, ph);
        if (v != null) { v.setPage(page); out.add(v); }
    }

    private Word find(List<Word> ws, String sub) {
        for (Word w : ws) if (w.text().replace(" ", "").contains(sub)) return w;
        return null;
    }

    /** Word gan nhat BEN PHAI cua nhan (cung dong). */
    private Word rightOf(List<Word> ws, String labelSub) {
        Word label = find(ws, labelSub);
        if (label == null) return null;
        Word best = null;
        for (Word w : ws) {
            if (Math.abs(w.top() - label.top()) > 4f) continue;
            if (w.x0() < label.x1() - 2f) continue;
            if (best == null || w.x0() < best.x0()) best = w;
        }
        return best;
    }

    /* ---------------- gom word tu text ---------------- */

    private List<Word> words(PDDocument doc, int page1) throws Exception {
        List<TextPosition> chars = new ArrayList<>();
        PDFTextStripper st = new PDFTextStripper() {
            @Override protected void writeString(String s, List<TextPosition> tps) { chars.addAll(tps); }
        };
        st.setStartPage(page1);
        st.setEndPage(page1);
        st.setSortByPosition(true);
        st.getText(doc);

        record Ch(String t, float x0, float x1, float top, float bot) {}
        List<Ch> cs = new ArrayList<>();
        for (TextPosition tp : chars) {
            String t = tp.getUnicode();
            if (t == null || t.isBlank()) continue;
            float x0 = tp.getXDirAdj();
            float x1 = x0 + tp.getWidthDirAdj();
            float bot = tp.getYDirAdj();
            float top = bot - tp.getHeightDir();
            cs.add(new Ch(t, x0, x1, top, bot));
        }
        cs.sort(Comparator.<Ch>comparingDouble(Ch::top).thenComparingDouble(Ch::x0));

        List<Word> words = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        float wx0 = 0, wx1 = 0, wtop = 0, wbot = 0, prevX1 = 0, prevTop = 0;
        boolean open = false;
        for (Ch c : cs) {
            boolean sameLine = open && Math.abs(c.top() - prevTop) <= 3f;
            boolean adjacent = sameLine && (c.x0() - prevX1) <= 3f;
            if (open && (!sameLine || !adjacent)) {
                words.add(new Word(sb.toString(), wx0, wx1, wtop, wbot));
                open = false;
            }
            if (!open) {
                sb = new StringBuilder(c.t()); wx0 = c.x0(); wx1 = c.x1(); wtop = c.top(); wbot = c.bot(); open = true;
            } else {
                sb.append(c.t()); wx1 = c.x1(); wtop = Math.min(wtop, c.top()); wbot = Math.max(wbot, c.bot());
            }
            prevX1 = c.x1(); prevTop = c.top();
        }
        if (open) words.add(new Word(sb.toString(), wx0, wx1, wtop, wbot));
        return words;
    }

    /* ---------------- build ExtractedValue ---------------- */

    private void addItem(List<ExtractedValue> out, String key, int li, String value, Word w, int page, float pw, float ph) {
        if (value == null || value.isBlank() || w == null) return;
        ExtractedValue v = toField(key, w, pw, ph);
        v.setValue(value); v.setLineIndex(li); v.setPage(page);
        out.add(v);
    }

    private void addField(List<ExtractedValue> out, String key, Word w, float pw, float ph) {
        ExtractedValue v = toField(key, w, pw, ph);
        if (v != null) out.add(v);
    }

    private ExtractedValue toField(String key, Word w, float pw, float ph) {
        if (w == null) return null;
        return ExtractedValue.builder()
                .fieldKey(key).value(w.text()).locType("PDF_BBOX").page(0)
                .bx((double) (w.x0() / pw)).by((double) (w.top() / ph))
                .bw((double) ((w.x1() - w.x0()) / pw)).bh((double) (Math.max(1f, w.bottom() - w.top()) / ph))
                .build();
    }

    private static String digits(String s) { return s == null ? "" : s.replaceAll("[^0-9]", ""); }
}
