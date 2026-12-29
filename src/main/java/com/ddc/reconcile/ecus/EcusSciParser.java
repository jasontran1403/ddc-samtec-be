package com.ddc.reconcile.ecus;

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
import java.util.regex.Pattern;

/**
 * HANDOFF v5 (Phase #7) — Parser SCI (hóa đơn SAMTEC) TỰ CHỨA, **nhận cột theo KIỂU GIÁ TRỊ**
 * (không hardcode toạ độ cột) để chịu được NHIỀU layout khác nhau:
 *   - Tờ A: part fx≈0.21, Shipment Total nằm DƯỚI nhãn, Currency fx≈0.63, PO# "36176513".
 *   - Tờ B: part fx≈0.14, Shipment Total nằm CÙNG DÒNG bên phải, Currency fx≈0.43, PO# "36138290-0".
 *
 * Dòng hàng (anchor = PO# ở cột trái): mỗi dòng nhận ô theo kiểu:
 *   total = money PHẢI NHẤT · unit = money kế · COO = token 2 chữ hoa · qty = số (giữa COO và unit)
 *   part  = token đầu sau PO# có CHỮ + dấu '-'/'.' · mô tả = token cùng cột part, DÒNG DƯỚI.
 * Footer bám NHÃN: "Shipment Total", "Currency", "Freight", "Total Packages".
 * Toạ độ CHUẨN HOÁ 0..1. File SCAN (không text) → rỗng.
 */
@Slf4j
@Component
public class EcusSciParser {

    public static final String SO_HOA_DON      = "so_hoa_don";
    public static final String TONG_TRI_GIA_HD = "tong_tri_gia_hoa_don";
    public static final String INCO_TERMS      = "inco_terms";
    public static final String CURRENCY        = "ma_dong_tien";
    public static final String FREIGHT         = "freight";
    public static final String PACKAGES        = "so_kien";          // NEW (Total Packages)
    public static final String ITEM_PART       = "item.part_no";
    public static final String ITEM_DESC       = "item.description";
    public static final String ITEM_QTY        = "item.so_luong";
    public static final String ITEM_VALUE      = "item.tri_gia";
    public static final String ITEM_XUATXU     = "item.xuat_xu";

    public record SciField(String key, Integer lineIndex, String value, int page,
                           double bx, double by, double bw, double bh) {}

    private record Word(String text, float x0, float x1, float top, float bottom) {
        float cy() { return (top + bottom) / 2; }
    }

    private static final float PO_MAX    = 0.15f;
    private static final float BASE_TOL  = 4.5f;                       // cùng dòng khi |baseline|<=4.5pt
    private static final float DESC_DY_MIN = 8f, DESC_DY_MAX = 26f;    // mô tả: baseline dưới part
    private static final Pattern PO    = Pattern.compile("\\d{6,9}(-\\d+)?");
    private static final Pattern MONEY = Pattern.compile("[\\d,]*\\.\\d+");
    private static final Pattern COO   = Pattern.compile("[A-Z]{2}");
    private static final Pattern QTY   = Pattern.compile("\\d+(PCS|PCE)?");

