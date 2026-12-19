package com.ddc.reconcile.admin;

import com.ddc.reconcile.auth.UserEntity;
import com.ddc.reconcile.auth.repo.UserRepository;
import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import com.ddc.reconcile.extract.entity.ExtractedFieldEntity;
import com.ddc.reconcile.extract.entity.ReconcileResultEntity;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.extract.repo.ExtractedFieldRepository;
import com.ddc.reconcile.extract.repo.ReconcileResultRepository;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import com.ddc.reconcile.preview.PdfConversionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ddc.reconcile.extract.FieldCatalog.*;

/** Bao cao kiem soat ket qua doi chieu -> PDF kho NGANG (flat ODT -> LibreOffice -> PDF). */
@Service
@RequiredArgsConstructor
public class ReportService {

    private final UserRepository userRepo;
    private final FolderRepository folderRepo;
    private final StoredFileRepository storedFileRepo;
    private final ReconcileResultRepository resultRepo;
    private final ExtractedDocumentRepository extractedDocRepo;
    private final ExtractedFieldRepository fieldRepo;
    private final PdfConversionService pdfConversion;

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy");
    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final Pattern MONTH = Pattern.compile("(\\d{2})\\.(\\d{4})"); // MM.yyyy
    private static final Pattern DAY = Pattern.compile("(\\d{2})\\.(\\d{2})");    // dd.MM

    private static final List<String> HEADER_FIELDS = ALL_HEADER;
    private static final Map<String, String> LABEL = Map.ofEntries(
            Map.entry(SO_VAN_DON, "Số vận đơn"), Map.entry(DIEM_LUU_KHO, "Điểm lưu kho"),
            Map.entry(PHUONG_TIEN, "Phương tiện"), Map.entry(NGAY_HANG_DEN, "Ngày hàng đến"),
            Map.entry(SO_KIEN, "Số kiện"), Map.entry(TONG_TRONG_LUONG, "Tổng trọng lượng"),
            Map.entry(SO_HOA_DON, "Số hóa đơn"), Map.entry(TONG_TRI_GIA_HD, "Tổng trị giá HĐ"),
            Map.entry(INCO_TERMS, "Phương thức vận chuyển"), Map.entry(XUAT_XU, "Xuất xứ"),
            Map.entry(ITEM_HS, "Mã HS"), Map.entry(ITEM_DESC, "Mô tả"),
            Map.entry(ITEM_QTY, "Số lượng"), Map.entry(ITEM_VALUE, "Trị giá"),
            Map.entry(ITEM_XUATXU, "Xuất xứ"));

