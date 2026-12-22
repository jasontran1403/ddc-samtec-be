package com.ddc.reconcile.extract.poi;

import com.ddc.reconcile.extract.ExtractedValue;
import com.ddc.reconcile.extract.Normalizer;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellReference;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ddc.reconcile.extract.FieldCatalog.*;

/**
 * Trich xuat tu khai hai quan (ToKhaiHQ...xlsx) theo mau co dinh (sheet TKN).
 * Header: do nhan (label) roi lay gia tri theo vi tri da biet.
 * Dong hang: moi khoi bat dau bang marker '<01>','<02>'...
 */
@Component
public class PoiExtractor {

    private static final Pattern MARKER = Pattern.compile("^<\\d+>$");

    // norm(nhan header) -> key
    private static final Map<String, String> HEADER = new LinkedHashMap<>();
    static {
        HEADER.put("so van don", SO_VAN_DON);
        HEADER.put("dia diem luu kho", DIEM_LUU_KHO);
        HEADER.put("phuong tien van chuyen", PHUONG_TIEN);
        HEADER.put("ngay hang den", NGAY_HANG_DEN);
        HEADER.put("so luong", SO_KIEN);                         // exact (tranh 'so luong (1)'...)
        HEADER.put("tong trong luong hang (gross)", TONG_TRONG_LUONG);
        HEADER.put("so hoa don", SO_HOA_DON);
        HEADER.put("tong tri gia hoa don", TONG_TRI_GIA_HD);
        // "nuoc xuat xu" KHONG con o header: so THEO DONG (xem ITEM) vi moi mat hang co xuat xu rieng.
    }

    // norm(nhan dong hang) -> key
    private static final Map<String, String> ITEM = new LinkedHashMap<>();
    static {
        ITEM.put("ma so hang hoa", ITEM_HS);
        ITEM.put("mo ta hang hoa", ITEM_PART);
        ITEM.put("so luong (1)", ITEM_QTY);
        ITEM.put("tri gia hoa don", ITEM_VALUE);
        ITEM.put("nuoc xuat xu", ITEM_XUATXU);   // xuat xu theo tung mat hang (US/CN/MY...)
    }

    public List<ExtractedValue> extract(Path file, String ext) throws Exception {
        List<ExtractedValue> out = new ArrayList<>();
        Set<String> found = new HashSet<>();
        DataFormatter fmt = new DataFormatter();
        int[] lineCounter = {0};
        try (InputStream in = Files.newInputStream(file);
             Workbook wb = WorkbookFactory.create(in)) {
            for (Sheet sheet : wb) {
                extractHeader(sheet, fmt, out, found);
                extractMeta(sheet, fmt, out, found);
                extractItems(sheet, fmt, out, lineCounter);
            }
        }
        return out;
    }

    /* ---------------- header ---------------- */
    private void extractHeader(Sheet sheet, DataFormatter fmt, List<ExtractedValue> out, Set<String> found) {
        for (Row row : sheet) {
            if (row == null) continue;
            for (Cell cell : row) {
                String text = fmt.formatCellValue(cell).trim();
                if (text.isEmpty()) continue;
                String key = HEADER.get(Normalizer.norm(text));
                if (key == null || found.contains(key)) continue;
                int r = row.getRowNum(), c = cell.getColumnIndex();
                String[] v = switch (key) {
                    case SO_VAN_DON -> valueRightOf(sheet, r + 1, c, fmt);        // gia tri o dong duoi
                    case PHUONG_TIEN -> {
                        String[] x = valueRightOf(sheet, r, c, fmt);
                        yield x != null ? x : valueRightOf(sheet, r + 1, c, fmt);
                    }
                    // Uu tien so co phan thap phan (214.600,79 USD) - tranh lay nham so thue VND
                    case TONG_TRI_GIA_HD -> rightmostMoney(sheet, r, c, fmt);
                    default -> valueRightOf(sheet, r, c, fmt);
                };
                if (v != null) {
                    out.add(ExtractedValue.builder().fieldKey(key).value(v[0])
                            .locType("CELL").cellRef(v[1]).build());
                    found.add(key);
                }

                // Inco Terms (DAP...) nam o o "A - DAP - USD -" tren dong "Tong tri gia hoa don"
                if (key.equals(TONG_TRI_GIA_HD) && !found.contains(INCO_TERMS)) {
                    String[] mid = valueRightOf(sheet, r, c, fmt);
                    if (mid != null) {
                        String inc = Normalizer.incoterm(mid[0]);
                        if (!inc.isEmpty()) {
                            out.add(ExtractedValue.builder().fieldKey(INCO_TERMS).value(inc)
                                    .locType("CELL").cellRef(mid[1]).build());
                            found.add(INCO_TERMS);
                        }
                    }
                }
            }
        }
    }

