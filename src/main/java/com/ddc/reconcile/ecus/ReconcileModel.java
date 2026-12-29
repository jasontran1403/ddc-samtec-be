package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * HANDOFF v5 — Model ĐỐI CHIẾU (reconcile) cho USER tool.
 *
 * Backend dựng sẵn toàn bộ field cần đối chiếu cho 1 invoice đã trích xuất data:
 * mỗi field có value + NGUỒN (cố định/quy tắc/khi tạo extract/cần nhập/lịch sử/AI) +
 * NOTE giải thích + SCORE (heuristic đối chiếu text với chứng từ) + vị trí trong chứng
 * từ (doc/page/bbox px) để UI highlight. Rust USER CHỈ render model này.
 *
 * Toạ độ bbox tính bằng PIXEL ở DPI chuẩn (xem {@link PdfWordIndex#DEFAULT_DPI}) — khớp
 * với ảnh trang render từ endpoint /api/user/reconcile/{invoiceNo}/page/{doc}/{page}.
 *
 * Field JSON để snake_case (đồng bộ EcusExportDto) cho Rust serde dễ map.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ReconcileModel {

    private String invoice_no;
    private String flow;              // IMPORT | EXPORT
    private String folder_name;
    private boolean has_ai_data;      // false → chưa trích xuất, chỉ hiện field cố định/quy tắc
    private List<Doc> docs;           // chứng từ đính kèm (preview bên phải)
    private List<Section> sections;
    private List<Item> items;         // dòng hàng (hàng hóa) — render bảng riêng

    /** 1 dòng hàng (line item) từ hóa đơn — mỗi ô có bbox riêng để highlight đúng ô. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Item {
        private int idx;              // số thứ tự (1-based)
        private String part_number;
        private String description;
        private String so_luong;
        private String don_gia;
        private String tri_gia;
        private String xuat_xu;
        private Integer score;        // mức định vị tổng (100 nếu parser SCI khớp)
        private String doc;           // SCI | MAIN
        private Integer page;         // trang chứa dòng
        // bbox từng ô (px @150 DPI); null nếu ô đó không định vị được
        private int[] bbox_part;
        private int[] bbox_description;   // mô tả hàng (dòng dưới part)
        private int[] bbox_so_luong;
        private int[] bbox_tri_gia;
        private int[] bbox_xuat_xu;
        // Score RIÊNG từng ô (0..100); null nếu ô đó không định vị được. Dùng cho chấm điểm
        // + màu highlight theo TỪNG ô khi user click (XK fuzzy-match từng ô độ tin cậy khác nhau).
        private Integer score_part;
        private Integer score_description;
        private Integer score_so_luong;
        private Integer score_tri_gia;
        private Integer score_xuat_xu;
    }

    /** Một chứng từ xem được bên phải (SCI / AWB / NOTICE / MAIN). */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Doc {
        private String id;            // SCI | AWB | NOTICE | MAIN
        private String label;         // "SCI (Hóa đơn)" ...
        private String kind;          // pdf | text   (text = docx notice, không có ảnh/bbox)
        private int page_count;       // số trang ảnh (0 nếu kind=text)
        private List<int[]> page_sizes; // [w_px, h_px] mỗi trang (DPI chuẩn)
        private boolean has_text;     // false = scan (vd AWB) → không định vị được bbox
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Section {
        private String title;
        private List<Field> fields;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Field {
        private String key;           // định danh ổn định
        private String label;         // nhãn hiển thị
        private String value;         // giá trị đã điền (có thể rỗng nếu "cần nhập")
        private String source;        // fixed | rule | extract | manual | history | ai
        private String note;          // giải thích nguồn (vd "Lấy từ tên folder: ...")
        private Integer span;         // số ô chiếm trong grid (null/1 = 1 ô; 2 = rộng gấp đôi)
        private Integer score;        // 0..100; null nếu source=manual (chưa có giá trị)
        // ─ Chỉ có với field định vị được trong chứng từ (thường source=ai) ─
        private String doc;           // SCI | AWB | NOTICE
        private Integer page;         // 0-based
        private int[] bbox;           // [x, y, w, h] px tại DPI chuẩn; null nếu không định vị
        private List<String> alts;    // ứng viên khác (source=history "+N"); null/empty nếu không
    }
}