    /**
     * @param userIds null/rong = tat ca nhan vien. from/to null = khong gioi han thoi gian.
     * @param errors  null/rong = tat ca; neu co -> chi xuat to khai co loi thuoc cac loai da chon.
     *                Ma: SO_VAN_DON, DIEM_LUU_KHO, PHUONG_TIEN, TONG_TRONG_LUONG, SO_HOA_DON,
     *                INCO, TONG_TRI_GIA, HANG_HOA (bat ky dong hang nao sai).
     */
    public byte[] buildPdf(List<Long> userIds, LocalDate from, LocalDate to, List<String> errors) {
        Set<String> errFields = new HashSet<>();
        boolean errGoods = false;
        if (errors != null) for (String e : errors) {
            switch (e == null ? "" : e.trim().toUpperCase()) {
                case "SO_VAN_DON" -> errFields.add(SO_VAN_DON);
                case "DIEM_LUU_KHO" -> errFields.add(DIEM_LUU_KHO);
                case "PHUONG_TIEN" -> errFields.add(PHUONG_TIEN);
                case "TONG_TRONG_LUONG" -> errFields.add(TONG_TRONG_LUONG);
                case "SO_HOA_DON" -> errFields.add(SO_HOA_DON);
                case "INCO" -> errFields.add(INCO_TERMS);
                case "TONG_TRI_GIA" -> errFields.add(TONG_TRI_GIA_HD);
                case "HANG_HOA" -> errGoods = true;
                default -> { }
            }
        }
        final boolean filtering = !errFields.isEmpty() || errGoods;
        final boolean fGoods = errGoods;
        List<UserEntity> all = userRepo.findAll();
        List<UserEntity> selected;
        String source;
        if (userIds == null || userIds.isEmpty()) {
            selected = all; source = "Tất cả nhân viên";
        } else {
            Map<Long, UserEntity> byId = new HashMap<>();
            for (UserEntity u : all) byId.put(u.getId(), u);
            selected = new ArrayList<>();
            for (Long id : userIds) if (byId.containsKey(id)) selected.add(byId.get(id));
            source = selected.isEmpty() ? "—" : String.join(", ", selected.stream().map(this::name).toList());
        }
        // Nap san tat ca lo trong khoang thoi gian (ngay cua lo suy tu MM.yyyy / dd.MM)
        Map<Long, List<FolderEntity>> lotsByUser = new LinkedHashMap<>();
        List<Long> folderIds = new ArrayList<>();
        for (UserEntity u : selected) {
            List<FolderEntity> lots = new ArrayList<>();
            for (FolderEntity lot : lotsOf(u.getId()))
                if (withinRange(lotDate(lot.getRelativePath()), from, to)) lots.add(lot);
            lotsByUser.put(u.getId(), lots);
            for (FolderEntity f : lots) folderIds.add(f.getId());
        }
        Map<Long, List<StoredFileEntity>> filesByFolder = new HashMap<>();
        Map<Long, List<ReconcileResultEntity>> resultsByFolder = new HashMap<>();
        Map<String, Map<String, String>> metaByDeclPath = new HashMap<>(); // relativePath -> {fieldKey: value}
        if (!folderIds.isEmpty()) {
            for (StoredFileEntity f : storedFileRepo.findByFolderIdIn(folderIds))
                filesByFolder.computeIfAbsent(f.getFolderId(), k -> new ArrayList<>()).add(f);
            for (ReconcileResultEntity r : resultRepo.findByFolderIdIn(folderIds))
                resultsByFolder.computeIfAbsent(r.getFolderId(), k -> new ArrayList<>()).add(r);

            // Metadata to khai (ten khach hang / so to khai / ngay dang ky)
            List<ExtractedDocumentEntity> docs = extractedDocRepo.findByFolderIdIn(folderIds).stream()
                    .filter(d -> d.getDocType() == DocType.DECLARATION).toList();
            Map<Long, String> docPath = new HashMap<>();
            for (ExtractedDocumentEntity d : docs) docPath.put(d.getId(), d.getRelativePath());
            if (!docPath.isEmpty())
                for (ExtractedFieldEntity f : fieldRepo.findByDocumentIdIn(docPath.keySet())) {
                    String p = docPath.get(f.getDocumentId());
                    if (p != null && f.getLineIndex() == null)
                        metaByDeclPath.computeIfAbsent(p, k -> new HashMap<>()).putIfAbsent(f.getFieldKey(), f.getValue());
                }
        }

        StringBuilder rows = new StringBuilder();
        int ok = 0, bad = 0, unchecked = 0, stt = 0;

        for (UserEntity u : selected) {
            for (FolderEntity lot : lotsByUser.getOrDefault(u.getId(), List.of())) {
                // 1 lo co the co NHIEU to khai -> moi to khai 1 dong
                List<StoredFileEntity> decls = filesByFolder.getOrDefault(lot.getId(), List.of()).stream()
                        .filter(f -> f.getDocType() == DocType.DECLARATION).toList();
                if (decls.isEmpty()) continue;
                String job = jobNo(lot.getName());
                List<ReconcileResultEntity> lotResults = resultsByFolder.getOrDefault(lot.getId(), List.of());

                for (StoredFileEntity decl : decls) {
                    Map<String, String> meta = metaByDeclPath.getOrDefault(decl.getRelativePath(), Map.of());
                    String customer = meta.getOrDefault(META_CUSTOMER, "");
                    String declNo = meta.getOrDefault(META_DECL_NO, soToKhaiFromName(decl.getFileName()));
                    String declDate = meta.getOrDefault(META_DECL_DATE, "");

                    // Ket qua cua RIENG to khai nay
                    List<ReconcileResultEntity> results = lotResults.stream()
                            .filter(r -> decl.getRelativePath().equals(r.getDeclFile())).toList();

                    // Loc theo loai loi: chi giu to khai co loi thuoc cac loai da chon
                    if (filtering) {
                        boolean sel = results.stream().anyMatch(r -> !"MATCH".equals(r.getStatus())
                                && ((r.getLineIndex() == null && errFields.contains(r.getFieldKey()))
                                || (r.getLineIndex() != null && fGoods)));
                        if (!sel) continue;
                    }

                    String cellStyle, label;
                    List<String> detail;
                    if (results.isEmpty()) { cellStyle = "CellNone"; label = "Chưa kiểm"; detail = List.of("—"); unchecked++; }
                    else if (results.stream().allMatch(r -> "MATCH".equals(r.getStatus()))) {
                        cellStyle = "CellOk"; label = "Chính xác"; detail = List.of("Tất cả khớp"); ok++;
                    } else { cellStyle = "CellBad"; label = "Sai"; detail = buildDetailLines(results); bad++; }

                    stt++;
                    rows.append("<table:table-row>")
                            .append(cell("Cell", "PC", List.of(String.valueOf(stt))))   // STT - giua
                            .append(cell("Cell", "P", List.of(customer)))               // Ten khach hang
                            .append(cell("Cell", "P", List.of(declDate)))               // Ngay to khai
                            .append(cell("Cell", "P", List.of(job)))                    // So JOB
                            .append(cell("Cell", "P", List.of(declNo)))                 // So to khai
                            .append(cell(cellStyle, "PB", List.of(label)))              // Ket qua - giua
                            .append(cell("Cell", "PR", detail))                         // Chi tiet - phai
                            .append("</table:table-row>");
                }
            }
        }
        int total = ok + bad + unchecked;
        String range = (from == null && to == null) ? "Tất cả"
                : (from == null ? "… " : from.format(DMY)) + " - " + (to == null ? " …" : to.format(DMY));
        String fodt = renderFodt(source, range, rows.toString(), ok, bad, unchecked, total);
        return toPdfBytes(fodt);
    }

