package com.ddc.reconcile.extract;

import java.util.List;
import java.util.Set;

/**
 * Danh muc field dung chung cho ca to khai va file nguon (invoice/awb/arrival).
 * Key o day la "vocabulary" ma AI tra ve va reconcile so sanh.
 */
public final class FieldCatalog {
    private FieldCatalog() {}

    // ----- field header -----
    public static final String SO_VAN_DON       = "so_van_don";            // 1
    public static final String DIEM_LUU_KHO     = "diem_luu_kho";          // 2
    public static final String PHUONG_TIEN      = "phuong_tien";           // 3 (so hieu chuyen bay)
    public static final String NGAY_HANG_DEN    = "ngay_hang_den";         // 3 (kem: ngay den)
    public static final String SO_KIEN          = "so_kien";               // 4 (so luong kien/PK)
    public static final String TONG_TRONG_LUONG = "tong_trong_luong";      // 5
    public static final String SO_HOA_DON       = "so_hoa_don";            // 6
    public static final String TONG_TRI_GIA_HD  = "tong_tri_gia_hoa_don";  // 7
    public static final String INCO_TERMS       = "inco_terms";            // DAP... (ko tinh mau)
    public static final String XUAT_XU          = "xuat_xu";               // Nuoc xuat xu / Country of Origin

    // ----- field dong hang hoa (item.*) -----
    public static final String ITEM_HS    = "item.ma_hs";     // 8  Ma so hang hoa (tra tu master data theo part)
    public static final String ITEM_PART  = "item.part_no";   //    Part Number (de ghep dong)
    public static final String ITEM_DESC  = "item.mo_ta";     //    Mo ta hang hoa day du: part + "#&" + mo ta master
    public static final String ITEM_QTY   = "item.so_luong";  // 9  So luong
    public static final String ITEM_VALUE = "item.tri_gia";   // 10 Tri gia hoa don (theo dong)
    public static final String ITEM_XUATXU = "item.xuat_xu";  //    Nuoc xuat xu THEO DONG (invoice co nhieu COO: US/CN...)

    // ----- metadata to khai (chi de hien bao cao, KHONG doi chieu) -----
    public static final String META_CUSTOMER = "meta.ten_khach_hang"; // Nguoi nhap khau / Ten
    public static final String META_DECL_NO   = "meta.so_to_khai";    // So to khai
    public static final String META_DECL_DATE = "meta.ngay_dang_ky";  // Ngay dang ky (dd/MM/yyyy)

    /** 7 field dung de tinh MAU DONG (xanh/vang/do). */
    public static final List<String> HEADER7 = List.of(
            SO_VAN_DON, DIEM_LUU_KHO, PHUONG_TIEN, SO_KIEN,
            TONG_TRONG_LUONG, SO_HOA_DON, TONG_TRI_GIA_HD
    );

    /** Tat ca key header (gom ca ngay_hang_den de so sanh kem phuong_tien).
     *  XUAT_XU da chuyen sang so THEO DONG (item.xuat_xu) vi invoice co nhieu COO -> bo khoi header. */
    public static final List<String> ALL_HEADER = List.of(
            SO_VAN_DON, DIEM_LUU_KHO, PHUONG_TIEN, NGAY_HANG_DEN, SO_KIEN,
            TONG_TRONG_LUONG, SO_HOA_DON, TONG_TRI_GIA_HD, INCO_TERMS
    );

    private static final Set<String> NUMERIC = Set.of(
            SO_KIEN, TONG_TRONG_LUONG, TONG_TRI_GIA_HD, ITEM_QTY, ITEM_VALUE
    );

    public static boolean isNumeric(String key) {
        return key != null && NUMERIC.contains(key);
    }

    public static boolean isHeader7(String key) {
        return HEADER7.contains(key);
    }
}
