package com.ddc.reconcile.masterdata;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.ecus.EcusWebSocketHandler;
import com.ddc.reconcile.preview.PdfConversionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * HANDOFF v5 (M1 — B-M1-2 + tối ưu): Nap master data theo LUONG (popup Nhap/Xuat),
 * parse layout CO DINH + UPSERT GLOBAL theo `type`, GHI BULK bang JdbcTemplate (nhanh,
 * tranh N+1 save tung dong) + ban tien do qua WS cho UI hien "X/total".
 *
 *   NHAP ("nhap") — sheet dau, header dong 2, data tu dong 3 (idx 2):
 *     A → part_raw · B → hs_code · C → declare_to_customs (file tinh)
 *   XUAT ("xuat") — sheet "master", data tu dong 5 (idx 4):
 *     C → declare_to_customs · D → hs_code · S → part_raw · T → description_of_goods
 *     Cot C/D co the la CONG THUC → doc CACHED (khong evaluate). .xlsb convert qua
 *     LibreOffice (PdfConversionService.toXlsx); POI khong doc xlsb truc tiep.
 *
 * Upsert key GLOBAL: NK=(type,part_raw) · XK=(type,description_of_goods). Tra moi nhat.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MasterDataUploadService {

    public static final String TYPE_NHAP = "nhap";
    public static final String TYPE_XUAT = "xuat";
    private static final Set<String> MASTER_EXTS = Set.of("xlsx", "xlsb", "xls", "xlsm");
    private static final int SELECT_CHUNK = 900;   // IN-clause an toan
    private static final int WRITE_CHUNK = 500;    // batch ghi + moc bao tien do

    private final MasterDataRepository repo;
    private final PdfConversionService conversion;
    private final JdbcTemplate jdbc;
    private final EcusWebSocketHandler ws;

    private record ParsedRow(int excelRow, String partRaw, String hsCode,
                             String declare, String description) {}

    @Transactional
    public Map<String, Object> upload(String type, MultipartFile file) {
        String t = normType(type);
        boolean nk = TYPE_NHAP.equals(t);
        if (file == null || file.isEmpty()) throw ApiException.badRequest("Chưa chọn file master.");
        String fn = baseName(file.getOriginalFilename());
        if (!MASTER_EXTS.contains(ext(fn)))
            throw ApiException.badRequest("Chỉ chấp nhận .xlsx .xlsb .xls .xlsm — file: " + fn);

        Long uid = AuthUtil.currentUserId();
        Path tmp = null, xlsx = null;
        boolean tmpConverted = false;
        List<String> errors = new ArrayList<>();
        List<ParsedRow> rows;
        try {
            tmp = Files.createTempFile("md-up-", "-" + fn);
            file.transferTo(tmp);
            xlsx = conversion.toXlsx(tmp); // xlsb/xls/xlsm → xlsx; xlsx giu nguyen
            tmpConverted = !xlsx.equals(tmp);
            try (InputStream in = Files.newInputStream(xlsx);
                 Workbook wb = WorkbookFactory.create(in)) {
                rows = nk ? parseNhap(wb, errors) : parseXuat(wb, errors);
            }
        } catch (ApiException ae) {
            throw ae;
        } catch (Exception e) {
            log.warn("Parse master upload [{}] loi: {}", t, e.getMessage(), e);
            throw new RuntimeException("Đọc file master lỗi: " + e.getMessage()
                    + " (nếu là .xlsb: cần LibreOffice trên server để đọc, hoặc lưu lại .xlsx rồi upload)", e);
        } finally {
            try { if (xlsx != null && tmpConverted) Files.deleteIfExists(xlsx); } catch (Exception ignored) {}
            try { if (tmp != null) Files.deleteIfExists(tmp); } catch (Exception ignored) {}
        }

        // Dedup trong file theo key (dong SAU de dong truoc).
        LinkedHashMap<String, ParsedRow> byKey = new LinkedHashMap<>();
        for (ParsedRow r : rows) {
            String key = nk ? r.partRaw() : r.description();
            if (key == null || key.isBlank()) continue;
            byKey.put(key.trim(), r);
        }
        int total = byKey.size();
        if (total == 0) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", t); out.put("inserted", 0); out.put("updated", 0); out.put("errors", errors);
            return out;
        }

        // BULK load id cua cac key DA TON TAI (chunk IN). Moi nhat truoc (repo OrderByCreatedAtDesc).
        Map<String, Long> existingId = new HashMap<>();
        List<String> keys = new ArrayList<>(byKey.keySet());
        for (List<String> chunk : partition(keys, SELECT_CHUNK)) {
            List<MasterDataEntity> found = nk
                    ? repo.findByTypeAndPartRawInOrderByCreatedAtDesc(t, chunk)
                    : repo.findByTypeAndDescriptionOfGoodsInOrderByCreatedAtDesc(t, chunk);
            for (MasterDataEntity e : found) {
                String k = nk ? e.getPartRaw() : e.getDescriptionOfGoods();
                if (k != null) existingId.putIfAbsent(k.trim(), e.getId());
            }
        }

        // Chia INSERT / UPDATE.
        List<Object[]> inserts = new ArrayList<>();
        List<Object[]> updates = new ArrayList<>();
        Timestamp now = Timestamp.from(Instant.now());
        for (Map.Entry<String, ParsedRow> en : byKey.entrySet()) {
            ParsedRow r = en.getValue();
            String partRaw = trunc(r.partRaw(), 255);
            String hs = trunc(digitsOnly(r.hsCode()), 32);
            String dec = trunc(r.declare(), 1024);
            String desc = nk ? null : trunc(r.description(), 512);
            Long id = existingId.get(en.getKey());
            if (id == null) {
                // owner_id, type, unit, part_raw, hs_code, declare_to_customs, description_of_goods, created_at
                inserts.add(new Object[]{ uid, t, "PCE", partRaw, hs, dec, desc, now });
            } else {
                // unit, part_raw, hs_code, declare_to_customs, description_of_goods, id
                updates.add(new Object[]{ "PCE", partRaw, hs, dec, desc, id });
            }
        }
        int inserted = inserts.size(), updated = updates.size();

        // Ghi BULK theo chunk + ban tien do WS.
        final String INS = "INSERT INTO master_data " +
                "(owner_id, `type`, unit, part_raw, hs_code, declare_to_customs, description_of_goods, created_at) " +
                "VALUES (?,?,?,?,?,?,?,?)";
        final String UPD = "UPDATE master_data SET unit=?, part_raw=?, hs_code=?, declare_to_customs=?, " +
                "description_of_goods=? WHERE id=?";
        int processed = 0;
        safeProgress(uid, 0, total);
        for (List<Object[]> sub : partition(inserts, WRITE_CHUNK)) {
            jdbc.batchUpdate(INS, sub);
            processed += sub.size();
            safeProgress(uid, processed, total);
        }
        for (List<Object[]> sub : partition(updates, WRITE_CHUNK)) {
            jdbc.batchUpdate(UPD, sub);
            processed += sub.size();
            safeProgress(uid, processed, total);
        }
        safeProgress(uid, total, total);

        log.info("Master upload [{}] user={}: inserted={} updated={} errors={} (bulk)",
                t, uid, inserted, updated, errors.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", t);
        out.put("inserted", inserted);
        out.put("updated", updated);
        out.put("errors", errors);
        return out;
    }

    private void safeProgress(Long uid, int done, int total) {
        try { ws.broadcastMasterUploadProgress(uid, done, total); } catch (Exception ignored) {}
    }

    private static <T> List<List<T>> partition(List<T> list, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            out.add(list.subList(i, Math.min(list.size(), i + size)));
        }
        return out;
    }

    // ─────────── NHAP: sheet dau, data tu dong 3 (idx 2); A/B/C ───────────
    private List<ParsedRow> parseNhap(Workbook wb, List<String> errors) {
        if (wb.getNumberOfSheets() == 0) throw ApiException.badRequest("File không có sheet nào.");
        Sheet sheet = wb.getSheetAt(0);
        List<ParsedRow> out = new ArrayList<>();
        for (int r = 2; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            String part = cellStr(row.getCell(0));      // A
            if (part.isBlank()) continue;
            String hs = cellStr(row.getCell(1));         // B
            String dec = cellStr(row.getCell(2));        // C
            out.add(new ParsedRow(r + 1, part, hs, dec, null));
        }
        if (out.isEmpty()) errors.add("Không đọc được dòng nào (NK: data từ dòng 3, cột A/B/C).");
        return out;
    }

    // ─────────── XUAT: sheet "master", data tu dong 5 (idx 4); C/D/S/T ───────────
    private List<ParsedRow> parseXuat(Workbook wb, List<String> errors) {
        Sheet sheet = resolveMasterSheet(wb);
        List<ParsedRow> out = new ArrayList<>();
        for (int r = 4; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            String desc = cellStr(row.getCell(19));      // T → description_of_goods (khoa)
            String part = cellStr(row.getCell(18));      // S → part_raw
            if (desc.isBlank() && part.isBlank()) continue;
            String dec = cellStr(row.getCell(2));        // C → declare_to_customs
            String hs  = cellStr(row.getCell(3));        // D → hs_code
            if (desc.isBlank()) {
                errors.add("Dòng " + (r + 1) + ": thiếu Description of Goods (cột T) — bỏ qua.");
                continue;
            }
            if (dec.isBlank() || hs.isBlank()) {
                errors.add("Dòng " + (r + 1) + " (" + desc + "): công thức cột C/D chưa có giá trị "
                        + "(mở & lưu lại bằng Excel/WPS rồi upload lại) — bỏ qua.");
                continue;
            }
            out.add(new ParsedRow(r + 1, part, hs, dec, desc));
        }
        if (out.isEmpty()) errors.add("Không đọc được dòng nào (XK: sheet 'master', data từ dòng 5).");
        return out;
    }

    /** Tim sheet "master" — exact → bo hoa thuong/khoang trang → chua chu "master".
     *  Khong thay → bao loi KÈM danh sach sheet doc duoc (chan doan .xlsb/LibreOffice). */
    private Sheet resolveMasterSheet(Workbook wb) {
        Sheet s = wb.getSheet("master");
        if (s != null) return s;
        List<String> names = new ArrayList<>();
        for (int i = 0; i < wb.getNumberOfSheets(); i++) names.add(wb.getSheetName(i));
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            if (wb.getSheetName(i).trim().equalsIgnoreCase("master")) return wb.getSheetAt(i);
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            if (wb.getSheetName(i).trim().toLowerCase(Locale.ROOT).contains("master")) return wb.getSheetAt(i);
        }
        throw ApiException.badRequest("File XK không có sheet tên 'master'. Các sheet đọc được: "
                + names + ". Nếu upload .xlsb mà danh sách trống/thiếu 'master', server có thể "
                + "chưa đọc được .xlsb (cần LibreOffice) — hãy lưu lại thành .xlsx rồi upload.");
    }

    // ─────────── POI cell → String: doc CACHED voi formula, KHONG evaluate ───────────
    private static String cellStr(Cell c) {
        if (c == null) return "";
        CellType tt = c.getCellType();
        if (tt == CellType.FORMULA) {
            CellType cached = c.getCachedFormulaResultType();
            return switch (cached) {
                case STRING -> safe(c.getStringCellValue());
                case NUMERIC -> numToStr(c.getNumericCellValue());
                case BOOLEAN -> String.valueOf(c.getBooleanCellValue());
                default -> "";
            };
        }
        return switch (tt) {
            case STRING -> safe(c.getStringCellValue());
            case NUMERIC -> numToStr(c.getNumericCellValue());
            case BOOLEAN -> String.valueOf(c.getBooleanCellValue());
            default -> "";
        };
    }

    private static String numToStr(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return "";
        if (d == Math.rint(d)) return String.valueOf((long) d);
        return java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    private static String safe(String s) { return s == null ? "" : s.trim(); }

    private static String digitsOnly(String s) {
        if (s == null) return null;
        StringBuilder b = new StringBuilder();
        for (char ch : s.toCharArray()) if (Character.isDigit(ch)) b.append(ch);
        return b.toString();
    }

    private String normType(String type) {
        if (type == null) throw ApiException.badRequest("Thiếu param type (nhap/xuat).");
        String t = type.trim().toLowerCase(Locale.ROOT);
        if (t.equals("import") || t.equals("nhap")) return TYPE_NHAP;
        if (t.equals("export") || t.equals("xuat")) return TYPE_XUAT;
        throw ApiException.badRequest("type không hợp lệ (cần 'nhap' hoặc 'xuat'): " + type);
    }

    private static String baseName(String name) {
        if (name == null || name.isBlank()) throw ApiException.badRequest("Tên file rỗng.");
        String n = name.replace('\\', '/');
        int i = n.lastIndexOf('/');
        return (i >= 0 ? n.substring(i + 1) : n).trim();
    }

    private static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    private static String trunc(String s, int max) {
        if (s == null) return null;
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max);
    }
}
