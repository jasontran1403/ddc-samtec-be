package com.ddc.reconcile.common.enums;

/**
 * Phan loai tung file trong 1 bo ho so.
 *
 * NHAP KHAU:
 *  - INVOICE          : *_SCI.pdf
 *  - AWB              : AWB*.pdf
 *  - ARRIVAL_NOTICE   : TBHD*  (To thong bao hang den)
 *  - MASTER_DATA      : "HANG NHAP_*.xlsx"  (nam o cap Nhap-khau)
 *  - DECLARATION      : ToKhaiHQ*.xls/.xlsx (to khai nhap khau - de doi chieu)
 *
 * XUAT KHAU:
 *  - MASTER_DATA      : "HANG XUAT*.xlsx"
 *  - DECLARATION      : ToKhaiHQ*.xls/.xlsx (to khai xuat khau)
 *  - INVOICE_AWB      : phan con lai (sau khi da loai MV*.pdf)
 *
 * JUNK = file rac (MV1.pdf ... MVn.pdf) -> bo qua, khong upload.
 */
public enum DocType {
    INVOICE,
    AWB,
    ARRIVAL_NOTICE,
    INVOICE_AWB,     // dung cho xuat khau: gop invoice/awb
    MASTER_DATA,
    DECLARATION,
    JUNK,
    UNKNOWN
}
