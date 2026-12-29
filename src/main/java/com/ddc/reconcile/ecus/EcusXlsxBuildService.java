package com.ddc.reconcile.ecus;

import com.ddc.reconcile.masterdata.MasterLookupService;
import com.ddc.reconcile.masterdata.MasterLookupService.MasterHit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * HANDOFF v5 (M3 — B-M3-4/5/6): Build HANG NHAP.xlsx / HANG XUAT.xlsx cho 1 invoice
 * từ danh sách dòng hàng (AI) + lookup master_data.
 *
 * Cùng FORMAT cho cả 2 luồng:
 *   - Sheet "Import Ecus", 5 dòng đầu TRỐNG, data từ dòng 6 (0-based idx 5), cột A..M.
 *   - Khác nhau chỉ ở KHÓA lookup master:
 *       NK: key = invoice part_number → cột B = invoice part_number.
 *       XK: key = invoice description_of_goods → cột B = master_data.part_raw (canonical).
 *
 * Cột:
 *   A STT · B Mã hàng · C Tên hàng (declare_to_customs) · D Mã HS · E Xuất xứ (invoice)
 *   F Số lượng · G ĐVT (master.unit=PCE) · H Lượng 2 (=F) · I ĐVT 2 ("UNIT" hằng)
 *   J Đơn giá · K Mã tiền đơn giá · L ĐVT của đơn giá (=G) · M Trị giá hóa đơn
 *
 * Thiếu master (NK: part_number / XK: description không tra được) → trả lỗi
 * "Thiếu HS code ..." → EcusBatchRunner mark invoice error, KHÔNG build file.
 * Lưu file vào CÙNG folder hồ sơ của invoice (cạnh pdfStoredPath).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EcusXlsxBuildService {

    private static final String SHEET = "Import Ecus";
    private static final int DATA_START_ROW = 5; // 0-based → dòng 6
    private static final String DVT2_CONST = "UNIT";

    private final MasterLookupService lookup;

    public record BuildResult(boolean ok, String xlsxPath, String error) {
        static BuildResult err(String e) { return new BuildResult(false, null, e); }
    }

    public BuildResult build(EcusInvoiceEntity inv, EcusExportDto dto) {
        boolean isImport = "IMPORT".equalsIgnoreCase(inv.getFlow());
        List<EcusExportDto.LineItem> items = dto.getItems();
        if (items == null || items.isEmpty()) {
            return BuildResult.err("AI không trích được dòng hàng nào từ invoice (items rỗng).");
        }

        // 1) Thu khóa lookup + batch tra master_data
        List<String> keys = new ArrayList<>();
        for (EcusExportDto.LineItem it : items) {
            String k = key(isImport, it);
            if (k != null && !k.isBlank()) keys.add(k.trim());
        }
        Map<String, MasterHit> hits = isImport ? lookup.lookupNhap(keys) : lookup.lookupXuat(keys);

        // 2) Resolve từng dòng + phát hiện thiếu (dừng ngay dòng đầu thiếu)
        List<Row2> rows = new ArrayList<>(items.size());
        for (EcusExportDto.LineItem it : items) {
            String k = key(isImport, it);
            if (k == null || k.isBlank()) {
                return BuildResult.err(isImport
                        ? "Dòng hàng thiếu mã (part_number) để tra HS code."
                        : "Dòng hàng thiếu mô tả (description) để tra HS code.");
            }
            MasterHit hit = hits.get(k.trim());
            if (hit == null) {
                return BuildResult.err(isImport
                        ? "Thiếu HS code của mã " + k
                        : "Thiếu HS code cho " + k);
            }
            String maHang = isImport ? safe(it.getPart_number()) : safe(hit.partRaw());
            rows.add(new Row2(maHang, hit, it));
        }

        // 3) Build workbook
        Path dest;
        try {
            Path dir = Path.of(inv.getPdfStoredPath()).getParent();
            if (dir == null) return BuildResult.err("Không xác định được folder hồ sơ để lưu xlsx.");
            Files.createDirectories(dir);
            dest = dir.resolve(isImport ? "HANG NHAP.xlsx" : "HANG XUAT.xlsx");

            try (XSSFWorkbook wb = new XSSFWorkbook()) {
                Sheet sheet = wb.createSheet(SHEET);
                int stt = 1;
                int r = DATA_START_ROW;
                for (Row2 row : rows) {
                    Row xr = sheet.createRow(r++);
                    MasterHit hit = row.hit();
                    EcusExportDto.LineItem it = row.item();
                    setNum(xr, 0, (double) stt);                 // A STT
                    setStr(xr, 1, row.maHang());                 // B Mã hàng
                    setStr(xr, 2, safe(hit.declareToCustoms())); // C Tên hàng
                    setStr(xr, 3, safe(hit.hsCode()));           // D Mã HS
                    setStr(xr, 4, safe(it.getXuat_xu()));        // E Xuất xứ (invoice)
                    setNum(xr, 5, num(it.getSo_luong()));        // F Số lượng
                    String unit = hit.unit() == null || hit.unit().isBlank() ? "PCE" : hit.unit();
                    setStr(xr, 6, unit);                         // G ĐVT
                    setNum(xr, 7, num(it.getSo_luong()));        // H Lượng 2 = F
                    setStr(xr, 8, DVT2_CONST);                   // I ĐVT 2 = "UNIT"
                    setNumNullable(xr, 9, it.getDon_gia());      // J Đơn giá
                    setStr(xr, 10, safe(it.getCurrency()));      // K Mã tiền đơn giá
                    setStr(xr, 11, unit);                        // L ĐVT của đơn giá = G
                    setNumNullable(xr, 12, it.getTri_gia());     // M Trị giá hóa đơn
                    stt++;
                }
                try (OutputStream os = Files.newOutputStream(dest)) {
                    wb.write(os);
                }
            }
        } catch (Exception e) {
            log.error("Build xlsx inv={} loi", inv.getInvoiceNo(), e);
            return BuildResult.err("Lỗi ghi file xlsx: " + e.getMessage());
        }

        log.info("Built {} ({} dòng) cho invoice {}", dest.getFileName(), rows.size(), inv.getInvoiceNo());
        return new BuildResult(true, dest.toString(), null);
    }

    private record Row2(String maHang, MasterHit hit, EcusExportDto.LineItem item) {}

    private static String key(boolean isImport, EcusExportDto.LineItem it) {
        return isImport ? it.getPart_number() : it.getDescription_of_goods();
    }

    private static double num(Double d) { return d == null ? 0.0 : d; }
    private static String safe(String s) { return s == null ? "" : s; }

    private static void setStr(Row row, int col, String v) {
        row.createCell(col, CellType.STRING).setCellValue(v == null ? "" : v);
    }

    private static void setNum(Row row, int col, double v) {
        row.createCell(col, CellType.NUMERIC).setCellValue(v);
    }

    /** Null → để trống (không tạo cell numeric 0). */
    private static void setNumNullable(Row row, int col, Double v) {
        if (v == null) { row.createCell(col, CellType.BLANK); return; }
        row.createCell(col, CellType.NUMERIC).setCellValue(v);
    }
}
