package com.ddc.reconcile.ecus;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * HANDOFF v5 — Dựng {@link ReconcileModel} cho 1 invoice đã trích xuất data.
 *
 * Nguồn field:
 *  - fixed   : hằng hệ thống (vd Cơ quan HQ 47D3).
 *  - rule    : suy ra theo quy tắc (vd mã nước XK từ data).
 *  - extract : set lúc tạo (vd mã loại hình lấy từ tên folder).
 *  - manual  : cần nhập tay.
 *  - history : từ hồ sơ người khai / lịch sử đối tác (một số field chưa wire → value rỗng,
 *              note giải thích; sẽ bổ sung khi có bảng hồ sơ).
 *  - ai      : trích từ chứng từ. Định vị value trong text-layer PDF ({@link PdfWordIndex})
 *              → doc/page/bbox + score heuristic (khớp text). Không thấy → score thấp.
 *
 * LƯU Ý: mapping field dưới đây dựng theo layout ảnh 2 (NHẬP KHẨU). Giá trị cố định/quy tắc
 * và danh sách field có thể cần chỉnh theo nghiệp vụ thực tế — logic gom 1 chỗ (service này).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EcusReconcileService {

    private final EcusInvoiceRepository invoiceRepo;
    private final ObjectMapper om;
    private final com.ddc.reconcile.preview.PdfConversionService pdfConversion;
    private final EcusSciParser sciParser;
    private final EcusExportBundleSplitter bundleSplitter;

    // ───────────────────────── PUBLIC ─────────────────────────

    public ReconcileModel build(EcusInvoiceEntity inv) {
        boolean isImport = "IMPORT".equalsIgnoreCase(inv.getFlow());

        // 1) Resolve chứng từ (đường dẫn file) theo flow.
        Map<String, Path> docPaths = resolveDocPaths(inv, isImport);

        // 1b) XUẤT KHẨU: bundle nhiều trang (scan) → tách 2 preview RIÊNG:
        //     CARRIER (trang 1 = đơn vị vận chuyển) + MAIN (trang Commercial Invoice, mặc định
        //     trang 2). Trang 3–4 (packing list) bỏ. Không tách được → giữ nguyên bundle.
        if (!isImport) {
            Path bundle = docPaths.get("MAIN");
            if (bundle != null) {
                EcusExportBundleSplitter.Split sp = bundleSplitter.split(bundle);
                if (sp.ok()) {
                    Map<String, Path> m = new LinkedHashMap<>();
                    m.put("CARRIER", sp.carrier());
                    m.put("MAIN", sp.invoice());
                    docPaths = m;
                }
            }
        }

        // 2) Build index text+bbox cho các PDF (để scoring + định vị). DOCX (notice) →
        //    convert sang PDF (LibreOffice) để render + định vị được.
        Map<String, PdfWordIndex> idx = new LinkedHashMap<>();
        List<ReconcileModel.Doc> docs = new ArrayList<>();
        for (Map.Entry<String, Path> e : docPaths.entrySet()) {
            String id = e.getKey();
            Path renderable = renderablePdf(e.getValue());
            if (renderable != null) {
                try {
                    int maxP = "NOTICE".equals(id) ? 1 : Integer.MAX_VALUE; // notice: chỉ trang 1
                    PdfWordIndex wi = PdfWordIndex.build(renderable, maxP);
                    idx.put(id, wi);
                    docs.add(ReconcileModel.Doc.builder()
                            .id(id).label(docLabel(id)).kind("pdf")
                            .page_count(wi.pageCount()).page_sizes(wi.pageSizes())
                            .has_text(wi.hasText()).build());
                    continue;
                } catch (Exception ex) {
                    log.warn("Index PDF fail doc={} file={}: {}", id, renderable, ex.getMessage());
                }
            }
            // Không render được → chỉ liệt kê, không ảnh/bbox.
            docs.add(ReconcileModel.Doc.builder()
                    .id(id).label(docLabel(id)).kind("text")
                    .page_count(0).has_text(false).build());
        }

        // 2b) Parse SCI TRỰC TIẾP (SciInvoiceParser) → bbox CHÍNH XÁC theo nhãn/cột cho
        //     field SCI + từng ô dòng hàng. Toạ độ chuẩn hoá (0..1) → convert px theo page SCI.
        String sciId = isImport ? "SCI" : "MAIN";
        SciData sci = parseSci(sciId, docPaths.get(sciId), idx.get(sciId));

        // 3) Parse AI data (nếu đã có).
        EcusExportDto d = null;
        if (inv.getAiDataJson() != null && !inv.getAiDataJson().isBlank()) {
            try { d = om.readValue(inv.getAiDataJson(), EcusExportDto.class); }
            catch (Exception ex) { log.warn("Parse aiData fail inv={}: {}", inv.getInvoiceNo(), ex.getMessage()); }
        }

        // AI trả bbox cho field đọc từ ảnh AWB (scan) — convert px theo trang AWB.
        // OCR index cho chứng từ scan (AWB) — fuzzy match giá trị AI → bbox.
        Map<String, OcrWordIndex> ocrIdx = buildOcrIdx(inv);

        // Chứng từ SCAN có OCR (AWB nhập; CARRIER/MAIN xuất): dùng kích thước ẢNH OCR (đã xoay
        // đúng chiều) cho preview → box_norm khớp mọi hướng. Reconcile sẽ phục vụ ảnh OCR này.
        for (ReconcileModel.Doc dd : docs) {
            OcrWordIndex owi = ocrIdx.get(dd.getId());
            if (owi != null && owi.width() > 0 && owi.imageFile() != null) {
                dd.setKind("pdf"); dd.setPage_count(1); dd.setHas_text(false);
                dd.setPage_sizes(List.of(new int[]{owi.width(), owi.height()}));
            }
        }

        List<ReconcileModel.Section> sections = (d == null)
                ? List.of()
                : (isImport ? buildImport(d, idx, inv.getFolderName(), sci, ocrIdx)
                : buildExport(d, idx, inv.getFolderName(), sci, ocrIdx));

        // Dòng hàng: NHẬP dùng SCI parser (text-layer); XUẤT là scan → fuzzy-match từng ô
        // qua OCR trên MAIN (Commercial Invoice).
        List<ReconcileModel.Item> items = (d == null) ? List.of()
                : (isImport ? buildItems(d, idx, sci) : buildItemsExport(d, ocrIdx));

        ReconcileModel model = ReconcileModel.builder()
                .invoice_no(inv.getInvoiceNo())
                .flow(inv.getFlow())
                .folder_name(inv.getFolderName())
                .has_ai_data(d != null)
                .docs(docs)
                .sections(sections)
                .items(items)
                .build();
        logDiagnostic(model);
        return model;
    }

    /** HANDOFF v5: log CHẨN ĐOÁN toạ độ — in doc/page/bbox/score mỗi field + dòng hàng. */
    public void logDiagnostic(ReconcileModel m) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n═══ RECONCILE DIAGNOSTIC invoice=").append(m.getInvoice_no())
                .append(" flow=").append(m.getFlow()).append(" ═══\n");
        sb.append("DOCS: ");
        if (m.getDocs() != null) for (ReconcileModel.Doc d : m.getDocs()) {
            sb.append(String.format("[%s kind=%s pages=%d hasText=%s] ",
                    d.getId(), d.getKind(), d.getPage_count(), d.isHas_text()));
        }
        sb.append("\n");
        if (m.getSections() != null) for (ReconcileModel.Section s : m.getSections()) {
            sb.append("── ").append(s.getTitle()).append("\n");
            for (ReconcileModel.Field f : s.getFields()) {
                sb.append(String.format("  %-22s src=%-8s score=%-4s doc=%-6s page=%s bbox=%s  val=%s%n",
                        f.getKey(), f.getSource(), f.getScore(),
                        f.getDoc() == null ? "-" : f.getDoc(),
                        f.getPage() == null ? "-" : f.getPage(),
                        f.getBbox() == null ? "null" : java.util.Arrays.toString(f.getBbox()),
                        f.getValue()));
            }
        }
        if (m.getItems() != null && !m.getItems().isEmpty()) {
            sb.append("── HÀNG HÓA\n");
            for (ReconcileModel.Item it : m.getItems()) {
                sb.append(String.format("  #%-2d part=%-16s score=%-4s doc=%-6s page=%s part_px=%s desc_px=%s qty_px=%s val_px=%s coo_px=%s%n",
                        it.getIdx(), it.getPart_number(), it.getScore(),
                        it.getDoc() == null ? "-" : it.getDoc(),
                        it.getPage() == null ? "-" : it.getPage(),
                        java.util.Arrays.toString(it.getBbox_part()),
                        java.util.Arrays.toString(it.getBbox_description()),
                        java.util.Arrays.toString(it.getBbox_so_luong()),
                        java.util.Arrays.toString(it.getBbox_tri_gia()),
                        java.util.Arrays.toString(it.getBbox_xuat_xu())));
            }
        }
        sb.append("═══════════════════════════════════════════════════\n");
        log.info(sb.toString());
    }

    /** Trả PDF render được từ file nguồn: .pdf giữ nguyên; .docx/.doc/.xls* → convert. */
    private Path renderablePdf(Path raw) {
        if (raw == null) return null;
        String n = raw.getFileName().toString().toLowerCase();
        if (n.endsWith(".pdf")) return raw;
        try {
            return pdfConversion.toPdf(raw);
        } catch (Exception ex) {
            log.warn("Convert {} → PDF fail: {}", raw, ex.getMessage());
            return null;
        }
    }

    // ─────────── SCI parser (bbox chính xác theo nhãn/cột) ───────────

    private record Loc(int page, int[] bbox) {}
    private record SciItem(int page, String part, int[] part_px, int[] desc_px, int[] qty_px, int[] val_px, int[] coo_px) {}
    private record SciData(String docId, Map<String, Loc> header, List<SciItem> items, boolean ok) {}

    /** Parse SCI → header bbox + item cells bbox (px). Scan/parse fail → ok=false. */
    private SciData parseSci(String docId, Path rawSci, PdfWordIndex sciIdx) {
        Map<String, Loc> header = new LinkedHashMap<>();
        List<SciItem> items = new ArrayList<>();
        if (rawSci == null || sciIdx == null || sciIdx.pageSizes().isEmpty()) {
            return new SciData(docId, header, items, false);
        }
        Path pdf = renderablePdf(rawSci);
        if (pdf == null) return new SciData(docId, header, items, false);
        List<EcusSciParser.SciField> evs;
        try { evs = sciParser.parse(pdf); }
        catch (Exception ex) { log.warn("SciParser fail: {}", ex.getMessage()); return new SciData(docId, header, items, false); }
        if (evs == null || evs.isEmpty()) return new SciData(docId, header, items, false);

        List<int[]> pages = sciIdx.pageSizes();
        Map<Integer, Map<String, EcusSciParser.SciField>> byLine = new LinkedHashMap<>();
        for (EcusSciParser.SciField ev : evs) {
            String k = ev.key();
            if (ev.lineIndex() == null) {
                if (k != null) header.put(k, new Loc(ev.page(), frac2px(ev, pages)));
            } else {
                byLine.computeIfAbsent(ev.lineIndex(), x -> new LinkedHashMap<>()).put(k, ev);
            }
        }
        for (Map.Entry<Integer, Map<String, EcusSciParser.SciField>> e : byLine.entrySet()) {
            Map<String, EcusSciParser.SciField> m = e.getValue();
            EcusSciParser.SciField part = m.get(EcusSciParser.ITEM_PART);
            items.add(new SciItem(
                    part == null ? 0 : part.page(),
                    part == null ? "" : nz(part.value()),
                    part == null ? null : frac2px(part, pages),
                    frac2px(m.get(EcusSciParser.ITEM_DESC), pages),
                    frac2px(m.get(EcusSciParser.ITEM_QTY), pages),
                    frac2px(m.get(EcusSciParser.ITEM_VALUE), pages),
                    frac2px(m.get(EcusSciParser.ITEM_XUATXU), pages)));
        }
        return new SciData(docId, header, items, true);
    }

    /** SciField (fraction 0..1) → px theo kích thước trang (DPI chuẩn). null-safe. */
    private int[] frac2px(EcusSciParser.SciField ev, List<int[]> pages) {
        if (ev == null || pages == null || pages.isEmpty()) return null;
        int pg = ev.page();
        if (pg < 0 || pg >= pages.size()) pg = 0;
        int[] ps = pages.get(pg);
        return new int[]{
                (int) Math.round(ev.bx() * ps[0]),
                (int) Math.round(ev.by() * ps[1]),
                (int) Math.round(ev.bw() * ps[0]),
                (int) Math.round(ev.bh() * ps[1])};
    }

    /** Dựng OcrWordIndex từ cột ocr_json (mỗi role: AWB...). Rỗng nếu chưa có OCR. */
    private Map<String, OcrWordIndex> buildOcrIdx(EcusInvoiceEntity inv) {
        Map<String, OcrWordIndex> m = new LinkedHashMap<>();
        if (inv.getOcrJson() == null || inv.getOcrJson().isBlank()) return m;
        try {
            JsonNode root = om.readTree(inv.getOcrJson());
            root.fieldNames().forEachRemaining(role -> m.put(role, OcrWordIndex.fromDoc(root.get(role))));
        } catch (Exception e) {
            log.warn("Parse ocrJson fail inv={}: {}", inv.getInvoiceNo(), e.getMessage());
        }
        return m;
    }

    /**
     * Field chứng từ SCAN (AWB): ưu tiên text-match trên doc CÓ text-layer (SCI/NOTICE);
     * không được thì FUZZY-MATCH giá trị AI trong OCR của doc scan → bbox (chịu được OCR đọc sai).
     */
    private ReconcileModel.Field aiOcr(String key, String label, String value,
                                       Map<String, PdfWordIndex> idx, Map<String, OcrWordIndex> ocrIdx,
                                       String... docPriority) {
        ReconcileModel.Field f = ai(key, label, value, idx, docPriority);
        if (f.getBbox() != null) return f; // đã định vị bằng text-layer (chính xác)
        String v = nz(value);
        if (!v.isEmpty()) {
            for (String docId : docPriority) {
                OcrWordIndex owi = ocrIdx.get(docId);
                if (owi == null || owi.isEmpty() || owi.width() <= 0) continue;
                // box_norm × kích thước ẢNH OCR (reconcile hiển thị đúng ảnh này) → khớp mọi hướng.
                OcrWordIndex.Hit hit = owi.locate(v, owi.width(), owi.height());
                if (hit != null) {
                    return ReconcileModel.Field.builder().key(key).label(label).value(v).source("ai")
                            .doc(docId).page(0).bbox(hit.bbox()).score(hit.score())
                            .note("Định vị bằng OCR trên " + docLabel(docId) + " (fuzzy)").build();
                }
            }
        }
        return f; // giữ field text-match (score thấp) nếu OCR cũng không ra
    }

    /**
     * Field XUẤT KHẨU: FUZZY-MATCH value NEO theo NHÃN trên chứng từ scan (OcrWordIndex).
     * Dùng cho các field value ngắn/mơ hồ (số kiện, currency, ngày, freight...). Có nhãn khớp
     * → vị trí tin cậy (score cao, xanh). Không thấy nhãn → fallback value-only (score ≤70,
     * cam = cảnh báo "có thể sai ô"). Không ra gì → score 50, chưa định vị.
     */
    private ReconcileModel.Field aiOcrNear(String key, String label, String value,
                                           Map<String, OcrWordIndex> ocrIdx, List<String> labels,
                                           int mode, String... docPriority) {
        String v = nz(value);
        ReconcileModel.Field.FieldBuilder b = ReconcileModel.Field.builder()
                .key(key).label(label).value(v).source("ai");
        if (v.isEmpty()) return b.note("AI không trích được").score(0).build();
        List<String> variants = valueVariants(v);
        // 1) Neo theo nhãn (chính xác ô).
        for (String docId : docPriority) {
            OcrWordIndex owi = ocrIdx.get(docId);
            if (owi == null || owi.isEmpty() || owi.width() <= 0) continue;
            OcrWordIndex.Hit hit = owi.locateNear(variants, labels, owi.width(), owi.height(), mode);
            if (hit != null) {
                return b.doc(docId).page(0).bbox(hit.bbox()).score(hit.score())
                        .note("Định vị theo nhãn \"" + labels.get(0) + "\" trên " + docLabel(docId)).build();
            }
        }
        // 2) Fallback: value-only (có thể trúng ô khác) → cảnh báo cam.
        for (String docId : docPriority) {
            OcrWordIndex owi = ocrIdx.get(docId);
            if (owi == null || owi.isEmpty() || owi.width() <= 0) continue;
            OcrWordIndex.Hit hit = owi.locate(variants, owi.width(), owi.height());
            if (hit != null) {
                return b.doc(docId).page(0).bbox(hit.bbox()).score(Math.min(hit.score(), 70))
                        .note("Chưa thấy nhãn \"" + labels.get(0) + "\" — định vị gần đúng, cần kiểm").build();
            }
        }
        return b.score(50).note("AI điền — chưa định vị được trong chứng từ (cần kiểm)").build();
    }

    /** Field dùng bbox CHÍNH XÁC từ SCI parser (nếu có), fallback text-match. */
    private ReconcileModel.Field aiSci(String key, String label, String value, String sciKey,
                                       SciData sci, Map<String, PdfWordIndex> idx, String... docPriority) {
        String v = nz(value);
        if (sci.ok() && sci.header().containsKey(sciKey)) {
            Loc loc = sci.header().get(sciKey);
            if (loc != null && loc.bbox() != null) {
                return ReconcileModel.Field.builder().key(key).label(label).value(v).source("ai")
                        .doc(sci.docId()).page(loc.page()).bbox(loc.bbox()).score(100)
                        .note("Trích đúng vị trí từ " + docLabel(sci.docId())).build();
            }
        }
        return ai(key, label, value, idx, docPriority);
    }

    /** Dòng hàng (hàng hóa) — bbox từng ô lấy CHÍNH XÁC từ SCI parser (ghép theo part). */
    private List<ReconcileModel.Item> buildItems(EcusExportDto d, Map<String, PdfWordIndex> idx, SciData sci) {
        if (d.getItems() == null || d.getItems().isEmpty()) return List.of();
        List<ReconcileModel.Item> out = new ArrayList<>();
        int i = 1;
        for (EcusExportDto.LineItem li : d.getItems()) {
            ReconcileModel.Item.ItemBuilder b = ReconcileModel.Item.builder()
                    .idx(i++)
                    .part_number(nz(li.getPart_number()))
                    .description(nz(li.getDescription_of_goods()))
                    .so_luong(num(li.getSo_luong()))
                    .don_gia(num(li.getDon_gia()))
                    .tri_gia(num(li.getTri_gia()))
                    .xuat_xu(nz(li.getXuat_xu()));
            // Ghép với dòng SCI parser theo part number (so khớp đã normalize) → bbox từng ô.
            SciItem m = matchSciItem(sci, nz(li.getPart_number()));
            if (m != null) {
                b.doc(sci.docId()).page(m.page()).score(100)
                        .bbox_part(m.part_px()).bbox_description(m.desc_px())
                        .bbox_so_luong(m.qty_px())
                        .bbox_tri_gia(m.val_px()).bbox_xuat_xu(m.coo_px());
                // Score từng ô: parser SCI khớp chính xác → ô có bbox = 100, không có = null.
                b.score_part(m.part_px() != null ? 100 : null)
                        .score_description(m.desc_px() != null ? 100 : null)
                        .score_so_luong(m.qty_px() != null ? 100 : null)
                        .score_tri_gia(m.val_px() != null ? 100 : null)
                        .score_xuat_xu(m.coo_px() != null ? 100 : null);
            } else {
                b.score(50);
            }
            out.add(b.build());
        }
        return out;
    }

    /**
     * Dòng hàng XUẤT KHẨU (scan) — fuzzy-match TỪNG Ô trên MAIN (Commercial Invoice) qua OCR.
     * Neo theo part number (hoặc mô tả) để biết DÒNG, rồi tìm SL/trị giá/xuất xứ TRONG DẢI dòng
     * đó (tránh trúng số cùng giá trị ở dòng khác). Copy tinh thần buildItems (nhập) nhưng dùng
     * OcrWordIndex thay cho SciParser.
     */
    private List<ReconcileModel.Item> buildItemsExport(EcusExportDto d, Map<String, OcrWordIndex> ocrIdx) {
        if (d.getItems() == null || d.getItems().isEmpty()) return List.of();
        OcrWordIndex owi = ocrIdx.get("MAIN");
        boolean canLoc = owi != null && !owi.isEmpty() && owi.width() > 0;
        int W = canLoc ? owi.width() : 0, H = canLoc ? owi.height() : 0;
        double band = 0.035; // ±3.5% chiều cao ảnh quanh dòng → coi là cùng hàng

        List<ReconcileModel.Item> out = new ArrayList<>();
        int i = 1;
        for (EcusExportDto.LineItem li : d.getItems()) {
            String part = nz(li.getPart_number());
            String desc = nz(li.getDescription_of_goods());
            ReconcileModel.Item.ItemBuilder b = ReconcileModel.Item.builder()
                    .idx(i++)
                    .part_number(part)
                    .description(desc)
                    .so_luong(num(li.getSo_luong()))
                    .don_gia(num(li.getDon_gia()))
                    .tri_gia(num(li.getTri_gia()))
                    .xuat_xu(nz(li.getXuat_xu()));

            if (canLoc) {
                // Neo dòng: ưu tiên part number (distinctive), fallback mô tả hàng.
                OcrWordIndex.Hit anchor = part.isEmpty() ? null : owi.locate(List.of(part), W, H);
                int[] partBox = anchor != null ? anchor.bbox() : null;
                OcrWordIndex.Hit descHit = desc.isEmpty() ? null : owi.locate(List.of(desc), W, H);
                if (anchor == null && descHit != null) anchor = descHit;
                double rowCy = anchor != null ? OcrWordIndex.cyOf(anchor.bbox(), H) : -1;

                int[] descBox = descHit != null ? descHit.bbox() : null;
                int[] qtyBox = null, valBox = null, cooBox = null;
                Integer scPart = anchor != null && partBox != null ? anchor.score() : null;
                Integer scDesc = descHit != null ? descHit.score() : null;
                Integer scQty = null, scVal = null, scCoo = null;
                if (rowCy >= 0) {
                    OcrWordIndex.Hit h;
                    if (!num(li.getSo_luong()).isEmpty()
                            && (h = owi.locateInBand(List.of(num(li.getSo_luong())), rowCy, band, W, H)) != null) {
                        qtyBox = h.bbox(); scQty = h.score();
                    }
                    if (!num(li.getTri_gia()).isEmpty()
                            && (h = owi.locateInBand(List.of(num(li.getTri_gia())), rowCy, band, W, H)) != null) {
                        valBox = h.bbox(); scVal = h.score();
                    }
                    if (!nz(li.getXuat_xu()).isEmpty()
                            && (h = owi.locateInBand(List.of(nz(li.getXuat_xu())), rowCy, band, W, H)) != null) {
                        cooBox = h.bbox(); scCoo = h.score();
                    }
                }
                if (anchor != null) {
                    b.doc("MAIN").page(0)
                            .bbox_part(partBox).bbox_description(descBox)
                            .bbox_so_luong(qtyBox).bbox_tri_gia(valBox).bbox_xuat_xu(cooBox)
                            .score_part(scPart).score_description(scDesc)
                            .score_so_luong(scQty).score_tri_gia(scVal).score_xuat_xu(scCoo);
                    // Score tổng = trung bình các ô định vị được (để chấm điểm dòng).
                    int sum = 0, cnt = 0;
                    for (Integer s : new Integer[]{scPart, scDesc, scQty, scVal, scCoo})
                        if (s != null) { sum += s; cnt++; }
                    b.score(cnt > 0 ? sum / cnt : 50);
                } else {
                    b.score(50); // không neo được dòng nào
                }
            } else {
                b.score(50);
            }
            out.add(b.build());
        }
        return out;
    }

    private SciItem matchSciItem(SciData sci, String part) {
        if (!sci.ok() || part.isEmpty()) return null;
        String np = PdfWordIndex.norm(part);
        SciItem best = null;
        for (SciItem it : sci.items()) {
            String ni = PdfWordIndex.norm(it.part());
            if (ni.isEmpty()) continue;
            if (ni.equals(np) || ni.startsWith(np) || np.startsWith(ni)) { best = it; break; }
        }
        return best;
    }

    // ───────────────────── IMPORT mapping ─────────────────────

    private List<ReconcileModel.Section> buildImport(EcusExportDto d, Map<String, PdfWordIndex> idx,
                                                     String folder, SciData sci, Map<String, OcrWordIndex> ocrIdx) {
        List<ReconcileModel.Section> secs = new ArrayList<>();

        secs.add(section("Thông tin chung", List.of(
                extract("ma_loai_hinh", "Mã loại hình", d.getMa_loai_hinh(),
                        "Lấy từ tên folder: " + folder),
                rule("ma_pt_vc", "Mã phương thức vận chuyển", "3", "Hàng không = 3"),
                fixed("co_quan_hq", "Cơ quan Hải quan", "47D3", "Cố định hệ thống"),
                fixed("bo_phan_xu_ly", "Mã bộ phận xử lý tờ khai", "00", "Cố định hệ thống"),
                manual("dai_ly_hq", "Mã đại lý hải quan"),
                rule("phan_loai_cnto", "Phân loại cá nhân/tổ chức", "4", "Tổ chức = 4"),
                fixed("ma_phan_loai_hh", "Mã phân loại hàng hóa", "F", "Cố định (F)"),
                rule("nguoi_nop_thue", "Người nộp thuế", "1", "Quy tắc mặc định"),
                manual("ma_thoi_han_nop", "Mã xác định thời hạn nộp thuế")
        )));

        // Đối tác: Tên (1 ô) + Địa chỉ (2 ô) ở dòng 1, Mã nước XK ở dòng 2.
        // Địa chỉ nhiều dòng → định vị từng phần rồi gộp bbox (aiAddr).
        ReconcileModel.Field diachiDoiTac = aiAddr("diachi_doi_tac", "Địa chỉ đối tác", joinAddr(d), idx, "SCI", "AWB");
        diachiDoiTac.setSpan(2);
        secs.add(section("Đối tác", List.of(
                ai("ten_doi_tac", "Tên đối tác", d.getNguoi_nk_ten(), idx, "SCI", "AWB"),
                diachiDoiTac,
                rule("ma_nuoc_xk", "Mã nước xuất khẩu", d.getNguoi_nk_ma_nuoc(), "Từ nước đối tác (AI)")
        )));

        secs.add(section("Vận chuyển", List.of(
                aiOcr("so_van_don", "Số vận đơn", d.getSo_van_don(), idx, ocrIdx, "SCI", "AWB"),
                aiSci("so_kien", "Số lượng kiện", num(d.getSo_kien()),
                        EcusSciParser.PACKAGES, sci, idx, "SCI", "NOTICE"),
                manual("ma_loai_kien", "Mã loại kiện"),
                aiOcr("tong_trong_luong", "Tổng trọng lượng hàng (Gross)", num(d.getTong_trong_luong_kg()), idx, ocrIdx, "AWB"),
                fixed("ma_dvt_tl", "Mã ĐVT trọng lượng", "KGM", "Cố định (kg)"),
                manual("so_container", "Số lượng container"),
                aiTop("ma_dd_luu_kho", "Mã địa điểm lưu kho", d.getDia_diem_luu_kho(), idx, "NOTICE", "AWB"),
                rule("ten_dd_luu_kho", "Tên địa điểm lưu kho", "", "Tra theo mã lưu kho (chưa cấu hình)"),
                fixed("ma_dd_dich_vc", "Mã địa điểm đích vận chuyển", "47D3RD3", "Cố định hệ thống"),
                ai("ma_dd_do_hang", "Mã địa điểm dỡ hàng", d.getDia_diem_do_hang(), idx, "NOTICE", "SCI"),
                rule("ten_dd_do_hang", "Tên địa điểm dỡ hàng", "", "Tra theo mã dỡ hàng (chưa cấu hình)"),
                aiOcr("ma_dd_xep_hang", "Mã địa điểm xếp hàng", d.getDia_diem_xep_hang(), idx, ocrIdx, "SCI", "AWB"),
                rule("ten_dd_xep_hang", "Tên địa điểm xếp hàng", "", "Tra theo mã xếp hàng (chưa cấu hình)"),
                aiOcr("phuong_tien_vc", "Tên phương tiện vận chuyển", d.getPhuong_tien_vc(), idx, ocrIdx, "NOTICE", "AWB"),
                ai("ngay_hang_den", "Ngày hàng đến", d.getNgay_hang_den(), idx, "NOTICE", "AWB")
        )));

        secs.add(section("Hóa đơn và thanh toán", List.of(
                aiSci("so_hoa_don", "Số hóa đơn", d.getSo_hoa_don(),
                        EcusSciParser.SO_HOA_DON, sci, idx, "SCI"),
                ai("ngay_hoa_don", "Ngày phát hành hóa đơn", d.getNgay_hoa_don(), idx, "SCI"),
                fixed("pt_thanh_toan", "Phương thức thanh toán", "TTR", "Mặc định hệ thống (TTR)"),
                aiSci("dieu_kien_gia", "Điều kiện giá hóa đơn", d.getDieu_kien_gia(),
                        EcusSciParser.INCO_TERMS, sci, idx, "SCI"),
                rule("ma_dong_tien_hd", "Mã đồng tiền hóa đơn", d.getMa_dong_tien_hd(), "Từ hóa đơn (AI)"),
                aiSci("tong_tri_gia_hd", "Tổng trị giá hóa đơn (Shipment Total)", num(d.getTong_tri_gia_hd()),
                        EcusSciParser.TONG_TRI_GIA_HD, sci, idx, "SCI"),
                rule("tri_gia_tinh_thue", "Trị giá tính thuế", num(d.getTri_gia_tinh_thue()), "Theo trị giá hóa đơn (AI)"),
                aiSci("ma_dong_tien_ttt", "Mã đồng tiền tính thuế", d.getMa_dong_tien_ttt(),
                        EcusSciParser.CURRENCY, sci, idx, "SCI"),
                aiSci("freight", "Phí vận chuyển (Freight)", num(d.getFreight()),
                        EcusSciParser.FREIGHT, sci, idx, "SCI")
        )));

        return secs;
    }

    // ───────────────────── EXPORT mapping (bản rút gọn, sẽ chi tiết hóa sau) ─────────────────────

    private List<ReconcileModel.Section> buildExport(EcusExportDto d, Map<String, PdfWordIndex> idx,
                                                     String folder, SciData sci, Map<String, OcrWordIndex> ocrIdx) {
        List<ReconcileModel.Section> secs = new ArrayList<>();
        // XK: ma_loai_hinh thường null trong DTO → parse từ tên folder (vd "...- E42").
        String mlh = nz(d.getMa_loai_hinh());
        if (mlh.isEmpty()) mlh = maLoaiHinhFromFolder(folder);
        secs.add(section("Thông tin chung", List.of(
                extract("ma_loai_hinh", "Mã loại hình", mlh, "Lấy từ tên folder: " + folder),
                fixed("co_quan_hq", "Cơ quan Hải quan", "47D3", "Cố định hệ thống")
        )));
        // Bản XK là SCAN → ưu tiên FUZZY-MATCH qua OCR (aiOcr): file CARRIER (trang vận chuyển)
        // + file MAIN (Commercial Invoice). text-layer nếu có vẫn được aiOcr dùng trước.
        // File 1 (CARRIER) → CHỈ lấy TÊN đơn vị vận chuyển.
        secs.add(section("Đơn vị vận chuyển", List.of(
                aiOcr("ten_dvvc", "Tên đơn vị vận chuyển", d.getCarrier(), idx, ocrIdx, "CARRIER", "MAIN")
        )));
        // File 2 (MAIN = Commercial Invoice) → mọi data còn lại.
        // Giá trị ngắn/mơ hồ ("1","USD","0.74","16.99",date) phải NEO theo NHÃN để highlight
        // đúng ô, không trúng "1 of 1" / "Unit Price (USD)" / "Product Total"...
        secs.add(section("Hóa đơn (Commercial Invoice)", List.of(
                // Số hóa đơn / số vận đơn: chuỗi dài distinctive → value-match đủ chính xác.
                aiOcr("so_hoa_don", "Số hóa đơn", d.getSo_hoa_don(), idx, ocrIdx, "MAIN"),
                // Ngày HĐ: chứng từ ghi ISO (2026-12-16), AI format dd/MM/yyyy → dùng valueVariants
                // (sinh sẵn biến thể ISO) + neo nhãn "Ship Date".
                aiOcrNear("ngay_hoa_don", "Ngày hóa đơn", d.getNgay_hoa_don(), ocrIdx,
                        List.of("SHIP DATE", "INVOICE DATE"), OcrWordIndex.RIGHT, "MAIN"),
                aiOcr("so_van_don", "Số vận đơn", d.getSo_van_don(), idx, ocrIdx, "MAIN", "CARRIER"),
                // Gross Weight: "1.64 Lb - 0.74 Kg" → neo nhãn, lấy số gần nhãn nhất.
                aiOcrNear("tong_trong_luong", "Tổng trọng lượng (Gross)", num(d.getTong_trong_luong_kg()), ocrIdx,
                        List.of("GROSS WEIGHT"), OcrWordIndex.NEAR, "MAIN"),
                // Số kiện: LUÔN lấy ở "Total Packages" / "BOX(ES)" — số nằm NGAY DƯỚI/cạnh nhãn.
                aiOcrNear("so_kien", "Số lượng kiện", num(d.getSo_kien()), ocrIdx,
                        List.of("TOTAL PACKAGES", "BOXES", "BOX"), OcrWordIndex.BELOW, "MAIN"),
                // Tổng trị giá: NEO "Shipment Total" (không trúng "Product Total" dù giá trị khác).
                aiOcrNear("tong_tri_gia_hd", "Tổng trị giá (Shipment Total)", num(d.getTong_tri_gia_hd()), ocrIdx,
                        List.of("SHIPMENT TOTAL"), OcrWordIndex.RIGHT, "MAIN"),
                // Mã đồng tiền: ô "Currency (USD)" cạnh Shipment Total → neo nhãn "Currency".
                aiOcrNear("ma_dong_tien_hd", "Mã đồng tiền", d.getMa_dong_tien_hd(), ocrIdx,
                        List.of("CURRENCY"), OcrWordIndex.NEAR, "MAIN"),
                // Freight: lấy đúng số CÙNG HÀNG nhãn Freight.
                aiOcrNear("freight", "Phí vận chuyển (Freight)", num(d.getFreight()), ocrIdx,
                        List.of("FREIGHT"), OcrWordIndex.RIGHT, "MAIN")
        )));
        return secs;
    }

    // ───────────────────────── Helpers field ─────────────────────────

    private ReconcileModel.Section section(String title, List<ReconcileModel.Field> fields) {
        return ReconcileModel.Section.builder().title(title).fields(new ArrayList<>(fields)).build();
    }

    private ReconcileModel.Field fixed(String key, String label, String value, String note) {
        return ReconcileModel.Field.builder().key(key).label(label).value(nz(value))
                .source("fixed").note(note).score(100).build();
    }
    private ReconcileModel.Field rule(String key, String label, String value, String note) {
        return ReconcileModel.Field.builder().key(key).label(label).value(nz(value))
                .source("rule").note(note).score(nz(value).isEmpty() ? 0 : 100).build();
    }
    private ReconcileModel.Field extract(String key, String label, String value, String note) {
        return ReconcileModel.Field.builder().key(key).label(label).value(nz(value))
                .source("extract").note(note).score(100).build();
    }
    private ReconcileModel.Field manual(String key, String label) {
        return ReconcileModel.Field.builder().key(key).label(label).value("")
                .source("manual").note("Cần nhập").score(null).build();
    }
    private ReconcileModel.Field history(String key, String label, String value, String note, List<String> alts) {
        return ReconcileModel.Field.builder().key(key).label(label).value(nz(value))
                .source("history").note(note).score(nz(value).isEmpty() ? 0 : 95)
                .alts(alts).build();
    }

    /** Field AI: định vị value (thử vài biến thể) trong các doc → doc/page/bbox + score. */
    private ReconcileModel.Field ai(String key, String label, String value,
                                    Map<String, PdfWordIndex> idx, String... docPriority) {
        String v = nz(value);
        ReconcileModel.Field.FieldBuilder b = ReconcileModel.Field.builder()
                .key(key).label(label).value(v).source("ai");
        if (v.isEmpty()) {
            return b.note("AI không trích được").score(0).build();
        }
        List<String> variants = valueVariants(v);
        for (String docId : docPriority) {
            PdfWordIndex wi = idx.get(docId);
            if (wi == null || !wi.hasText()) continue;
            for (String cand : variants) {
                PdfWordIndex.Hit hit = wi.locate(cand);
                if (hit != null) {
                    return b.doc(docId).page(hit.page()).bbox(hit.bbox()).score(hit.score())
                            .note("Trích từ " + docLabel(docId)).build();
                }
            }
        }
        // Không định vị được (scan AWB không có text-layer, hoặc giá trị AI biến đổi).
        return b.score(50).note("AI điền — chưa định vị được trong chứng từ (cần kiểm)").build();
    }

    /** Field địa chỉ NHIỀU DÒNG: định vị từng phần rồi gộp bbox (tránh full-join không khớp). */
    private ReconcileModel.Field aiAddr(String key, String label, String value,
                                        Map<String, PdfWordIndex> idx, String... docPriority) {
        String v = nz(value);
        ReconcileModel.Field.FieldBuilder b = ReconcileModel.Field.builder()
                .key(key).label(label).value(v).source("ai");
        if (v.isEmpty()) return b.note("AI không trích được").score(0).build();
        List<String> parts = addrParts(v);
        for (String docId : docPriority) {
            PdfWordIndex wi = idx.get(docId);
            if (wi == null || !wi.hasText()) continue;
            PdfWordIndex.Hit hit = wi.locateMulti(parts);
            if (hit != null) {
                return b.doc(docId).page(hit.page()).bbox(hit.bbox()).score(hit.score())
                        .note("Trích từ " + docLabel(docId)).build();
            }
        }
        return b.score(50).note("AI điền — chưa định vị được trong chứng từ (cần kiểm)").build();
    }

    /** Field AI nhưng ưu tiên occurrence TRÊN CÙNG (vd Mã lưu kho: bảng VNACCS, không phải ghi chú). */
    private ReconcileModel.Field aiTop(String key, String label, String value,
                                       Map<String, PdfWordIndex> idx, String... docPriority) {
        String v = nz(value);
        ReconcileModel.Field.FieldBuilder b = ReconcileModel.Field.builder()
                .key(key).label(label).value(v).source("ai");
        if (v.isEmpty()) return b.note("AI không trích được").score(0).build();
        for (String docId : docPriority) {
            PdfWordIndex wi = idx.get(docId);
            if (wi == null || !wi.hasText()) continue;
            PdfWordIndex.Hit hit = wi.locateTopmost(v);
            if (hit != null) {
                return b.doc(docId).page(hit.page()).bbox(hit.bbox()).score(hit.score())
                        .note("Trích từ " + docLabel(docId)).build();
            }
        }
        return b.score(50).note("AI điền — chưa định vị được trong chứng từ (cần kiểm)").build();
    }

    /** Tách địa chỉ thành các phần để định vị (xuống dòng, '/', ','). */
    private List<String> addrParts(String v) {
        List<String> out = new ArrayList<>();
        for (String s : v.split("[\\n/,]")) {
            String t = s.trim();
            if (t.length() >= 2) out.add(t);
        }
        return out;
    }

    /** Sinh biến thể giá trị để tăng khả năng khớp (vd ngày có/không zero đầu). */
    private List<String> valueVariants(String v) {
        List<String> out = new ArrayList<>();
        out.add(v);
        // Ngày dd/MM/yyyy → d/M/yyyy (bỏ zero đầu). Và đảo dd/MM ↔ MM/dd.
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(\\d{1,2})[/\\-.](\\d{1,2})[/\\-.](\\d{2,4})$").matcher(v.trim());
        if (m.matches()) {
            int d = Integer.parseInt(m.group(1));
            int mo = Integer.parseInt(m.group(2));
            String y = m.group(3);
            out.add(d + "/" + mo + "/" + y);          // bỏ zero đầu
            out.add(mo + "/" + d + "/" + y);          // đảo ngày/tháng
            out.add(String.format("%02d/%02d/%s", d, mo, y));
            if (y.length() == 4) {                    // ISO yyyy-MM-dd / yyyy/MM/dd (vd Ship Date trên SCI)
                out.add(String.format("%s-%02d-%02d", y, mo, d));
                out.add(String.format("%s/%02d/%02d", y, mo, d));
                out.add(y + "-" + mo + "-" + d);
            }
        }
        return out;
    }

    // ───────────────────────── Helpers doc / value ─────────────────────────

    private Map<String, Path> resolveDocPaths(EcusInvoiceEntity inv, boolean isImport) {
        Map<String, Path> m = new LinkedHashMap<>();
        if (inv.getPdfStoredPath() != null && !inv.getPdfStoredPath().isBlank()) {
            m.put(isImport ? "SCI" : "MAIN", Path.of(inv.getPdfStoredPath()));
        }
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                JsonNode arr = om.readTree(inv.getExtraFilesJson());
                if (arr.isArray()) {
                    for (JsonNode ef : arr) {
                        String role = ef.path("role").asText("");
                        String path = ef.path("path").asText("");
                        if (path.isBlank()) continue;
                        if ("AWB".equalsIgnoreCase(role)) m.put("AWB", Path.of(path));
                        else if ("NOTICE".equalsIgnoreCase(role)) m.put("NOTICE", Path.of(path));
                    }
                }
            } catch (Exception ex) {
                log.warn("Parse extraFilesJson fail inv={}: {}", inv.getInvoiceNo(), ex.getMessage());
            }
        }
        return m;
    }

    private String docLabel(String id) {
        return switch (id) {
            case "SCI" -> "SCI (Hóa đơn)";
            case "AWB" -> "AWB (Vận đơn)";
            case "NOTICE" -> "Thông báo hàng đến";
            case "CARRIER" -> "Đơn vị vận chuyển (trang 1)";
            case "MAIN" -> "Hóa đơn (Commercial Invoice)";
            default -> id;
        };
    }

    private String joinAddr(EcusExportDto d) {
        StringBuilder sb = new StringBuilder();
        for (String s : new String[]{d.getNguoi_nk_diachi_1(), d.getNguoi_nk_diachi_2(),
                d.getNguoi_nk_diachi_3(), d.getNguoi_nk_diachi_4()}) {
            if (s != null && !s.isBlank()) { if (sb.length() > 0) sb.append('\n'); sb.append(s.trim()); }
        }
        return sb.toString();
    }

    /** Parse mã loại hình (vd E42/E11/B11/G21) từ tên folder — lấy token [A-Z]\d{2} cuối cùng. */
    private String maLoaiHinhFromFolder(String folder) {
        if (folder == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([A-Z]\\d{2})").matcher(folder.toUpperCase());
        String last = "";
        while (m.find()) last = m.group(1);
        return last;
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }
    private static String num(Integer n) { return n == null ? "" : String.valueOf(n); }
    private static String num(Double n) {
        if (n == null) return "";
        if (n == Math.rint(n) && !Double.isInfinite(n)) return String.valueOf(n.longValue());
        return String.valueOf(n);
    }
}