    // ---- FODT ----
    // Cot: STT | Ten khach hang | Ngay to khai | So JOB | So to khai | Ket qua | Chi tiet
    private static final String[] COL_W =
            {"1.2cm", "5.3cm", "2.3cm", "2.8cm", "2.8cm", "2.2cm", "11.1cm"};
    private static final String[] COL_HEAD =
            {"STT", "Tên khách hàng", "Ngày tờ khai", "Số JOB", "Số tờ khai", "Kết quả", "Chi tiết"};

    private String renderFodt(String source, String range, String rowsXml,
                              int ok, int bad, int unchecked, int total) {
        String now = ZonedDateTime.now(ZONE).format(TS);

        StringBuilder colStyles = new StringBuilder();
        StringBuilder cols = new StringBuilder();
        for (int i = 0; i < COL_W.length; i++) {
            colStyles.append("<style:style style:name=\"Co").append(i).append("\" style:family=\"table-column\">")
                    .append("<style:table-column-properties style:column-width=\"").append(COL_W[i]).append("\"/></style:style>");
            cols.append("<table:table-column table:style-name=\"Co").append(i).append("\"/>");
        }

        StringBuilder head = new StringBuilder("<table:table-row>");
        for (int i = 0; i < COL_HEAD.length; i++) {
            String hs = i == 0 ? "PHC" : (i == COL_HEAD.length - 1 ? "PHR" : "PH"); // STT giua, Chi tiet phai
            head.append(cell("CellHead", hs, List.of(COL_HEAD[i])));
        }
        head.append("</table:table-row>");

        String body = rowsXml.isEmpty()
                ? "<table:table-row>" + cell("Cell", "P", List.of("Không có hồ sơ")) + "</table:table-row>"
                : rowsXml;

        String footer =
                "<table:table table:name=\"Foot\" table:style-name=\"TblFoot\">"
                        + "<table:table-column table:number-columns-repeated=\"4\"/>"
                        + "<table:table-row>"
                        + footCell("CellOk", "Tổng chính xác", ok)
                        + footCell("CellBad", "Tổng sai", bad)
                        + footCell("CellNone", "Tổng chưa kiểm", unchecked)
                        + footCell("CellTotal", "Tổng hồ sơ", total)
                        + "</table:table-row></table:table>";

        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<office:document xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\""
                + " xmlns:style=\"urn:oasis:names:tc:opendocument:xmlns:style:1.0\""
                + " xmlns:text=\"urn:oasis:names:tc:opendocument:xmlns:text:1.0\""
                + " xmlns:table=\"urn:oasis:names:tc:opendocument:xmlns:table:1.0\""
                + " xmlns:fo=\"urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0\""
                + " office:version=\"1.2\" office:mimetype=\"application/vnd.oasis.opendocument.text\">"
                + "<office:automatic-styles>"
                + "<style:page-layout style:name=\"PL\"><style:page-layout-properties fo:page-width=\"29.7cm\" fo:page-height=\"21cm\" style:print-orientation=\"landscape\" fo:margin-top=\"1cm\" fo:margin-bottom=\"1cm\" fo:margin-left=\"1cm\" fo:margin-right=\"1cm\"/>"
                + "<style:header-style><style:header-footer-properties fo:min-height=\"2.4cm\" fo:margin-bottom=\"0.3cm\"/></style:header-style></style:page-layout>"
                + "<style:style style:name=\"Title\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"18pt\" fo:font-weight=\"bold\"/></style:style>"
                + "<style:style style:name=\"Sub\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"9pt\" fo:color=\"#666666\"/></style:style>"
                + "<style:style style:name=\"Meta\" style:family=\"paragraph\"><style:paragraph-properties fo:margin-top=\"0.1cm\"/><style:text-properties fo:font-size=\"10pt\"/></style:style>"
                + "<style:style style:name=\"P\" style:family=\"paragraph\"><style:text-properties fo:font-size=\"9pt\"/></style:style>"
                + "<style:style style:name=\"PC\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"9pt\"/></style:style>"
                + "<style:style style:name=\"PR\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"end\"/><style:text-properties fo:font-size=\"9pt\"/></style:style>"
                + "<style:style style:name=\"PH\" style:family=\"paragraph\"><style:text-properties fo:font-size=\"9pt\" fo:font-weight=\"bold\" fo:color=\"#ffffff\"/></style:style>"
                + "<style:style style:name=\"PHC\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"9pt\" fo:font-weight=\"bold\" fo:color=\"#ffffff\"/></style:style>"
                + "<style:style style:name=\"PHR\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"end\"/><style:text-properties fo:font-size=\"9pt\" fo:font-weight=\"bold\" fo:color=\"#ffffff\"/></style:style>"
                + "<style:style style:name=\"PB\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"9pt\" fo:font-weight=\"bold\"/></style:style>"
                + "<style:style style:name=\"PFk\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"8pt\" fo:color=\"#555555\"/></style:style>"
                + "<style:style style:name=\"PFv\" style:family=\"paragraph\"><style:paragraph-properties fo:text-align=\"center\"/><style:text-properties fo:font-size=\"15pt\" fo:font-weight=\"bold\"/></style:style>"
                + cellStyle("Cell", null) + cellStyle("CellHead", "#2b3a4a") + cellStyle("CellOk", "#e4f6e8")
                + cellStyle("CellBad", "#fde7e7") + cellStyle("CellNone", "#eceff1") + cellStyle("CellTotal", "#e8eef6")
                + "<style:style style:name=\"Tbl\" style:family=\"table\"><style:table-properties style:width=\"27.7cm\" table:align=\"left\"/></style:style>"
                + "<style:style style:name=\"TblFoot\" style:family=\"table\"><style:table-properties style:width=\"27.7cm\" table:align=\"left\" fo:margin-top=\"0.4cm\"/></style:style>"
                + colStyles
                + "</office:automatic-styles>"
                // Header LAP LAI tren moi trang: tieu de + thoi gian xuat + khoang thoi gian (bo Nguon du lieu)
                + "<office:master-styles><style:master-page style:name=\"Standard\" style:page-layout-name=\"PL\">"
                + "<style:header>"
                + "<text:p text:style-name=\"Title\">BÁO CÁO KIỂM SOÁT</text:p>"
                + "<text:p text:style-name=\"Sub\">Đối chiếu dữ liệu tờ khai hải quan</text:p>"
                + "<text:p text:style-name=\"Meta\">Thời gian xuất báo cáo: " + esc(now) + "</text:p>"
                + "<text:p text:style-name=\"Meta\">Khoảng thời gian: " + esc(range) + "</text:p>"
                + "</style:header></style:master-page></office:master-styles>"
                + "<office:body><office:text>"
                + "<table:table table:name=\"T\" table:style-name=\"Tbl\">" + cols
                + "<table:table-header-rows>" + head + "</table:table-header-rows>" + body + "</table:table>"
                + footer
                + "</office:text></office:body></office:document>";
    }

