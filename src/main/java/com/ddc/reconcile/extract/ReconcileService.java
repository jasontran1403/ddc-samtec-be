package com.ddc.reconcile.extract;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import com.ddc.reconcile.extract.entity.ExtractedFieldEntity;
import com.ddc.reconcile.extract.entity.ReconcileResultEntity;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.extract.repo.ExtractedFieldRepository;
import com.ddc.reconcile.extract.repo.ReconcileResultRepository;
import com.ddc.reconcile.masterdata.MasterDataEntity;
import com.ddc.reconcile.masterdata.MasterDataRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.BiPredicate;

import static com.ddc.reconcile.extract.FieldCatalog.*;

/**
 * Doi chieu to khai voi invoice / AWB / thong bao hang den CUNG LO, theo bo quy tac nghiep vu.
 * 7 field header quyet dinh mau dong. 3 field theo dong chi kiem khi 7 header deu dung.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReconcileService {

    private final ExtractedDocumentRepository docRepo;
    private final ExtractedFieldRepository fieldRepo;
    private final ReconcileResultRepository resultRepo;
    private final MasterDataRepository masterRepo;

    private static final BigDecimal WEIGHT_TOL = new BigDecimal("0.1");
    private static final BigDecimal MONEY_TOL = new BigDecimal("0.01");

    private record Src(String docType, String fileName, String value) {}
    private record InvLine(Map<String, String> vals, String fileName) {}

    @Transactional
    public void reconcile(Long folderId) {
        resultRepo.deleteByFolderId(folderId);

        List<ExtractedDocumentEntity> docs = docRepo.findByFolderId(folderId);
        List<ExtractedDocumentEntity> decls = docs.stream()
                .filter(d -> d.getDocType() == DocType.DECLARATION).toList();
        if (decls.isEmpty()) return;

        // Gom nguon DUNG CHUNG (invoice/awb/thong bao) 1 lan - dung cho moi to khai trong lo
        Map<DocType, Map<String, Src>> byType = new EnumMap<>(DocType.class);
        List<InvLine> invLines = new ArrayList<>();
        // Pool gia tri theo field (item.so_luong / item.tri_gia) tren invoice -> khop du phong khi ghep dong that bai
        Map<String, List<Src>> invPool = new HashMap<>();
        // Uu tien hoa don SCI cua Samtec (<so>_SCI.pdf): neu lo co SCI thi BO cac invoice ban scan khac
        // (vd 001...INV.SWA.HIZ...pdf) khoi viec lay field/dong hang -> doc tu ban sach, chinh xac hon.
        boolean hasSci = docs.stream().anyMatch(d -> d.getDocType() == DocType.INVOICE && isSci(d.getFileName()));
        for (ExtractedDocumentEntity d : docs) {
            if (d.getDocType() == DocType.DECLARATION) continue;
            if (hasSci && d.getDocType() == DocType.INVOICE && !isSci(d.getFileName())) continue; // bo invoice scan khi co SCI
            List<ExtractedFieldEntity> fs = fieldRepo.findByDocumentId(d.getId());
            Map<String, Src> hm = byType.computeIfAbsent(d.getDocType(), k -> new HashMap<>());
            for (ExtractedFieldEntity f : fs)
                if (f.getLineIndex() == null)
                    hm.putIfAbsent(f.getFieldKey(), new Src(name(d.getDocType()), d.getFileName(), f.getValue()));
            // Dong hang invoice: lay tu INVOICE/INVOICE_AWB, HOAC bat ky file co cot "tri gia" (dau hieu invoice)
            // -> tranh truong hop invoice bi phan loai nham van doi chieu duoc dong hang.
            boolean invoiceLike = d.getDocType() == DocType.INVOICE || d.getDocType() == DocType.INVOICE_AWB
                    || fs.stream().anyMatch(f -> f.getLineIndex() != null && ITEM_VALUE.equals(f.getFieldKey())
                    && f.getValue() != null && !f.getValue().isBlank());
            if (invoiceLike) {
                for (Map<String, String> ln : lineMap(fs).values()) invLines.add(new InvLine(ln, d.getFileName()));
                // Gom so luong + tri gia cac DONG invoice (theo tung field) lam pool khop du phong
                for (ExtractedFieldEntity f : fs)
                    if (f.getLineIndex() != null
                            && (ITEM_QTY.equals(f.getFieldKey()) || ITEM_VALUE.equals(f.getFieldKey())
                            || ITEM_XUATXU.equals(f.getFieldKey()))
                            && f.getValue() != null && !f.getValue().isBlank())
                        invPool.computeIfAbsent(f.getFieldKey(), k -> new ArrayList<>())
                                .add(new Src(name(d.getDocType()), d.getFileName(), f.getValue()));
            }
        }

        Map<String, MasterDataEntity> master = loadMaster(decls.get(0).getOwnerId(), decls.get(0).getFlow());

        // TONG tri gia hoa don: co the CHIA cho nhieu to khai -> tinh TONG cac to khai trong lo.
        // Truong hop 1: moi to khai = tong hoa don (deu = A). Truong hop 2: cong 2-3 to khai moi = Shipment Total.
        BigDecimal declTotalSum = null;
        {
            BigDecimal sum = BigDecimal.ZERO; boolean any = false;
            for (ExtractedDocumentEntity decl : decls) {
                String v = headerMap(fieldRepo.findByDocumentId(decl.getId())).get(TONG_TRI_GIA_HD);
                BigDecimal n = Normalizer.vnNumber(v);
                if (n != null) { sum = sum.add(n); any = true; }
            }
            if (any) declTotalSum = sum;
        }

        // Ten file AWB -> fallback so van don (vd "1156856293_AWB_...pdf" bat dau bang chinh so waybill),
        // du phong khi AI doc sai barcode tren ban scan DHL.
        List<String> awbNames = docs.stream()
                .filter(d -> d.getDocType() == DocType.AWB || d.getDocType() == DocType.INVOICE_AWB)
                .map(ExtractedDocumentEntity::getFileName).filter(java.util.Objects::nonNull).toList();

        // 1 lo co the co NHIEU to khai (moi to khai toi da 10 mat hang) -> doi chieu TUNG to khai
        List<ReconcileResultEntity> out = new ArrayList<>();
        for (ExtractedDocumentEntity decl : decls) {
            List<ExtractedFieldEntity> declFields = fieldRepo.findByDocumentId(decl.getId());
            Map<String, String> dh = headerMap(declFields);
            Map<Integer, Map<String, String>> dLines = lineMap(declFields);
            List<ReconcileResultEntity> one = new ArrayList<>();
            computeFor(folderId, dh, dLines, byType, invLines, invPool, master, awbNames, declTotalSum, one);
            for (ReconcileResultEntity r : one) r.setDeclFile(decl.getRelativePath());
            out.addAll(one);
        }

        resultRepo.saveAll(out);
        log.info("Reconcile folder {}: {} to khai, {} field", folderId, decls.size(), out.size());
    }

    /** Doi chieu 1 to khai voi nguon dung chung cua lo. anyMatch=true: khop bat ky nguon. */
    private void computeFor(Long folderId, Map<String, String> dh, Map<Integer, Map<String, String>> dLines,
                            Map<DocType, Map<String, Src>> byType, List<InvLine> invLines,
                            Map<String, List<Src>> invPool,
                            Map<String, MasterDataEntity> master, List<String> awbNames,
                            BigDecimal declTotalSum, List<ReconcileResultEntity> out) {
        // So van don: CHI lay tren AWB (khong lay tren invoice / thong bao hang den).
        // Nguon = gia tri AI tren AWB + fallback so dau TEN FILE AWB (chac an cho ban scan DHL).
        List<Src> svd = new ArrayList<>(srcList(byType, SO_VAN_DON, DocType.AWB, DocType.INVOICE_AWB));
        for (String fn : awbNames) {
            String d = Normalizer.digits(fn.split("[_.]", 2)[0]); // so dau ten file (truoc "_" hoac ".")
            if (d.length() >= 8) svd.add(new Src("AWB", fn, d));
        }
        out.add(header(folderId, SO_VAN_DON, dh.get(SO_VAN_DON), svd, (a, b) -> eqDigits(a, b), true));
        out.add(header(folderId, DIEM_LUU_KHO, dh.get(DIEM_LUU_KHO),
                srcList(byType, DIEM_LUU_KHO, DocType.ARRIVAL_NOTICE),
                (a, b) -> Normalizer.code(a).equals(Normalizer.code(b)) && !Normalizer.code(a).isEmpty(), true));
        transport(folderId, dh, byType, out);
        out.add(header(folderId, SO_KIEN, dh.get(SO_KIEN),
                srcList(byType, SO_KIEN, DocType.ARRIVAL_NOTICE, DocType.INVOICE, DocType.INVOICE_AWB),
                ReconcileService::eqInt, true));
        out.add(header(folderId, TONG_TRONG_LUONG, dh.get(TONG_TRONG_LUONG),
                srcList(byType, TONG_TRONG_LUONG, DocType.AWB, DocType.INVOICE_AWB, DocType.ARRIVAL_NOTICE, DocType.INVOICE),
                (a, b) -> eqNum(a, b, WEIGHT_TOL), true));
        out.add(header(folderId, SO_HOA_DON, dh.get(SO_HOA_DON),
                srcList(byType, SO_HOA_DON, DocType.INVOICE, DocType.INVOICE_AWB),
                (a, b) -> Normalizer.invoiceNo(a).equals(Normalizer.invoiceNo(b)) && !Normalizer.invoiceNo(a).isEmpty(), true));
        out.add(totalValue(folderId, dh.get(TONG_TRI_GIA_HD),
                srcList(byType, TONG_TRI_GIA_HD, DocType.INVOICE, DocType.INVOICE_AWB), declTotalSum));
        // Inco Terms (DAP / DELIVERED AT PLACE)
        out.add(header(folderId, INCO_TERMS, dh.get(INCO_TERMS),
                srcList(byType, INCO_TERMS, DocType.INVOICE, DocType.INVOICE_AWB),
                (a, b) -> Normalizer.incoterm(a).equals(Normalizer.incoterm(b)) && !Normalizer.incoterm(a).isEmpty(), true));
        // Xuat xu so THEO DONG (xem vong lap duoi). Khong con so o header (invoice co nhieu COO: US/CN...).

        for (Map.Entry<Integer, Map<String, String>> e : dLines.entrySet()) {
            int li = e.getKey();
            Map<String, String> dl = e.getValue();
            InvLine inv = findInvLine(invLines, dl);
            // Ghep dong that bai (part doc loi / invoice khong trich duoc dong) -> van khop neu
            // gia tri co tren invoice (giong cach hover tim thay). Chi nang len MATCH, khong che sai that.
            out.add(linePooled(folderId, ITEM_QTY, li, dl.get(ITEM_QTY), inv, invPool, ReconcileService::eqInt));
            out.add(linePooled(folderId, ITEM_VALUE, li, dl.get(ITEM_VALUE), inv, invPool, (a, b) -> eqNum(a, b, MONEY_TOL)));
            // Xuat xu theo dong: LUON tao ket qua de highlight (user hover biet dung/sai/thieu).
            // Invoice khong co COO -> MISSING (vang), khong phai MISMATCH (do).
            out.add(lineCountry(folderId, ITEM_XUATXU, li, dl.get(ITEM_XUATXU), inv, invPool));
            String partKey = Normalizer.partNo(dl.getOrDefault(ITEM_PART, ""));
            MasterDataEntity md = partKey.isEmpty() ? null : master.get(partKey);
            out.add(masterLine(folderId, ITEM_HS, li, dl.get(ITEM_HS), md == null ? null : md.getHsCode(), ReconcileService::eqDigits));
            String expectDesc = md == null ? null : dl.getOrDefault(ITEM_PART, "").trim() + "#&" + md.getDeclareToCustoms();
            out.add(masterLine(folderId, ITEM_DESC, li, dl.get(ITEM_DESC), expectDesc, ReconcileService::eqText));
        }
    }

    /* ---------------- header rule ---------------- */
    private ReconcileResultEntity header(Long folderId, String key, String declVal,
                                         List<Src> sources, BiPredicate<String, String> eq) {
        return header(folderId, key, declVal, sources, eq, false);
    }

    /** anyMatch=false: moi nguon deu phai khop. anyMatch=true: chi can 1 nguon khop la dung. */
    private ReconcileResultEntity header(Long folderId, String key, String declVal,
                                         List<Src> sources, BiPredicate<String, String> eq, boolean anyMatch) {
        String status;
        Src picked = null;
        if (declVal == null || declVal.isBlank() || sources.isEmpty()) {
            status = "MISSING";
        } else if (anyMatch) {
            Src good = null;
            for (Src s : sources) if (eq.test(tr(declVal), tr(s.value()))) { good = s; break; }
            if (good != null) { status = "MATCH"; picked = good; }
            else { status = "MISMATCH"; picked = sources.get(0); }
        } else {
            Src bad = null;
            for (Src s : sources) if (!eq.test(tr(declVal), tr(s.value()))) { bad = s; break; }
            if (bad == null) { status = "MATCH"; picked = sources.get(0); }
            else { status = "MISMATCH"; picked = bad; }
        }
        return build(folderId, key, null, status, declVal, picked);
    }

    /* ---------------- field 3: phuong tien (tinh mau) + ngay hang den (rieng) ---------------- */
    private void transport(Long folderId, Map<String, String> dh,
                           Map<DocType, Map<String, Src>> byType, List<ReconcileResultEntity> out) {
        String declFlight = dh.get(PHUONG_TIEN);
        String declDate = dh.get(NGAY_HANG_DEN);
        Src arrFlight = get(byType, DocType.ARRIVAL_NOTICE, PHUONG_TIEN);
        Src arrDate = get(byType, DocType.ARRIVAL_NOTICE, NGAY_HANG_DEN);

        // 3a. phuong_tien = so hieu bay VA ngay (tinh mau). tokhaiValue = chuoi so hieu bay (de highlight dung o).
        String st;
        Src picked = null;
        if (declFlight == null || declFlight.isBlank() || (arrFlight == null && arrDate == null)) {
            st = "MISSING";
        } else {
            boolean flightOk = arrFlight != null
                    && Normalizer.flightCode(declFlight).equals(Normalizer.flightCode(arrFlight.value()))
                    && !Normalizer.flightCode(declFlight).isEmpty();
            boolean dateOk = arrDate == null || (declDate != null && eqDate(declDate, arrDate.value()));
            if (flightOk && dateOk) { st = "MATCH"; picked = arrFlight; }
            else { st = "MISMATCH"; picked = !flightOk ? arrFlight : arrDate; }
        }
        out.add(build(folderId, PHUONG_TIEN, null, st, declFlight, picked));

        // 3b. ngay_hang_den (highlight rieng, KHONG tinh mau vi khong thuoc HEADER7)
        if (declDate != null && !declDate.isBlank()) {
            String stD;
            Src pD = null;
            if (arrDate == null) stD = "MISSING";
            else if (eqDate(declDate, arrDate.value())) { stD = "MATCH"; pD = arrDate; }
            else { stD = "MISMATCH"; pD = arrDate; }
            out.add(build(folderId, NGAY_HANG_DEN, null, stD, declDate, pD));
        }
    }

    /* ---------------- line rule ---------------- */
    private ReconcileResultEntity line(Long folderId, String key, int li, String declVal,
                                       InvLine inv, BiPredicate<String, String> eq) {
        String status;
        Src picked = null;
        String srcVal = inv == null ? null : inv.vals().get(key);
        if (declVal == null || declVal.isBlank() || inv == null || srcVal == null || srcVal.isBlank()) {
            status = "MISSING";
        } else if (eq.test(tr(declVal), tr(srcVal))) {
            status = "MATCH"; picked = new Src("INVOICE", inv.fileName(), srcVal);
        } else {
            status = "MISMATCH"; picked = new Src("INVOICE", inv.fileName(), srcVal);
        }
        return build(folderId, key, li, status, declVal, picked);
    }

    /**
     * Nhu line() nhung neu khong khop qua ghep dong, thu khop voi POOL moi gia tri so luong/tri gia
     * cua invoice (du phong khi ghep dong that bai do part doc loi / invoice khong trich duoc dong).
     */
    private ReconcileResultEntity linePooled(Long folderId, String key, int li, String declVal,
                                             InvLine inv, Map<String, List<Src>> invPool, BiPredicate<String, String> eq) {
        ReconcileResultEntity r = line(folderId, key, li, declVal, inv, eq);
        if ("MATCH".equals(r.getStatus())) return r;
        if (declVal == null || declVal.isBlank()) return r;
        for (Src s : invPool.getOrDefault(key, List.of()))
            if (s.value() != null && eq.test(tr(declVal), tr(s.value())))
                return build(folderId, key, li, "MATCH", declVal, s);
        return r;
    }

    /**
     * Doi chieu XUAT XU theo dong: ma nuoc to khai khop neu XUAT HIEN tren invoice (bat ky dong nao).
     * Khop "long" de tranh loi ghep dong lam bao sai (vd to khai dong 1 = US, invoice co dong US -> dung).
     */
    private ReconcileResultEntity lineCountry(Long folderId, String key, int li, String declVal,
                                              InvLine inv, Map<String, List<Src>> invPool) {
        String dc = Normalizer.country(declVal);
        if (declVal == null || declVal.isBlank() || dc.isEmpty())
            return build(folderId, key, li, "MISSING", declVal, null);
        String srcVal = inv == null ? null : inv.vals().get(key);
        List<Src> pool = invPool.getOrDefault(key, List.of());
        boolean hasAnyCoo = (srcVal != null && !srcVal.isBlank()) || !pool.isEmpty();
        // Invoice KHONG co xuat xu de so -> MISSING (vang), khong bao SAI (do).
        if (!hasAnyCoo) return build(folderId, key, li, "MISSING", declVal, null);
        if (srcVal != null && !srcVal.isBlank() && dc.equals(Normalizer.country(srcVal)))
            return build(folderId, key, li, "MATCH", declVal, new Src("INVOICE", inv.fileName(), srcVal));
        // Khop voi bat ky COO nao tren invoice
        for (Src s : pool)
            if (dc.equals(Normalizer.country(s.value())))
                return build(folderId, key, li, "MATCH", declVal, s);
        Src picked = (srcVal != null && !srcVal.isBlank()) ? new Src("INVOICE", inv.fileName(), srcVal)
                : (pool.isEmpty() ? null : pool.get(0));
        return build(folderId, key, li, "MISMATCH", declVal, picked);
    }

    /**
     * TONG tri gia hoa don: khop neu (1) TUNG to khai = tong hoa don, HOAC
     * (2) TONG cac to khai trong lo = tong hoa don (chia cho nhieu to khai).
     */
    private ReconcileResultEntity totalValue(Long folderId, String declVal, List<Src> sources, BigDecimal declTotalSum) {
        if (declVal == null || declVal.isBlank() || sources.isEmpty())
            return build(folderId, TONG_TRI_GIA_HD, null, "MISSING", declVal,
                    sources.isEmpty() ? null : sources.get(0));
        // 1) tung to khai = tong hoa don
        for (Src s : sources)
            if (eqNum(tr(declVal), tr(s.value()), MONEY_TOL))
                return build(folderId, TONG_TRI_GIA_HD, null, "MATCH", declVal, s);
        // 2) tong cac to khai = tong hoa don
        if (declTotalSum != null)
            for (Src s : sources) {
                BigDecimal inv = Normalizer.intlNumber(s.value());
                if (inv != null && declTotalSum.subtract(inv).abs().compareTo(MONEY_TOL) <= 0) {
                    ReconcileResultEntity r = build(folderId, TONG_TRI_GIA_HD, null, "MATCH", declVal, s);
                    r.setNote("Khớp theo TỔNG trị giá các tờ khai trong lô = " + s.value()
                            + " (tờ khai này: " + declVal + ")");
                    return r;
                }
            }
        return build(folderId, TONG_TRI_GIA_HD, null, "MISMATCH", declVal, sources.get(0));
    }

    /** Doi chieu 1 field voi gia tri tra tu MASTER DATA (HS code / mo ta). */
    private ReconcileResultEntity masterLine(Long folderId, String key, int li, String declVal,
                                             String srcVal, BiPredicate<String, String> eq) {
        String status;
        Src picked = null;
        if (declVal == null || declVal.isBlank() || srcVal == null || srcVal.isBlank()) {
            status = "MISSING";
            if (srcVal != null && !srcVal.isBlank()) picked = new Src("MASTER_DATA", null, srcVal);
        } else if (eq.test(tr(declVal), tr(srcVal))) {
            status = "MATCH"; picked = new Src("MASTER_DATA", null, srcVal);
        } else {
            status = "MISMATCH"; picked = new Src("MASTER_DATA", null, srcVal);
        }
        return build(folderId, key, li, status, declVal, picked);
    }

    /** Master data theo LUONG (nhap/xuat la 2 kho rieng). flow null -> lay het cua user (du phong du lieu cu). */
    private Map<String, MasterDataEntity> loadMaster(Long ownerId, com.ddc.reconcile.common.enums.FlowType flow) {
        Map<String, MasterDataEntity> m = new HashMap<>();
        if (ownerId == null) return m;
        List<MasterDataEntity> rows = flow != null
                ? masterRepo.findByOwnerIdAndFlow(ownerId, flow.name())
                : masterRepo.findByOwnerId(ownerId);
        for (MasterDataEntity e : rows) m.putIfAbsent(e.getPartKey(), e);
        return m;
    }

    private InvLine findInvLine(List<InvLine> invLines, Map<String, String> dl) {
        String part = Normalizer.partNo(dl.getOrDefault(ITEM_PART, ""));
        String hs = Normalizer.digits(dl.getOrDefault(ITEM_HS, ""));

        // Gom tat ca dong invoice cung part (1 part co the xuat hien nhieu dong -> nhieu PO)
        List<InvLine> cands = new ArrayList<>();
        if (!part.isEmpty())
            for (InvLine l : invLines)
                if (part.equals(Normalizer.partNo(l.vals().getOrDefault(ITEM_PART, "")))) cands.add(l);
        // Khong khop part -> thu theo ma HS
        if (cands.isEmpty() && !hs.isEmpty())
            for (InvLine l : invLines)
                if (hs.equals(Normalizer.digits(l.vals().getOrDefault(ITEM_HS, "")))) cands.add(l);

        // Khong match part/HS -> thu khop theo SO LUONG + TRI GIA (part doc loi nhung so khop)
        if (cands.isEmpty()) {
            String dq0 = dl.get(ITEM_QTY), dv0 = dl.get(ITEM_VALUE);
            if (dq0 != null && dv0 != null) {
                List<InvLine> byVal = new ArrayList<>();
                for (InvLine l : invLines)
                    if (eqInt(dq0, l.vals().getOrDefault(ITEM_QTY, ""))
                            && eqNum(dv0, l.vals().getOrDefault(ITEM_VALUE, ""), MONEY_TOL)) byVal.add(l);
                if (byVal.size() == 1) return byVal.get(0);
            }
            return invLines.size() == 1 ? invLines.get(0) : null;
        }
        if (cands.size() == 1) return cands.get(0);

        // Nhieu dong cung part -> chon dong khop so luong (uu tien) + tri gia voi to khai
        String dq = dl.get(ITEM_QTY), dv = dl.get(ITEM_VALUE);
        InvLine best = null;
        int bestScore = -1;
        for (InvLine l : cands) {
            int score = 0;
            if (dq != null && eqInt(dq, l.vals().getOrDefault(ITEM_QTY, ""))) score += 2;
            if (dv != null && eqNum(dv, l.vals().getOrDefault(ITEM_VALUE, ""), MONEY_TOL)) score += 1;
            if (score > bestScore) { bestScore = score; best = l; }
        }
        return best != null ? best : cands.get(0);
    }

    /* ---------------- helpers ---------------- */
    private ReconcileResultEntity build(Long folderId, String key, Integer li, String status, String declVal, Src picked) {
        return ReconcileResultEntity.builder()
                .folderId(folderId).fieldKey(key).lineIndex(li)
                .status(status)
                .tokhaiValue(declVal)
                .sourceDocType(picked == null ? null : picked.docType())
                .sourceValue(picked == null ? null : picked.value())
                .sourceFileName(picked == null ? null : picked.fileName())
                .build();
    }

    private static Map<String, String> headerMap(List<ExtractedFieldEntity> fields) {
        Map<String, String> m = new HashMap<>();
        for (ExtractedFieldEntity f : fields)
            if (f.getLineIndex() == null) m.putIfAbsent(f.getFieldKey(), f.getValue());
        return m;
    }

    private static Map<Integer, Map<String, String>> lineMap(List<ExtractedFieldEntity> fields) {
        Map<Integer, Map<String, String>> m = new TreeMap<>();
        for (ExtractedFieldEntity f : fields) {
            if (f.getLineIndex() == null) continue;
            m.computeIfAbsent(f.getLineIndex(), k -> new HashMap<>()).putIfAbsent(f.getFieldKey(), f.getValue());
        }
        return m;
    }

    private List<Src> srcList(Map<DocType, Map<String, Src>> byType, String key, DocType... types) {
        List<Src> r = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (DocType t : types) {
            Src s = get(byType, t, key);
            if (s != null && s.value() != null && !s.value().isBlank() && seen.add(t.name())) r.add(s);
        }
        return r;
    }

    private Src get(Map<DocType, Map<String, Src>> byType, DocType t, String key) {
        Map<String, Src> m = byType.get(t);
        return m == null ? null : m.get(key);
    }

    private static String name(DocType t) { return t == null ? "" : t.name(); }

    /** Hoa don SCI cua Samtec: ten dang "<so>_SCI.pdf" (ban sach, uu tien hon invoice scan). */
    private static boolean isSci(String fileName) {
        return fileName != null && fileName.toLowerCase().contains("_sci");
    }

    private static boolean eqDigits(String a, String b) {
        String x = Normalizer.digits(a);
        return !x.isEmpty() && x.equals(Normalizer.digits(b));
    }

    // a = gia tri TO KHAI (chuan VN), b = gia tri NGUON invoice/awb/tb (chuan quoc te).
    // Quy ve cung 1 so hoc theo dung chuan tung ben roi so sanh (tranh doan sai dinh dang).
    private static boolean eqInt(String a, String b) {
        BigDecimal da = Normalizer.vnNumber(a), db = Normalizer.intlNumber(b);
        return da != null && db != null && da.compareTo(db) == 0;
    }

    private static boolean eqNum(String a, String b, BigDecimal tol) {
        BigDecimal da = Normalizer.vnNumber(a), db = Normalizer.intlNumber(b);
        return da != null && db != null && da.subtract(db).abs().compareTo(tol) <= 0;
    }

    /** Trim khoang trang dau/cuoi truoc khi so sanh (gia tri luu/hien thi van giu nguyen). */
    private static String tr(String s) { return s == null ? null : s.trim(); }

    private static boolean eqText(String a, String b) {
        String x = Normalizer.norm(a), y = Normalizer.norm(b);
        return !x.isEmpty() && x.equals(y);
    }

    private static boolean eqDate(String a, String b) {
        String x = Normalizer.dateKey(a);
        return !x.isEmpty() && x.equals(Normalizer.dateKey(b));
    }

    @Transactional(readOnly = true)
    public List<ReconcileResultEntity> results(Long folderId) {
        return resultRepo.findByFolderId(folderId);
    }

    /** Toa do O (cellRef) cac field cua TO KHAI -> highlight theo O tren SheetPreview (ben trai). */
    @Transactional(readOnly = true)
    public List<DeclFieldDto> declFields(Long folderId) {
        List<DeclFieldDto> out = new ArrayList<>();
        for (ExtractedDocumentEntity d : docRepo.findByFolderId(folderId)) {
            if (d.getDocType() != DocType.DECLARATION) continue;
            for (ExtractedFieldEntity f : fieldRepo.findByDocumentId(d.getId()))
                out.add(new DeclFieldDto(d.getRelativePath(), f.getFieldKey(), f.getLineIndex(), f.getValue(), f.getCellRef()));
        }
        return out;
    }

    /** Toa do cac field da trich tu file nguon (de highlight nguoc, ke ca PDF scan). */
    @Transactional(readOnly = true)
    public List<SourceFieldDto> sourceFields(Long folderId) {
        List<SourceFieldDto> out = new ArrayList<>();
        for (ExtractedDocumentEntity d : docRepo.findByFolderId(folderId)) {
            if (d.getDocType() == DocType.DECLARATION) continue; // ben trai, bo qua
            for (ExtractedFieldEntity f : fieldRepo.findByDocumentId(d.getId())) {
                out.add(new SourceFieldDto(d.getFileName(), name(d.getDocType()), f.getFieldKey(),
                        f.getLineIndex(), f.getValue(), f.getPage(),
                        f.getBx(), f.getBy(), f.getBw(), f.getBh()));
            }
        }
        return out;
    }

    /**
     * So field SAI cua 1 TO KHAI cu the -> to mau dong. declFile null = ca lo.
     * Dem TAT CA ket qua khong MATCH (header + inco + ngay + dong hang + master) de MAU tren UI
     * khop voi KET QUA tren bao cao (xanh = tat ca khop). -1 = chua doi chieu.
     */
    @Transactional(readOnly = true)
    public int headerBadCount(Long folderId, String declFile) {
        int bad = 0;
        boolean any = false;
        for (ReconcileResultEntity r : resultRepo.findByFolderId(folderId)) {
            if (declFile != null && !declFile.equals(r.getDeclFile())) continue;
            any = true;
            if (!"MATCH".equals(r.getStatus())) bad++;
        }
        return any ? bad : -1; // -1 = chua doi chieu
    }
}
