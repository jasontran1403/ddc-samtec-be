package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * JSON tool Rust sẽ GET từ /api/ecus/data?inv={no}
 * Match 1:1 với struct api_client::AiExtractData bên Rust.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EcusExportDto {

    private String invoice_no;
    private String carrier;              // UPS | DHL | FEDEX | N/A
    private String so_van_don;           // Tracking # (trim spaces)

    // Người nhập khẩu
    private String nguoi_nk_ten;
    private String nguoi_nk_diachi_1;
    private String nguoi_nk_diachi_2;
    private String nguoi_nk_diachi_3;
    private String nguoi_nk_diachi_4;
    private String nguoi_nk_ma_nuoc;

    // Nhận hàng
    private String ship_to_company;

    // Hóa đơn
    private String so_hoa_don;
    private String dieu_kien_gia;        // "FCA"
    private Double tong_tri_gia_hd;      // 356.87
    private String ma_dong_tien_hd;      // "USD"
    private Double tri_gia_tinh_thue;    // = tong_tri_gia_hd
    private String ma_dong_tien_ttt;     // "USD"
    private Double freight;              // 16.99

    // Trọng lượng / kiện
    private Integer so_kien;             // 1
    private Double tong_trong_luong_kg;  // 0.74

    // Ngày hóa đơn / ship date — format dd/MM/yyyy (ECUS chuẩn VN)
    private String ngay_hoa_don;         // "16/12/2026"
}
