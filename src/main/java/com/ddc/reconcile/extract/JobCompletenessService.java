package com.ddc.reconcile.extract;

import com.ddc.reconcile.classification.FileClassifier;
import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kiem tra 1 lo (JOB) da du bo ho so de doi chieu tu dong chua (theo TEN FILE).
 *
 * NHAP KHAU — can du 4 loai:
 *   1) To khai   : ToKhaiHQ... (DECLARATION)
 *   2) Invoice   : .pdf co "invoice" hoac "_SCI" trong ten (neu co "..._SCI.pdf" thi uu tien)
 *   3) AWB       : .pdf (ten co "awb"/"waybill")
 *   4) TBHD      : .docx (ten co "tbhđ"/"thong bao hang den")
 *
 * XUAT KHAU — can du 2 loai:
 *   1) To khai   : ToKhaiHQ...
 *   2) Hoa don   : "<so hoa don>.pdf" voi so hoa don NAM TRONG TEN THU MUC lo
 *                  (vd lo "LG26120654 - AWB 1Z... - 13762878 - CA" -> 13762878.pdf)
 */
@Service
@RequiredArgsConstructor
public class JobCompletenessService {

    private final FileClassifier classifier;

    /** Chuoi so >=4 chu so trong ten thu muc lo -> ung vien "so hoa don" (xuat khau). */
    private static final Pattern DIGITS = Pattern.compile("\\d{4,}");

    public record JobCheck(boolean complete, List<String> missing, String invoiceNo) {}

    public boolean isComplete(FlowType flow, String lotName, List<StoredFileEntity> files) {
        return check(flow, lotName, files).complete();
    }

    public JobCheck check(FlowType flow, String lotName, List<StoredFileEntity> files) {
        List<String> missing = new ArrayList<>();
        String invoiceNo = null;

        if (flow == FlowType.EXPORT) {
            if (!hasDecl(flow, files)) missing.add("Tờ khai (ToKhaiHQ)");
            invoiceNo = findExportInvoiceNo(lotName, files);
            if (invoiceNo == null) {
                String wanted = firstDigits(lotName);
                missing.add(wanted != null ? ("Hóa đơn " + wanted + ".pdf") : "Hóa đơn <số hóa đơn>.pdf");
            }
        } else { // IMPORT
            if (!hasDecl(flow, files)) missing.add("Tờ khai (ToKhaiHQ)");
            if (!hasInvoicePdf(flow, files)) missing.add("Invoice (.pdf)");
            if (!hasAwbPdf(flow, files)) missing.add("AWB (.pdf)");
            if (!hasArrivalNotice(flow, files)) missing.add("Thông báo hàng đến (.docx)");
        }
        return new JobCheck(missing.isEmpty(), missing, invoiceNo);
    }

    // ---- helpers ----
    private boolean hasDecl(FlowType flow, List<StoredFileEntity> files) {
        return files.stream().anyMatch(f -> classifier.classify(flow, f.getFileName()) == DocType.DECLARATION);
    }

    private boolean hasInvoicePdf(FlowType flow, List<StoredFileEntity> files) {
        return files.stream().anyMatch(f -> isPdf(f.getFileName())
                && classifier.classify(flow, f.getFileName()) == DocType.INVOICE);
    }

    private boolean hasAwbPdf(FlowType flow, List<StoredFileEntity> files) {
        return files.stream().anyMatch(f -> isPdf(f.getFileName())
                && classifier.classify(flow, f.getFileName()) == DocType.AWB);
    }

    private boolean hasArrivalNotice(FlowType flow, List<StoredFileEntity> files) {
        return files.stream().anyMatch(f -> classifier.classify(flow, f.getFileName()) == DocType.ARRIVAL_NOTICE);
    }

    /** Tim file ".pdf" co ten = mot chuoi so nam trong ten thu muc lo -> tra ve so hoa don do. */
    private String findExportInvoiceNo(String lotName, List<StoredFileEntity> files) {
        Set<String> nums = digitTokens(lotName);
        if (nums.isEmpty()) return null;
        for (StoredFileEntity f : files) {
            String name = f.getFileName() == null ? "" : f.getFileName().trim();
            if (!isPdf(name)) continue;
            String base = stripExt(name);
            if (nums.contains(base)) return base;
        }
        return null;
    }

    private static Set<String> digitTokens(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null) return out;
        Matcher m = DIGITS.matcher(s);
        while (m.find()) out.add(m.group());
        return out;
    }

    private static String firstDigits(String s) {
        Matcher m = DIGITS.matcher(s == null ? "" : s);
        return m.find() ? m.group() : null;
    }

    private static boolean isPdf(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    private static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? name : name.substring(0, i);
    }
}
