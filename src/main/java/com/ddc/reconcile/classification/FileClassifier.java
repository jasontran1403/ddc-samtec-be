package com.ddc.reconcile.classification;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.extract.Normalizer;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Phan loai file theo ten + luong (nhap/xuat).
 * Nhan dien theo TU KHOA CHUA TRONG TEN (khong phu thuoc vi tri), bo dau, khong phan biet hoa/thuong,
 * vi ten file thuc te rat da dang (vd: 2005093440_AWB_DGM...pdf, thong bao hang den 2025_...docx).
 */
@Component
public class FileClassifier {

    // File rac: MV1.pdf, MV2.pdf ... MVn.pdf
    private static final Pattern MV_JUNK = Pattern.compile("^MV\\d*\\.pdf$", Pattern.CASE_INSENSITIVE);

    public boolean isJunk(String fileName) {
        // File rac: ten BAT DAU bang "MV E..." / "HANG NHAP..." / "HANG XUAT..." (ko phan biet hoa thuong, co the co dau cach)
        String n = Normalizer.norm(fileName);
        if (n.startsWith("mv e") || n.startsWith("hang nhap") || n.startsWith("hang xuat")) return true;
        return MV_JUNK.matcher(fileName.trim()).matches();
    }

    public DocType classify(FlowType flow, String fileName) {
        String name = fileName.trim();
        if (isJunk(name)) return DocType.JUNK;

        String n = Normalizer.norm(name); // bo dau, lowercase, gom khoang trang

        // To khai: ten co "tokhai"
        if (n.contains("tokhai")) return DocType.DECLARATION;

        // Master data: "material master data" / "master data" / "tooling master"
        if (n.contains("master data") || n.contains("material master") || n.contains("tooling master"))
            return DocType.MASTER_DATA;

        // Thong bao hang den: "thong bao hang den" / "tbhd" (bo dau nen tbhđ -> tbhd)
        if (n.contains("thong bao hang den") || n.contains("tbhd")) return DocType.ARRIVAL_NOTICE;

        // AWB: ten LUON co "awb" (hoac "waybill")
        if (n.contains("awb") || n.contains("waybill")) return DocType.AWB;

        // Invoice: ten co "invoice" / "inv" / "sci", HOAC ten chi la 1 chuoi so (so van don)
        String base = n;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        boolean digitsOnlyName = base.matches("\\d+");
        if (n.contains("invoice") || n.contains("inv") || n.contains("sci") || digitsOnlyName)
            return DocType.INVOICE;

        // Con lai: invoice/awb chung
        return DocType.INVOICE_AWB;
    }

    public boolean isMasterData(DocType type) {
        return type == DocType.MASTER_DATA;
    }

    /** Hoa don SCI cua Samtec: ten "<so hoa don>_SCI.pdf" (ban sach -> uu tien hon ban invoice scan). */
    public boolean isSci(String fileName) {
        return fileName != null && fileName.toLowerCase().contains("_sci");
    }
}