    private String footCell(String style, String k, int v) {
        return "<table:table-cell table:style-name=\"" + style + "\" office:value-type=\"string\">"
                + "<text:p text:style-name=\"PFk\">" + esc(k) + "</text:p>"
                + "<text:p text:style-name=\"PFv\">" + v + "</text:p></table:table-cell>";
    }

    private String cell(String cellStyle, String paraStyle, List<String> lines) {
        StringBuilder sb = new StringBuilder("<table:table-cell table:style-name=\"" + cellStyle + "\" office:value-type=\"string\">");
        if (lines.isEmpty()) sb.append("<text:p text:style-name=\"").append(paraStyle).append("\"></text:p>");
        for (String ln : lines)
            sb.append("<text:p text:style-name=\"").append(paraStyle).append("\">").append(esc(ln)).append("</text:p>");
        return sb.append("</table:table-cell>").toString();
    }

    private String cellStyle(String name, String bg) {
        String bgAttr = bg == null ? "" : " fo:background-color=\"" + bg + "\"";
        return "<style:style style:name=\"" + name + "\" style:family=\"table-cell\">"
                + "<style:table-cell-properties fo:border=\"0.5pt solid #999999\" fo:padding=\"0.08cm\""
                + bgAttr + "/></style:style>";
    }

    private List<String> buildDetailLines(List<ReconcileResultEntity> results) {
        List<String> parts = new ArrayList<>();
        Map<String, ReconcileResultEntity> header = new HashMap<>();
        Map<Integer, Map<String, ReconcileResultEntity>> lines = new TreeMap<>();
        for (ReconcileResultEntity r : results) {
            if (r.getLineIndex() == null) header.put(r.getFieldKey(), r);
            else lines.computeIfAbsent(r.getLineIndex(), k -> new HashMap<>()).put(r.getFieldKey(), r);
        }
        for (String f : HEADER_FIELDS) {
            ReconcileResultEntity r = header.get(f);
            if (r == null) continue;
            String ln = detailLine(labelOf(f), r, "");
            if (ln != null) parts.add(ln);
        }
        int idx = 0;
        for (Map.Entry<Integer, Map<String, ReconcileResultEntity>> e : lines.entrySet()) {
            idx++;
            for (String f : List.of(ITEM_DESC, ITEM_QTY, ITEM_VALUE, ITEM_XUATXU)) {
                ReconcileResultEntity r = e.getValue().get(f);
                if (r == null) continue;
                String ln = detailLine(labelOf(f), r, "Dòng " + idx + " · ");
                if (ln != null) parts.add(ln);
            }
        }
        return parts.isEmpty() ? List.of("Tất cả khớp") : parts;
    }

