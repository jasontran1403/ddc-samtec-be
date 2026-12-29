package com.ddc.reconcile.ecus;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * HANDOFF v5 — Index TEXT + BBOX của 1 file PDF, để ĐỊNH VỊ giá trị AI trong chứng từ
 * mà KHÔNG cần model trả toạ độ (vision bbox không đáng tin).
 *
 * Dùng text-layer của PDF (PDFBox {@link PDFTextStripper}): gom glyph thành "từ", lấy
 * bbox mỗi từ, scale sang PIXEL ở {@link #DEFAULT_DPI} (khớp ảnh render cùng DPI).
 * {@link #locate(String)} ghép các từ liền kề tìm giá trị → bbox union + score.
 *
 * PDF scan (AWB ảnh, không có text-layer) → {@link #hasText()} = false, locate trả null.
 */
public class PdfWordIndex {

    public static final int DEFAULT_DPI = 150;
    private static final float SCALE = DEFAULT_DPI / 72f;

    public record Word(int page, String norm, float x, float y, float w, float h) {}
    public record Hit(int page, int[] bbox, int score) {}

    private final List<Word> words = new ArrayList<>();
    private final List<int[]> pageSizes = new ArrayList<>(); // [w_px, h_px]
    private int pageCount = 0;

    public int pageCount() { return pageCount; }
    public List<int[]> pageSizes() { return pageSizes; }
    public boolean hasText() { return !words.isEmpty(); }

    public static PdfWordIndex build(Path pdf) throws Exception {
        return build(pdf, Integer.MAX_VALUE);
    }

    /** maxPages: chỉ index + đếm tối đa bấy nhiêu trang (vd notice chỉ cần trang 1). */
    public static PdfWordIndex build(Path pdf, int maxPages) throws Exception {
        PdfWordIndex idx = new PdfWordIndex();
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            idx.pageCount = Math.min(doc.getNumberOfPages(), Math.max(1, maxPages));
            for (int i = 0; i < idx.pageCount; i++) {
                PDPage p = doc.getPage(i);
                PDRectangle box = p.getCropBox();
                idx.pageSizes.add(new int[]{
                        Math.round(box.getWidth() * SCALE),
                        Math.round(box.getHeight() * SCALE)});
            }
            Collector c = new Collector(idx);
            c.setSortByPosition(true);
            c.setStartPage(1);
            c.setEndPage(idx.pageCount);   // chỉ xử lý tới maxPages
            c.getText(doc); // kích hoạt writeString cho từng trang
        }
        return idx;
    }

    /** normalize: chỉ giữ chữ-số, uppercase (bỏ dấu cách, dấu câu). */
    static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (char ch : s.toUpperCase().toCharArray()) {
            if (Character.isLetterOrDigit(ch)) sb.append(ch);
        }
        return sb.toString();
    }

    /**
     * Tìm {@code rawValue} trong index. Ghép tối đa 12 từ liền kề cùng trang; khi chuỗi
     * normalize khớp/chứa target → trả bbox union (px) + score (100 khớp đúng, 90 chứa,
     * 70 khớp một phần). Không thấy → null.
     */
    public Hit locate(String rawValue) {
        List<Hit> hits = collectHits(norm(rawValue));
        Hit best = null;
        int bestW = Integer.MAX_VALUE;
        for (Hit h : hits) {
            if (best == null || h.score() > best.score()
                    || (h.score() == best.score() && h.bbox()[2] < bestW)) {
                best = h;
                bestW = h.bbox()[2];
            }
        }
        return best;
    }

    /**
     * Như {@link #locate} nhưng khi value xuất hiện NHIỀU chỗ, ưu tiên occurrence Ở TRÊN CÙNG
     * (top nhỏ nhất) — dùng cho Mã địa điểm lưu kho trên Thông báo hàng đến: lấy trong BẢNG
     * khai báo VNACCS (ở trên), KHÔNG lấy trong đoạn LƯU Ý (ở dưới).
     */
    public Hit locateTopmost(String rawValue) {
        List<Hit> hits = collectHits(norm(rawValue));
        Hit best = null;
        for (Hit h : hits) {
            if (h.score() < 90) continue;                 // chỉ xét match chắc chắn
            if (best == null || h.bbox()[1] < best.bbox()[1]
                    || (h.bbox()[1] == best.bbox()[1] && h.bbox()[2] < best.bbox()[2])) {
                best = h;
            }
        }
        return best != null ? best : locate(rawValue);
    }

    /**
     * Định vị giá trị NHIỀU DÒNG (vd địa chỉ "A / B / C / D"): định vị từng phần rồi GỘP bbox
     * các phần nằm cùng trang & gần nhau theo chiều dọc. Tránh lỗi full-join không khớp.
     */
    public Hit locateMulti(List<String> parts) {
        List<Hit> found = new ArrayList<>();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            Hit h = locate(p);
            if (h != null && h.score() >= 90) found.add(h);
        }
        if (found.isEmpty()) return null;
        // Neo theo phần đầu tiên tìm được; gộp các phần cùng trang, cách ≤ ~140px (vài dòng).
        Hit anchor = found.get(0);
        int page = anchor.page();
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = 0, maxY = 0, cnt = 0;
        for (Hit h : found) {
            if (h.page() != page) continue;
            if (Math.abs(h.bbox()[1] - anchor.bbox()[1]) > 140) continue;
            minX = Math.min(minX, h.bbox()[0]);
            minY = Math.min(minY, h.bbox()[1]);
            maxX = Math.max(maxX, h.bbox()[0] + h.bbox()[2]);
            maxY = Math.max(maxY, h.bbox()[1] + h.bbox()[3]);
            cnt++;
        }
        if (cnt == 0) return anchor;
        return new Hit(page, new int[]{minX, minY, maxX - minX, maxY - minY}, cnt >= 2 ? 100 : 90);
    }

    /** Thu mọi match (score>0) của target — mỗi vị trí bắt đầu giữ match tốt nhất của nó. */
    private List<Hit> collectHits(String target) {
        List<Hit> out = new ArrayList<>();
        if (target.isEmpty() || words.isEmpty()) return out;
        for (int i = 0; i < words.size(); i++) {
            Word w0 = words.get(i);
            if (w0.norm().isEmpty()) continue;
            StringBuilder acc = new StringBuilder();
            float minX = w0.x(), minY = w0.y(), maxX = w0.x() + w0.w(), maxY = w0.y() + w0.h();
            int startScore = -1;
            int[] startBox = null;
            for (int j = i; j < words.size() && j < i + 12; j++) {
                Word wj = words.get(j);
                if (wj.page() != w0.page()) break;
                acc.append(wj.norm());
                minX = Math.min(minX, wj.x());
                minY = Math.min(minY, wj.y());
                maxX = Math.max(maxX, wj.x() + wj.w());
                maxY = Math.max(maxY, wj.y() + wj.h());
                String a = acc.toString();
                int score = -1;
                if (a.equals(target)) score = 100;
                else if (a.contains(target)) score = 90;
                else if (target.startsWith(a) && a.length() >= target.length() * 0.6) score = 70;
                if (score > startScore) {
                    startScore = score;
                    startBox = new int[]{Math.round(minX), Math.round(minY),
                            Math.round(maxX - minX), Math.round(maxY - minY)};
                }
                if (score == 100) break;
                if (score >= 90 || a.length() >= target.length()) break;
            }
            if (startBox != null && startScore > 0) out.add(new Hit(w0.page(), startBox, startScore));
        }
        return out;
    }

    /** PDFTextStripper subclass: gom glyph → từ + bbox (px). */
    private static final class Collector extends PDFTextStripper {
        private final PdfWordIndex idx;
        Collector(PdfWordIndex idx) throws Exception { super(); this.idx = idx; }

        @Override
        protected void writeString(String string, List<TextPosition> positions) {
            if (positions.isEmpty()) return;
            int page = getCurrentPageNo() - 1; // 1-based → 0-based
            StringBuilder cur = new StringBuilder();
            float minX = 0, minY = 0, maxX = 0, maxY = 0;
            boolean open = false;
            for (TextPosition tp : positions) {
                String ch = tp.getUnicode();
                if (ch == null || ch.isBlank()) {
                    flush(page, cur, minX, minY, maxX, maxY, open);
                    cur.setLength(0); open = false;
                    continue;
                }
                float h = tp.getHeightDir() * SCALE;
                float x = tp.getXDirAdj() * SCALE;
                float y = tp.getYDirAdj() * SCALE - h; // top của glyph (origin top-left)
                float w = tp.getWidthDirAdj() * SCALE;
                if (!open) { minX = x; minY = y; maxX = x + w; maxY = y + h; open = true; }
                else {
                    minX = Math.min(minX, x); minY = Math.min(minY, y);
                    maxX = Math.max(maxX, x + w); maxY = Math.max(maxY, y + h);
                }
                cur.append(ch);
            }
            flush(page, cur, minX, minY, maxX, maxY, open);
        }

        private void flush(int page, StringBuilder cur,
                           float minX, float minY, float maxX, float maxY, boolean open) {
            if (!open || cur.length() == 0) return;
            String n = norm(cur.toString());
            if (n.isEmpty()) return;
            idx.words.add(new Word(page, n, minX, minY, maxX - minX, maxY - minY));
        }
    }
}