    /* ---------------- metadata to khai (cho bao cao) ---------------- */
    private static final Pattern DATE = Pattern.compile("(\\d{2})/(\\d{2})/(\\d{4})");

    private void extractMeta(Sheet sheet, DataFormatter fmt, List<ExtractedValue> out, Set<String> found) {
        boolean inImporter = false;
        for (Row row : sheet) {
            if (row == null) continue;
            for (Cell cell : row) {
                String text = fmt.formatCellValue(cell).trim();
                if (text.isEmpty()) continue;
                String n = Normalizer.norm(text);
                int r = row.getRowNum(), c = cell.getColumnIndex();

                // So to khai (bo "so to khai dau tien", "tam nhap...", "dai dien...")
                if (n.contains("so to khai") && !n.contains("dau tien") && !n.contains("tam nhap")
                        && !n.contains("dai dien") && !found.contains(META_DECL_NO)) {
                    String num = Normalizer.digits(text);                    // so nam cung o?
                    String ref = new CellReference(r, c).formatAsString();
                    if (num.isEmpty()) {
                        String[] v = valueRightOf(sheet, r, c, fmt);
                        if (v != null) { num = Normalizer.digits(v[0]); ref = v[1]; }
                    }
                    if (num.length() >= 6) { out.add(meta(META_DECL_NO, num, ref)); found.add(META_DECL_NO); }
                }

                // Ngay dang ky (bo "ngay thay doi dang ky")
                if (n.contains("ngay dang ky") && !n.contains("thay doi") && !found.contains(META_DECL_DATE)) {
                    Matcher m = DATE.matcher(text);
                    String d = m.find() ? m.group() : null;
                    String ref = new CellReference(r, c).formatAsString();
                    if (d == null) {
                        String[] v = valueRightOf(sheet, r, c, fmt);
                        if (v != null) { Matcher m2 = DATE.matcher(v[0]); d = m2.find() ? m2.group() : null; ref = v[1]; }
                    }
                    if (d != null) { out.add(meta(META_DECL_DATE, d, ref)); found.add(META_DECL_DATE); }
                }

                // Ten khach hang = o "Ten" dau tien trong khoi "Nguoi nhap khau"
                if (n.contains("nguoi nhap khau")) inImporter = true;
                else if (n.contains("nguoi xuat khau") || n.contains("nguoi uy thac")) inImporter = false;
                if (inImporter && !found.contains(META_CUSTOMER)) {
                    if (n.equals("ten")) {                                   // label rieng o -> lay o ben phai
                        String[] v = valueRightOf(sheet, r, c, fmt);
                        if (v != null && !v[0].isBlank()) { out.add(meta(META_CUSTOMER, v[0].trim(), v[1])); found.add(META_CUSTOMER); }
                    } else if (n.startsWith("ten ") && text.length() > 4) {  // "Ten CONG TY..." cung 1 o
                        String val = text.substring(4).trim();
                        if (!val.isBlank()) { out.add(meta(META_CUSTOMER, val, new CellReference(r, c).formatAsString())); found.add(META_CUSTOMER); }
                    }
                }
            }
        }
    }

    private ExtractedValue meta(String key, String value, String cellRef) {
        return ExtractedValue.builder().fieldKey(key).value(value).locType("CELL").cellRef(cellRef).build();
    }

