package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * HANDOFF v5 (Phase #5) — Index TỪ + BBOX lấy từ kết quả PaddleOCR (service ngoài),
 * dùng để ĐỊNH VỊ giá trị AI trên chứng từ SCAN (AWB) — nơi PDF không có text-layer.
 *
 * AI chỉ trả GIÁ TRỊ; OCR trả TEXT + tọa độ (có thể đọc SAI: WAYBILL→WAY8ILL, 107.0→1070).
 * Vì vậy {@link #locate} dùng FUZZY (Levenshtein theo cửa sổ) + gộp từ liền kề cùng dòng,
 * nên lệch vài ký tự vẫn khớp đúng vùng. Chỉ cần đúng VỊ TRÍ để highlight.
 *
 * Toạ độ OCR chuẩn hoá 0..1 (box_norm) theo ẢNH OCR. Ảnh OCR cùng hướng/tỉ lệ với trang
 * render preview (150 DPI) → nhân box_norm với kích thước px trang preview là ra bbox khớp.
 *
 * JSON mỗi doc (lưu ở cột ocr_json của invoice):
 *   { "width":3000, "height":2140, "words":[ {"text":"...","box_norm":[x0,y0,x1,y1],"cy":..}, ... ] }
 */
public class OcrWordIndex {

    private record W(String norm, double x0, double y0, double x1, double y1, double cy) {}

    private final List<W> words = new ArrayList<>();
    private int width = 0, height = 0;   // kích thước ẢNH OCR (px) — để map box_norm
    private String imageFile = null;      // đường dẫn ảnh OCR đã xoay (reconcile hiển thị)

    public boolean isEmpty() { return words.isEmpty(); }
    public int width() { return width; }
    public int height() { return height; }
    public String imageFile() { return imageFile; }

    /** Dựng từ JsonNode của 1 doc (phần ocr_json[role]). null/empty → index rỗng. */
    public static OcrWordIndex fromDoc(JsonNode docNode) {
        OcrWordIndex idx = new OcrWordIndex();
        if (docNode == null || !docNode.has("words")) return idx;
        idx.width = docNode.path("width").asInt(0);
        idx.height = docNode.path("height").asInt(0);
        String imf = docNode.path("image_file").asText("");
        idx.imageFile = imf.isBlank() ? null : imf;
        for (JsonNode w : docNode.get("words")) {
            JsonNode b = w.get("box_norm");
            if (b == null || b.size() < 4) continue;
            String n = norm(w.path("text").asText(""));
            if (n.isEmpty()) continue;
            double x0 = b.get(0).asDouble(), y0 = b.get(1).asDouble(),
                    x1 = b.get(2).asDouble(), y1 = b.get(3).asDouble();
            double cy = w.has("cy") ? w.get("cy").asDouble() : (y0 + y1) / 2;
            idx.words.add(new W(n, x0, y0, x1, y1, cy));
        }
        return idx;
    }

    public record Hit(int[] bbox, int score) {}

    /**
     * Tìm {@code value} (fuzzy) trong index → bbox PIXEL theo kích thước trang (wpx,hpx).
     * Gộp tối đa 4 từ liền kề cùng dòng; chọn similarity cao nhất, hoà thì span NGẮN hơn.
     * score = round(sim*100). Không đạt ngưỡng → null.
     */
    public Hit locate(String value, int wpx, int hpx) {
        String target = norm(value);
        if (target.isEmpty() || words.isEmpty()) return null;

        double bestSim = -1; int bestWords = Integer.MAX_VALUE, bestLen = Integer.MAX_VALUE;
        double[] bestBox = null;

        for (int i = 0; i < words.size(); i++) {
            W w0 = words.get(i);
            StringBuilder span = new StringBuilder();
            double x0 = w0.x0(), y0 = w0.y0(), x1 = w0.x1(), y1 = w0.y1();
            for (int j = i; j < words.size() && j < i + 4; j++) {
                W wj = words.get(j);
                if (j > i && Math.abs(wj.cy() - w0.cy()) > 0.02) break; // khác dòng
                span.append(wj.norm());
                x0 = Math.min(x0, wj.x0()); y0 = Math.min(y0, wj.y0());
                x1 = Math.max(x1, wj.x1()); y1 = Math.max(y1, wj.y1());
                double sim = bestWindowSim(span.toString(), target);
                int nWords = j - i + 1, len = span.length();
                // ưu tiên: sim cao hơn; hoà → ít từ hơn; hoà nữa → span ngắn hơn (box khít)
                if (sim > bestSim + 1e-9
                        || (Math.abs(sim - bestSim) <= 1e-9
                        && (nWords < bestWords || (nWords == bestWords && len < bestLen)))) {
                    bestSim = sim; bestWords = nWords; bestLen = len;
                    bestBox = new double[]{x0, y0, x1, y1};
                }
                if (span.length() > target.length() + 6) break;
            }
        }
        if (bestBox == null || bestSim < 0.6) return null;
        int[] px = new int[]{
                (int) Math.round(bestBox[0] * wpx),
                (int) Math.round(bestBox[1] * hpx),
                (int) Math.round((bestBox[2] - bestBox[0]) * wpx),
                (int) Math.round((bestBox[3] - bestBox[1]) * hpx)};
        return new Hit(px, (int) Math.round(bestSim * 100));
    }

    // ───────────────────── ĐỊNH VỊ THEO NHÃN (anchor) — XUẤT KHẨU ─────────────────────
    // Giá trị ngắn/mơ hồ ("1", "USD", "MY"...) khớp fuzzy value-only sẽ trúng NHIỀU chỗ
    // (vd "1 of 1", "Unit Price (USD)") → highlight sai ô. Vì vậy với các field có NHÃN cố
    // định trên Commercial Invoice ta neo value theo nhãn: tìm nhãn trước, rồi chọn ứng viên
    // value GẦN nhãn nhất theo quan hệ không gian (NEAR/RIGHT/BELOW).
    public static final int NEAR = 0;   // gần tâm nhất (nhãn & value cùng ô / cạnh nhau)
    public static final int RIGHT = 1;  // value cùng dòng, bên PHẢI nhãn (vd "Ship Date: <date>")
    public static final int BELOW = 2;  // value NGAY DƯỚI nhãn (vd "Total Packages" / "1 BOX")

    /** 1 ứng viên span (đã gộp từ liền kề) + box chuẩn hoá 0..1 + similarity. */
    private record Cand(double x0, double y0, double x1, double y1, double cy, double sim) {}

    /** Overload: định vị theo DANH SÁCH biến thể value (vd ngày dd/MM/yyyy + ISO yyyy-MM-dd). */
    public Hit locate(java.util.List<String> variants, int wpx, int hpx) {
        Cand best = bestCandidate(variants, 0.6);
        if (best == null) return null;
        return new Hit(toPx(best, wpx, hpx), (int) Math.round(best.sim() * 100));
    }

    /**
     * Định vị value (các biến thể) NEO theo nhãn. Tìm nhãn (labels) + mọi ứng viên value,
     * chọn value hợp quan hệ {@code mode} & gần nhãn nhất. Có nhãn khớp → vị trí ĐÁNG TIN
     * → score cao (xanh). Không thấy nhãn → trả null để caller fallback sang value-only.
     */
    public Hit locateNear(java.util.List<String> variants, java.util.List<String> labels,
                          int wpx, int hpx, int mode) {
        java.util.List<Cand> vals = scanCandidates(variants, 0.55);
        java.util.List<Cand> anch = scanCandidates(labels, 0.72);
        if (vals.isEmpty() || anch.isEmpty()) return null;

        Cand best = null; double bestScore = -1, bestDist = 0;
        for (Cand v : vals) {
            double vcx = (v.x0() + v.x1()) / 2.0;
            double dmin = Double.MAX_VALUE;
            for (Cand a : anch) {
                double acx = (a.x0() + a.x1()) / 2.0;
                boolean ok; double d;
                switch (mode) {
                    case RIGHT -> {
                        ok = Math.abs(v.cy() - a.cy()) <= 0.025 && v.x0() >= a.x0() - 0.01;
                        d = Math.abs(v.x0() - a.x1());
                    }
                    case BELOW -> {
                        double lo = Math.max(v.x0(), a.x0()), hi = Math.min(v.x1(), a.x1());
                        ok = v.cy() >= a.cy() - 0.005 && (hi - lo) > -0.02;
                        d = Math.abs(v.y0() - a.y1()) + Math.abs(vcx - acx) * 0.6;
                    }
                    default -> { ok = true; d = Math.hypot(vcx - acx, v.cy() - a.cy()); }
                }
                if (ok) dmin = Math.min(dmin, d);
            }
            if (dmin == Double.MAX_VALUE) continue;
            double prox = 1.0 / (1.0 + dmin * 6.0);
            double sc = v.sim() * 0.55 + prox * 0.45;
            if (sc > bestScore) { bestScore = sc; best = v; bestDist = dmin; }
        }
        if (best == null) return null;
        // Neo được theo nhãn → vị trí tin cậy: score tối thiểu 90 (xanh), value khớp tốt → 100.
        int score = Math.max(90, (int) Math.round(best.sim() * 100));
        if (bestDist > 0.12) score = Math.min(score, 84); // nhãn ở xa bất thường → cảnh báo nhẹ
        return new Hit(toPx(best, wpx, hpx), Math.min(100, score));
    }

    /** Định vị value trong 1 DẢI ngang quanh {@code cyTarget} (±band) — khoá theo DÒNG hàng. */
    public Hit locateInBand(java.util.List<String> variants, double cyTarget, double band,
                            int wpx, int hpx) {
        java.util.List<Cand> vals = scanCandidates(variants, 0.6);
        Cand best = null; double bestSim = -1;
        for (Cand v : vals) {
            if (Math.abs(v.cy() - cyTarget) > band) continue;
            if (v.sim() > bestSim) { bestSim = v.sim(); best = v; }
        }
        if (best == null) return null;
        return new Hit(toPx(best, wpx, hpx), (int) Math.round(best.sim() * 100));
    }

    /** cy (chuẩn hoá 0..1) của box px theo chiều cao ảnh — để khoá dòng hàng. */
    public static double cyOf(int[] boxPx, int hpx) {
        if (boxPx == null || hpx <= 0) return -1;
        return (boxPx[1] + boxPx[3] / 2.0) / hpx;
    }

    private Cand bestCandidate(java.util.List<String> variants, double minSim) {
        Cand best = null; double bestSim = -1;
        for (Cand c : scanCandidates(variants, minSim)) {
            if (c.sim() > bestSim) { bestSim = c.sim(); best = c; }
        }
        return best;
    }

    /** Quét mọi ứng viên span (gộp ≤4 từ cùng dòng) khớp ÍT NHẤT 1 biến thể ≥ minSim. */
    private java.util.List<Cand> scanCandidates(java.util.List<String> targets, double minSim) {
        java.util.List<Cand> out = new ArrayList<>();
        java.util.List<String> tn = new ArrayList<>();
        int maxLen = 0;
        for (String t : targets) { String n = norm(t); if (!n.isEmpty()) { tn.add(n); maxLen = Math.max(maxLen, n.length()); } }
        if (tn.isEmpty() || words.isEmpty()) return out;
        for (int i = 0; i < words.size(); i++) {
            W w0 = words.get(i);
            StringBuilder span = new StringBuilder();
            double x0 = w0.x0(), y0 = w0.y0(), x1 = w0.x1(), y1 = w0.y1();
            double bestSim = -1, bx0 = x0, by0 = y0, bx1 = x1, by1 = y1;
            for (int j = i; j < words.size() && j < i + 4; j++) {
                W wj = words.get(j);
                if (j > i && Math.abs(wj.cy() - w0.cy()) > 0.02) break; // khác dòng
                span.append(wj.norm());
                x0 = Math.min(x0, wj.x0()); y0 = Math.min(y0, wj.y0());
                x1 = Math.max(x1, wj.x1()); y1 = Math.max(y1, wj.y1());
                double sim = 0;
                for (String t : tn) sim = Math.max(sim, bestWindowSim(span.toString(), t));
                if (sim > bestSim) { bestSim = sim; bx0 = x0; by0 = y0; bx1 = x1; by1 = y1; }
                if (span.length() > maxLen + 6) break;
            }
            if (bestSim >= minSim) out.add(new Cand(bx0, by0, bx1, by1, (by0 + by1) / 2.0, bestSim));
        }
        return out;
    }

    private static int[] toPx(Cand c, int wpx, int hpx) {
        return new int[]{
                (int) Math.round(c.x0() * wpx),
                (int) Math.round(c.y0() * hpx),
                (int) Math.round((c.x1() - c.x0()) * wpx),
                (int) Math.round((c.y1() - c.y0()) * hpx)};
    }

    /** Chuẩn hoá: giữ chữ-số, uppercase. */
    static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toUpperCase().toCharArray()) if (Character.isLetterOrDigit(c)) sb.append(c);
        return sb.toString();
    }

    /** Fuzzy containment: min edit-distance của 1 cửa sổ ~len(target) trong span → similarity. */
    private static double bestWindowSim(String span, String target) {
        int L = target.length();
        if (L == 0) return 0;
        if (span.length() <= L) return 1 - (double) edit(span, target) / L;
        int best = Integer.MAX_VALUE;
        for (int i = 0; i + L <= span.length(); i++) {
            best = Math.min(best, edit(span.substring(i, i + L), target));
            if (best == 0) return 1.0;
        }
        // cho phép cửa sổ dài hơn 1-2 ký tự (số có khoảng/ký tự thừa khi OCR)
        for (int i = 0; i + L < span.length(); i++) {
            best = Math.min(best, edit(span.substring(i, Math.min(i + L + 2, span.length())), target));
        }
        return 1 - (double) best / L;
    }

    private static int edit(String a, String b) {
        int m = a.length(), n = b.length();
        if (m == 0) return n;
        if (n == 0) return m;
        int[] prev = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            int[] cur = new int[n + 1];
            cur[0] = i;
            for (int j = 1; j <= n; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost);
            }
            prev = cur;
        }
        return prev[n];
    }
}