    public List<SciField> parse(Path pdf) {
        List<SciField> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            int n = doc.getNumberOfPages();
            List<List<Word>> pages = new ArrayList<>();
            List<float[]> dims = new ArrayList<>();
            for (int p = 0; p < n; p++) {
                PDPage page = doc.getPage(p);
                float pw = page.getCropBox().getWidth(), ph = page.getCropBox().getHeight();
                if (pw <= 0 || ph <= 0) { pages.add(List.of()); dims.add(new float[]{1, 1}); continue; }
                pages.add(words(doc, p + 1));
                dims.add(new float[]{pw, ph});
            }
            if (pages.stream().allMatch(List::isEmpty)) return List.of(); // scan

            int li = 0;
            for (int p = 0; p < n; p++) li = parseRows(pages.get(p), p, dims.get(p)[0], dims.get(p)[1], li, out);
            final List<Word> p0 = pages.get(0); final float[] d0 = dims.get(0);
            safe(() -> header(p0, d0[0], d0[1], out));
            int last = n - 1; final List<Word> pL = pages.get(last); final float[] dL = dims.get(last);
            safe(() -> footer(pL, dL[0], dL[1], last, out));
        } catch (Exception e) {
            log.warn("EcusSciParser lỗi {}: {}", pdf.getFileName(), e.getMessage());
            return out;
        }
        return out;
    }

    private interface Block { void run(); }
    private void safe(Block b) { try { b.run(); } catch (Exception e) { log.warn("SCI section lỗi: {}", e.getMessage()); } }

    // ─────────── Dòng hàng: nhận ô theo kiểu giá trị ───────────
    private int parseRows(List<Word> words, int page, float pw, float ph, int li, List<SciField> out) {
        for (Word a : words) {
            if (!(PO.matcher(a.text()).matches() && a.x0() / pw < PO_MAX)) continue; // anchor PO#
            float B = a.bottom();
            List<Word> row = new ArrayList<>();
            for (Word w : words) if (w != a && Math.abs(w.bottom() - B) <= BASE_TOL) row.add(w);

            // money → total (phải nhất) + unit (kế)
            List<Word> money = new ArrayList<>();
            for (Word w : row) if (MONEY.matcher(w.text()).matches()) money.add(w);
            money.sort(Comparator.comparingDouble(Word::x0));
            Word total = money.isEmpty() ? null : money.get(money.size() - 1);
            Word unit  = money.size() >= 2 ? money.get(money.size() - 2) : null;
            // COO = 2 chữ hoa
            Word coo = null;
            for (Word w : row) if (COO.matcher(w.text()).matches()) { coo = w; break; }
            // part = token đầu sau PO# có chữ + dấu '-'/'.'
            Word part = null;
            for (Word w : row) {
                if (w.x0() <= a.x1()) continue;
                if (w.text().length() < 5) continue;
                if (!w.text().matches(".*[A-Za-z].*") || !w.text().matches(".*[-.].*")) continue;
                if (part == null || w.x0() < part.x0()) part = w;
            }
            if (part == null || total == null) continue; // bỏ dòng rác (vd dòng tổng HTS)
            // qty = số (strip PCS) nằm GIỮA COO và unit
            Word qty = null;
            if (coo != null) {
                for (Word w : row) {
                    if (w.x0() <= coo.x0()) continue;
                    if (unit != null && w.x0() >= unit.x0()) continue;
                    if (!QTY.matcher(w.text().replace(",", "")).matches()) continue;
                    if (qty == null || w.x0() < qty.x0()) qty = w;
                }
            }
            // Mô tả = GỘP mọi từ/mảnh nằm trong CỘT part, ở BĂNG dòng ngay dưới part number
            // (dy ∈ [DESC_DY_MIN, DESC_DY_MAX]). KHÔNG neo theo baseline của 1 từ (PDFBox có thể
            // tách chữ với baseline lệch nhau → trước đây chỉ còn 1 mảnh 5px). colRight đặt giữa
            // mép phải mô tả và cột HTS/ECCN (vd "EAR99") để không gộp nhầm sang cột HTS.
            float colLeft  = part.x0() - 8f;
            float colRight = part.x0() + pw * 0.22f;
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -1f, maxY = -1f;
            StringBuilder sb = new StringBuilder();
            List<Word> band = new ArrayList<>();
            for (Word w : words) {
                float dy = w.bottom() - B;
                if (dy < DESC_DY_MIN || dy > DESC_DY_MAX) continue;
                if (w.x0() < colLeft || w.x0() > colRight) continue;
                band.add(w);
            }
            band.sort(Comparator.comparingDouble(Word::x0));
            for (Word w : band) {
                minX = Math.min(minX, w.x0()); minY = Math.min(minY, w.top());
                maxX = Math.max(maxX, w.x1()); maxY = Math.max(maxY, w.bottom());
                if (sb.length() > 0) sb.append(' ');
                sb.append(w.text());
            }
            Word desc = (maxX > minX) ? new Word(sb.toString(), minX, maxX, minY, maxY) : null;

            addItem(out, ITEM_PART,   li, part.text(), part, page, pw, ph);
            addItem(out, ITEM_DESC,   li, desc == null ? null : desc.text(), desc, page, pw, ph);
            addItem(out, ITEM_QTY,    li, qty  == null ? null : digits(qty.text()), qty, page, pw, ph);
            addItem(out, ITEM_VALUE,  li, total.text(), total, page, pw, ph);
            addItem(out, ITEM_XUATXU, li, coo  == null ? null : coo.text(), coo, page, pw, ph);
            li++;
        }
        return li;
    }

    private void header(List<Word> ws, float pw, float ph, List<SciField> out) {
        addHeader(out, SO_HOA_DON, rightOf(ws, "CommercialInvoiceNumber"), pw, ph);
        addHeader(out, INCO_TERMS, rightOf(ws, "INCOTerms"), pw, ph);
    }

    // ─────────── Footer bám nhãn ───────────
    private void footer(List<Word> ws, float pw, float ph, int page, List<SciField> out) {
        // Shipment Total: money fx>0.84 GẦN nhãn nhất (cùng dòng bên phải HOẶC dòng dưới).
        Word st = label2(ws, "Shipment", "Total");
        if (st != null) {
            Word best = null; float bestDy = Float.MAX_VALUE;
            for (Word w : ws) {
                if (w.x0() / pw <= 0.84f) continue;
                if (!MONEY.matcher(w.text()).matches()) continue;
                if (w.cy() < st.top() - 3f || w.cy() > st.bottom() + 16f) continue; // cùng dòng / dưới
                float dy = Math.abs(w.cy() - st.cy());
                if (dy < bestDy) { bestDy = dy; best = w; }
            }
            if (best != null) out.add(toField(TONG_TRI_GIA_HD, null, best.text(), best, page, pw, ph));
        }
        // Currency: token VIẾT HOA (2-4 chữ) nằm DƯỚI nhãn "Currency", gần cột nhãn nhất.
        Word cur = find(ws, "Currency");
        if (cur != null) {
            Word best = null; float bestDx = Float.MAX_VALUE;
            for (Word w : ws) {
                float dy = w.bottom() - cur.bottom();
                if (dy <= 2f || dy >= 16f) continue;
                if (Math.abs(w.x0() - cur.x0()) / pw > 0.12f) continue;
                String code = w.text().replaceAll("[^A-Za-z]", "");
                if (!code.matches("[A-Z]{2,4}") || !code.equals(code.toUpperCase())) continue;
                float dx = Math.abs(w.x0() - cur.x0());
                if (dx < bestDx) { bestDx = dx; best = w; }
            }
            if (best != null) {
                String code = best.text().replaceAll("[^A-Za-z]", "").toUpperCase();
                out.add(toField(CURRENCY, null, code, best, page, pw, ph));
            }
        }
        // Freight: money cùng dòng bên phải nhãn "Freight".
        Word fr = find(ws, "Freight");
        if (fr != null) {
            Word best = null;
            for (Word w : ws) {
                if (Math.abs(w.bottom() - fr.bottom()) > 4f) continue;
                if (w.x0() <= fr.x1() || w.x0() / pw <= 0.84f) continue;
                if (!MONEY.matcher(w.text()).matches()) continue;
                if (best == null || w.x0() < best.x0()) best = w;
            }
            if (best != null) out.add(toField(FREIGHT, null, best.text(), best, page, pw, ph));
        }
        // Số kiện: CHỈ lấy số ở vùng "Total Packages" + "BOX" (vd "2BOX" gộp, hoặc "1" + "BOX"
        // tách). KHÔNG lấy số lạc như "1 of 1" (số trang) — nhờ điều kiện BOX + gần cột nhãn.
        Word pk = find(ws, "Packages");
        if (pk != null) {
            Word best = null;
            for (Word w : ws) {
                float dy = w.bottom() - pk.bottom();
                if (dy <= 2f || dy >= 18f) continue;
                if (Math.abs(w.x0() - pk.x0()) / pw > 0.12f) continue;
                String t = w.text().replace(" ", "");
                boolean nbox   = t.matches("\\d+BOX");                 // "2BOX" (gộp)
                boolean nAlone = t.matches("\\d+") && hasBoxRight(ws, w); // "1" có "BOX" kề phải
                if (!nbox && !nAlone) continue;
                if (best == null || w.bottom() < best.bottom()) best = w;
            }
            if (best != null) out.add(toField(PACKAGES, null, digits(best.text()), best, page, pw, ph));
        }
    }

    private Word find(List<Word> ws, String sub) {
        for (Word w : ws) if (w.text().replace(" ", "").contains(sub)) return w;
        return null;
    }

    /** Có token "BOX" nằm NGAY BÊN PHẢI (cùng dòng) từ w không — để xác nhận vùng "N BOX". */
    private boolean hasBoxRight(List<Word> ws, Word w) {
        for (Word b : ws) {
            if (!b.text().replace(" ", "").equals("BOX")) continue;
            if (Math.abs(b.bottom() - w.bottom()) > 4f) continue;
            if (b.x0() >= w.x1() - 2f && (b.x0() - w.x1()) < 30f) return true;
        }
        return false;
    }

    /** Nhãn 2 từ liền nhau cùng dòng (vd "Shipment"+"Total"). Trả 1 Word bao cả 2. */
    private Word label2(List<Word> ws, String a, String b) {
        Word one = find(ws, a + b);
        if (one != null) return one;
        for (Word w : ws) {
            if (!w.text().replace(" ", "").equals(a)) continue;
            for (Word w2 : ws) {
                if (!w2.text().replace(" ", "").equals(b)) continue;
                if (Math.abs(w2.bottom() - w.bottom()) < 3f && w2.x0() > w.x1() && (w2.x0() - w.x1()) < 30f) {
                    return new Word(a + b, w.x0(), w2.x1(), w.top(), w.bottom());
                }
            }
        }
        return null;
    }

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
            float gap = c.x0() - prevX1;
            boolean adjacent = sameLine && gap <= 3f && gap >= -1.5f;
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

    private void addItem(List<SciField> out, String key, int li, String value, Word w, int page, float pw, float ph) {
        if (value == null || value.isBlank() || w == null) return;
        out.add(toField(key, li, value, w, page, pw, ph));
    }

    private void addHeader(List<SciField> out, String key, Word w, float pw, float ph) {
        if (w == null) return;
        out.add(toField(key, null, w.text(), w, 0, pw, ph));
    }

    private SciField toField(String key, Integer li, String value, Word w, int page, float pw, float ph) {
        return new SciField(key, li, value, page,
                w.x0() / pw, w.top() / ph,
                (w.x1() - w.x0()) / pw, Math.max(1f, w.bottom() - w.top()) / ph);
    }

    private static String digits(String s) { return s == null ? "" : s.replaceAll("[^0-9]", ""); }
}