    /* ---------------- dong hang ---------------- */
    private void extractItems(Sheet sheet, DataFormatter fmt, List<ExtractedValue> out, int[] lineCounter) {
        // tim cac dong co marker <01>,<02>...
        List<Integer> markers = new ArrayList<>();
        for (Row row : sheet) {
            if (row == null) continue;
            for (Cell cell : row) {
                String t = fmt.formatCellValue(cell).trim();
                if (MARKER.matcher(t).matches()) { markers.add(row.getRowNum()); break; }
            }
        }
        if (markers.isEmpty()) return;
        int lastRow = sheet.getLastRowNum();
        for (int i = 0; i < markers.size(); i++) {
            int start = markers.get(i);
            int end = (i + 1 < markers.size()) ? markers.get(i + 1) : lastRow + 1;
            int li = lineCounter[0]++;
            for (int r = start; r < end; r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                for (Cell cell : row) {
                    String key = ITEM.get(Normalizer.norm(fmt.formatCellValue(cell).trim()));
                    if (key == null) continue;
                    String[] v = valueRightOf(sheet, r, cell.getColumnIndex(), fmt);
                    if (v == null) continue;
                    if (key.equals(ITEM_PART)) {
                        // O "Mo ta hang hoa" = "<part>#&<mo ta>". Luu ca part (de ghep dong)
                        // lan mo ta day du (de doi chieu voi master data).
                        String full = v[0].trim();
                        // Part = phan truoc dau phan cach "#&" / "#" / "&" (vd "T-1S16-04-L-2-.VN&Chat lieu...")
                        String partOnly = full.split("[#&]", 2)[0].trim();
                        if (!partOnly.isEmpty())
                            out.add(ExtractedValue.builder().fieldKey(ITEM_PART).lineIndex(li)
                                    .value(partOnly).locType("CELL").cellRef(v[1]).build());
                        if (!full.isEmpty())
                            out.add(ExtractedValue.builder().fieldKey(ITEM_DESC).lineIndex(li)
                                    .value(full).locType("CELL").cellRef(v[1]).build());
                    } else if (!v[0].isEmpty()) {
                        out.add(ExtractedValue.builder().fieldKey(key).lineIndex(li)
                                .value(v[0]).locType("CELL").cellRef(v[1]).build());
                    }
                }
            }
        }
    }

    /* ---------------- helpers ---------------- */
    /** O khong rong dau tien ben phai (cung hang r), bat dau sau cot fromCol. */
    private String[] valueRightOf(Sheet sheet, int r, int fromCol, DataFormatter fmt) {
        Row row = sheet.getRow(r);
        if (row == null) return null;
        short last = row.getLastCellNum();
        for (int c = fromCol + 1; c < last; c++) {
            Cell cell = row.getCell(c);
            if (cell == null) continue;
            String t = fmt.formatCellValue(cell).trim();
            if (t.isEmpty()) continue;
            return new String[]{t, new CellReference(r, c).formatAsString()};
        }
        return null;
    }

    /** So ben phai nhat, UU TIEN so co dau phay thap phan (vd 214.600,79) de tranh so thue VND (80.734.500). */
    private String[] rightmostMoney(Sheet sheet, int r, int fromCol, DataFormatter fmt) {
        Row row = sheet.getRow(r);
        if (row == null) return null;
        short last = row.getLastCellNum();
        String[] lastNonEmpty = null, lastNumber = null, lastDecimal = null;
        for (int c = fromCol + 1; c < last; c++) {
            Cell cell = row.getCell(c);
            if (cell == null) continue;
            String t = fmt.formatCellValue(cell).trim();
            if (t.isEmpty()) continue;
            String[] hit = {t, new CellReference(r, c).formatAsString()};
            lastNonEmpty = hit;
            if (Normalizer.numberValue(t) != null) {
                lastNumber = hit;
                if (t.contains(",")) lastDecimal = hit; // tri gia hoa don (USD) co dang ...,xx
            }
        }
        return lastDecimal != null ? lastDecimal : (lastNumber != null ? lastNumber : lastNonEmpty);
    }

    /** O so (parse duoc) ben phai nhat; neu khong co so thi o khong rong ben phai nhat. */
    private String[] rightmostNumber(Sheet sheet, int r, int fromCol, DataFormatter fmt) {
        Row row = sheet.getRow(r);
        if (row == null) return null;
        short last = row.getLastCellNum();
        String[] lastNonEmpty = null, lastNumber = null;
        for (int c = fromCol + 1; c < last; c++) {
            Cell cell = row.getCell(c);
            if (cell == null) continue;
            String t = fmt.formatCellValue(cell).trim();
            if (t.isEmpty()) continue;
            String[] hit = new String[]{t, new CellReference(r, c).formatAsString()};
            lastNonEmpty = hit;
            if (Normalizer.numberValue(t) != null) lastNumber = hit;
        }
        return lastNumber != null ? lastNumber : lastNonEmpty;
    }
}