    /** 1 dong chi tiet loi: ro rang 3 phan - field nao sai, tren to khai la gi, tren chung tu co/khong + gia tri. */
    private String detailLine(String label, ReconcileResultEntity r, String prefix) {
        String tk = nv(r.getTokhaiValue());
        if ("MISMATCH".equals(r.getStatus())) {
            String src = nv(r.getSourceValue());
            String file = r.getSourceFileName();
            String where = (file == null || file.isBlank()) ? "chứng từ" : file;
            return "• " + prefix + label + " — SAI: tờ khai «" + tk + "»; trên " + where + ": «" + src + "»";
        }
        if ("MISSING".equals(r.getStatus()))
            return "• " + prefix + label + " — SAI: tờ khai «" + tk + "»; không tìm thấy trên chứng từ";
        return null;
    }

    private String labelOf(String f) {
        String l = LABEL.get(f);
        return l != null ? l : f;
    }

    private byte[] toPdfBytes(String fodt) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("bao-cao-", ".fodt");
            Files.writeString(tmp, fodt);
            Path pdf = pdfConversion.toPdf(tmp);
            return Files.readAllBytes(pdf);
        } catch (Exception e) {
            throw new RuntimeException("Tạo PDF báo cáo lỗi: " + e.getMessage(), e);
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
        }
    }

    /** Suy ngay cua lo tu path: .../MM.yyyy/dd.MM/<lo>. Tra null neu khong xac dinh. */
    private LocalDate lotDate(String relPath) {
        if (relPath == null) return null;
        Integer yyyy = null, mm = null, dd = null;
        for (String p : relPath.split("/")) {
            Matcher mo = MONTH.matcher(p);
            if (mo.matches()) { mm = Integer.valueOf(mo.group(1)); yyyy = Integer.valueOf(mo.group(2)); continue; }
            Matcher da = DAY.matcher(p);
            if (da.matches()) dd = Integer.valueOf(da.group(1)); // phan sau la thang, lay thang tu MONTH
        }
        if (yyyy == null || mm == null || dd == null) return null;
        try { return LocalDate.of(yyyy, mm, dd); } catch (Exception e) { return null; }
    }

    /** Lo nam trong khoang [from, to]. Neu co loc thoi gian ma lo khong xac dinh duoc ngay -> loai. */
    private boolean withinRange(LocalDate date, LocalDate from, LocalDate to) {
        if (from == null && to == null) return true;
        if (date == null) return false;
        if (from != null && date.isBefore(from)) return false;
        if (to != null && date.isAfter(to)) return false;
        return true;
    }

    private List<FolderEntity> lotsOf(Long ownerId) {
        List<FolderEntity> l = new ArrayList<>();
        l.addAll(folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType.IMPORT, FolderLevel.LOT, ownerId));
        l.addAll(folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType.EXPORT, FolderLevel.LOT, ownerId));
        l.sort(Comparator.comparing(FolderEntity::getRelativePath));
        return l;
    }

    private String name(UserEntity u) {
        return (u.getFullName() != null && !u.getFullName().isBlank()) ? u.getFullName() : u.getUsername();
    }

    /** So JOB = phan truoc " - " cua ten lo. "LG26120734 - AWB 2104038753" -> "LG26120734". */
    private static String jobNo(String lotName) {
        if (lotName == null) return "";
        int i = lotName.indexOf(" -");
        return (i > 0 ? lotName.substring(0, i) : lotName).trim();
    }

    /** So to khai suy tu ten file (du phong khi chua trich duoc): lay day so dai nhat (>=6 chu so). */
    private static String soToKhaiFromName(String fileName) {
        if (fileName == null) return "";
        Matcher m = Pattern.compile("(\\d{6,})").matcher(fileName);
        String last = "";
        while (m.find()) last = m.group();
        return last;
    }

    private static String nv(String s) { return s == null || s.isBlank() ? "(trống)" : s; }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
