package com.ddc.reconcile.masterdata;

import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.extract.Normalizer;
import com.ddc.reconcile.preview.PdfConversionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Nap file "Material Master Data" (xlsb/xlsx/xls/xlsm/csv) vao bang master_data.
 * - IMPORT (Nhap-khau) va EXPORT (Xuat-khau) la 2 kho RIENG: ma part co the trung nhau giua 2 luong.
 * - Cot Part / HS Code / Declare to customs tu dong do theo header (khong co dinh vi tri cot).
 * - Trung ma part: lay TUAN TU theo file -> sheet -> dong, dong/sheet/file SAU luon DE dong truoc.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MasterDataService {

    /** Dinh dang cho phep lam master data (du lieu, khong cong thuc). */
    public static final Set<String> MASTER_EXTS = Set.of("xlsx", "xlsb", "xls", "xlsm", "csv");

    private final MasterDataRepository repo;
    private final PdfConversionService conversion;

    public long count(Long ownerId) { return repo.countByOwnerId(ownerId); }

    public long count(Long ownerId, FlowType flow) {
        return repo.countByOwnerIdAndFlow(ownerId, flow.name());
    }

    public static boolean allowedExt(String fileName) {
        return MASTER_EXTS.contains(ext(fileName));
    }

    private static String ext(String name) {
        if (name == null) return "";
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // PREVIEW: liet ke ten cac sheet trong 1 file (de user chon)
    // ------------------------------------------------------------------
    public List<String> sheetNames(Path source) throws Exception {
        if ("csv".equals(ext(source.getFileName().toString()))) return List.of("(CSV)");
        Path xlsx = conversion.toXlsx(source);
        boolean temp = !xlsx.equals(source);
        try (InputStream in = Files.newInputStream(xlsx);
             Workbook wb = WorkbookFactory.create(in)) {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < wb.getNumberOfSheets(); i++) names.add(wb.getSheetName(i));
            return names;
        } finally {
            if (temp) { try { Files.deleteIfExists(xlsx); } catch (Exception ignored) {} }
        }
    }

    // ------------------------------------------------------------------
    // IMPORT
    // ------------------------------------------------------------------

    /** Auto (ensureMasterData): nap TAT CA sheet cua moi file cho 1 luong. */
    public int importFiles(List<Path> sources, Long ownerId, FlowType flow) {
        return importFiles(sources, ownerId, flow, null);
    }

    /**
     * Nap master data cho 1 LUONG (xoa het master cu cua luong do roi nap moi).
     * @param sheetSel  fileName -> cac sheet duoc chon; null hoac khong co key -> lay HET sheet cua file do ("lay het").
     *                  Trung ma: dong/sheet/file SAU de dong truoc (LinkedHashMap.put).
     */
    @Transactional
    public int importFiles(List<Path> sources, Long ownerId, FlowType flow,
                           Map<String, Set<String>> sheetSel) {
        repo.deleteByOwnerIdAndFlow(ownerId, flow.name());
        // LinkedHashMap: put() de dong sau de dong truoc; giu thu tu dua vao de on dinh.
        LinkedHashMap<String, MasterDataEntity> map = new LinkedHashMap<>();
        for (Path source : sources) {
            String fn = source.getFileName().toString();
            Set<String> sel = sheetSel == null ? null : sheetSel.get(fn);
            try { readInto(source, ownerId, flow, sel, map); }
            catch (Exception e) { log.warn("Nap master data {} ({}) loi: {}", fn, flow, e.getMessage()); }
        }
        List<MasterDataEntity> batch = new ArrayList<>(map.values());
        if (!batch.isEmpty()) repo.saveAll(batch);
        log.info("Master data [{}]: nap {} dong tu {} file cho user {}", flow, batch.size(), sources.size(), ownerId);
        return batch.size();
    }

    private void readInto(Path source, Long ownerId, FlowType flow, Set<String> sel,
                          LinkedHashMap<String, MasterDataEntity> map) throws Exception {
        if ("csv".equals(ext(source.getFileName().toString()))) { readCsv(source, ownerId, flow, map); return; }
        Path xlsx = conversion.toXlsx(source); // xlsb -> xlsx (POI khong doc xlsb)
        boolean temp = !xlsx.equals(source);
        try (InputStream in = Files.newInputStream(xlsx);
             Workbook wb = WorkbookFactory.create(in)) {
            DataFormatter fmt = new DataFormatter();
            for (int si = 0; si < wb.getNumberOfSheets(); si++) {
                String sheetName = wb.getSheetName(si);
                if (sel != null && !sel.isEmpty() && !sel.contains(sheetName)) continue; // chi sheet duoc chon
                readSheet(wb.getSheetAt(si), fmt, ownerId, flow, map);
            }
        } finally {
            if (temp) { try { Files.deleteIfExists(xlsx); } catch (Exception ignored) {} }
        }
    }

    private void readSheet(Sheet sheet, DataFormatter fmt, Long ownerId, FlowType flow,
                           LinkedHashMap<String, MasterDataEntity> map) {
        int[] cols = findColumns(sheet, fmt);
        if (cols == null) return; // sheet khong co header Part/HS/Declare -> bo qua
        int partCol = cols[0], hsCol = cols[1], decCol = cols[2], headerRow = cols[3];
        for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            String partRaw = cell(fmt, row, partCol);
            if (partRaw.isBlank()) continue;
            String partKey = Normalizer.partNo(partRaw);
            if (partKey.isEmpty()) continue;
            map.put(partKey, MasterDataEntity.builder() // put: dong sau de dong truoc
                    .ownerId(ownerId)
                    .flow(flow.name())
                    .partKey(partKey)
                    .partRaw(trunc(partRaw, 255))
                    .hsCode(trunc(Normalizer.digits(cell(fmt, row, hsCol)), 32))
                    .declareToCustoms(trunc(cell(fmt, row, decCol), 1024))
                    .build());
        }
    }

    private void readCsv(Path source, Long ownerId, FlowType flow,
                         LinkedHashMap<String, MasterDataEntity> map) throws Exception {
        List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
        if (lines.isEmpty()) return;
        char sep = lines.get(0).contains(";") && !lines.get(0).contains(",") ? ';' : ',';
        int headerRow = -1, partCol = -1, hsCol = -1, decCol = -1;
        for (int r = 0; r < Math.min(lines.size(), 15); r++) {
            String[] cells = splitCsv(lines.get(r), sep);
            for (int c = 0; c < cells.length; c++) {
                String h = Normalizer.norm(cells[c]);
                if (h.isEmpty()) continue;
                if (partCol < 0 && h.contains("part")) partCol = c;
                if (hsCol < 0 && (h.contains("hs code") || h.equals("hs"))) hsCol = c;
                if (decCol < 0 && (h.contains("declare to customs") || h.contains("description"))) decCol = c;
            }
            if (partCol >= 0 && hsCol >= 0 && decCol >= 0) { headerRow = r; break; }
        }
        if (headerRow < 0) return;
        for (int r = headerRow + 1; r < lines.size(); r++) {
            String[] cells = splitCsv(lines.get(r), sep);
            String partRaw = col(cells, partCol);
            if (partRaw.isBlank()) continue;
            String partKey = Normalizer.partNo(partRaw);
            if (partKey.isEmpty()) continue;
            map.put(partKey, MasterDataEntity.builder()
                    .ownerId(ownerId).flow(flow.name()).partKey(partKey)
                    .partRaw(trunc(partRaw, 255))
                    .hsCode(trunc(Normalizer.digits(col(cells, hsCol)), 32))
                    .declareToCustoms(trunc(col(cells, decCol), 1024))
                    .build());
        }
    }

    private static String[] splitCsv(String line, char sep) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') { if (q && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; } else q = !q; }
            else if (ch == sep && !q) { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    private static String col(String[] cells, int i) {
        return i < 0 || i >= cells.length ? "" : cells[i].trim();
    }

    /** Do header: tim hang chua Part + HS(Code) + Declare to customs / Description. */
    private int[] findColumns(Sheet sheet, DataFormatter fmt) {
        int scan = Math.min(sheet.getLastRowNum(), 15);
        for (int r = sheet.getFirstRowNum(); r <= scan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int partCol = -1, hsCol = -1, decCol = -1;
            for (Cell c : row) {
                String h = Normalizer.norm(fmt.formatCellValue(c));
                if (h.isEmpty()) continue;
                if (partCol < 0 && h.contains("part")) partCol = c.getColumnIndex();
                if (hsCol < 0 && (h.contains("hs code") || h.equals("hs"))) hsCol = c.getColumnIndex();
                if (decCol < 0 && (h.contains("declare to customs") || h.contains("description")))
                    decCol = c.getColumnIndex();
            }
            if (partCol >= 0 && hsCol >= 0 && decCol >= 0)
                return new int[]{partCol, hsCol, decCol, r};
        }
        return null;
    }

    private static String cell(DataFormatter fmt, Row row, int col) {
        Cell c = row.getCell(col);
        return c == null ? "" : fmt.formatCellValue(c).trim();
    }

    private static String trunc(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}

