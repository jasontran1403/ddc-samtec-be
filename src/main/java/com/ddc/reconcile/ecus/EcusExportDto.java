package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * JSON tool Rust GET từ /api/ecus/data?inv={no}.
 * Match 1:1 với struct api_client::AiExtractData bên Rust.
 *
 * Patch 37.32: Mở rộng để chứa cả field IMPORT (các field mới đều Optional,
 * NON_NULL serializer bỏ null → EXPORT response không có field thừa).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true) // AI thỉnh thoảng trả field thừa (vd "ngay_phat_hanh") → KHÔNG crash cả dòng
public class EcusExportDto {

    private String invoice_no;
    private String carrier;              // UPS | DHL | FEDEX | N/A
    private String so_van_don;           // Tracking # (trim ALL whitespace server-side)

    // Người XK/NK (Export: importer Mỹ; Import: lấy phần company TOP của SCI = Samtec, Inc.)
    private String nguoi_nk_ten;
    private String nguoi_nk_diachi_1;
    private String nguoi_nk_diachi_2;
    private String nguoi_nk_diachi_3;
    private String nguoi_nk_diachi_4;
    private String nguoi_nk_ma_nuoc;

    // Chỉ EXPORT (nullable cho IMPORT)
    private String ship_to_company;

    // Hóa đơn (dùng cho cả 2 flow)
    private String so_hoa_don;           // trim ALL whitespace server-side
    private String dieu_kien_gia;        // "DAP" / "FCA"
    private Double tong_tri_gia_hd;
    private String ma_dong_tien_hd;      // "USD"
    private Double tri_gia_tinh_thue;
    private String ma_dong_tien_ttt;     // "USD"
    private Double freight;              // 0 nếu không có

    // Trọng lượng / kiện
    private Integer so_kien;
    private Double tong_trong_luong_kg;

    // Ngày hóa đơn / ship date — dd/MM/yyyy
    @JsonAlias({"ngay_phat_hanh"})       // AI đôi khi dùng tên "ngay_phat_hanh" → map về đây
    private String ngay_hoa_don;         // "11/12/2026"

    // ───────── Patch 37.32: IMPORT-only (null cho EXPORT) ─────────
    /** Mã loại hình — Rust parse từ tên xlsx, backend echo lại trong DTO. */
    private String ma_loai_hinh;
    /** Ship From ngắn gọn (Malaysia company) cho chi tiết tờ khai trị giá. */
    private String ship_from_short;
    /** Từ Thông báo hàng đến: */
    private String ngay_gui;
    private String ngay_hang_den;
    private String ngay_khoi_hanh;
    private String dia_diem_luu_kho;
    private String phuong_tien_vc;
    private String dia_diem_do_hang;
    /** Từ AWB route "MY-JHB-OJB..." → "MYJHB" */
    private String dia_diem_xep_hang;

    // ───────── HANDOFF v5 (M3 — B-M3-1): danh sách dòng hàng ─────────
    /**
     * Danh sách dòng hàng trích từ invoice (cả NK + XK). Dùng để build HANG NHAP/XUAT.xlsx.
     * Rust AiExtractData KHÔNG có field này → serde bỏ qua (không ảnh hưởng tool cũ).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private java.util.List<LineItem> items;

    /** 1 dòng hàng trên invoice. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LineItem {
        /** Mã hàng trên invoice. NK = khóa lookup (→ cột B). XK = không dùng để build (B lấy từ master). */
        private String part_number;
        /** Mô tả hàng hóa. XK = khóa lookup master. NK = tham khảo. */
        private String description_of_goods;
        /** Số lượng (cột F + H). */
        private Double so_luong;
        /** Đơn giá hóa đơn (cột J). */
        private Double don_gia;
        /** Mã tiền đơn giá (cột K), vd "USD". */
        private String currency;
        /** Trị giá dòng = line total (cột M). */
        private Double tri_gia;
        /** Xuất xứ của dòng (cột E), vd US/CN/MY. */
        private String xuat_xu;
    }

    /**
     * HANDOFF v5: bounding box do AI trả về cho field đọc TỪ ẢNH AWB (scan, không có text-layer).
     * Toạ độ chuẩn hoá 0..1 theo ảnh AWB → reconcile convert px để highlight.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private java.util.List<FieldBox> awb_boxes;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class FieldBox {
        private String field;   // so_van_don | tong_trong_luong_kg | phuong_tien_vc | dia_diem_xep_hang
        private Integer page;   // 0-based index của ảnh AWB
        private double[] box;   // [x0,y0,x1,y1] chuẩn hoá 0..1
    }
}
