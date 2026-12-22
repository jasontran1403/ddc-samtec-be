package com.ddc.reconcile.extract;

import com.ddc.reconcile.ai.AnthropicBatchClient;
import com.ddc.reconcile.ai.AnthropicProperties;
import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.classification.FileClassifier;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Hang doi xu ly data: quet file cac lo -> POI truc tiep, PDF gom lai goi AI batch. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProcessingQueueService {

    private final FolderRepository folderRepo;
    private final StoredFileRepository storedFileRepo;
    private final PathResolver paths;
    private final ExtractionService extraction;
    private final ReconcileService reconcileService;
    private final AnthropicBatchClient batchClient;
    private final AnthropicProperties anthropicProps;
    private final FileClassifier classifier;
    private final com.ddc.reconcile.masterdata.MasterDataService masterData;
    private final com.ddc.reconcile.usage.UsageService usageService;
    private final LotProgressService lotProgress;
    private final ExtractionResetService resetService;

    // Trang thai xu ly THEO TUNG USER: userA/userB chay song song, moi nguoi chi thay cua minh.
    private final java.util.concurrent.ConcurrentHashMap<Long, ProcessStatus> statusByUser = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Long> runningUsers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicBoolean syncRunning = new AtomicBoolean(false); // 1 lo doi chieu dong bo tai 1 thoi diem

    private record Entry(StoredFileEntity f, Path abs, long size, long mtime, DocType docType) {}

    /** Trang thai xu ly cua CHINH user dang goi (frontend poll de hien modal tien trinh + ket qua). */
    public ProcessStatus status() {
        ProcessStatus s = statusByUser.get(AuthUtil.currentUserId());
        return s != null ? s : ProcessStatus.idle();
    }

    /** Feature C: lo nay co dang nam trong luot batch DANG CHAY cua user hien tai khong? */
    public boolean isLotInBatch(Long folderId) {
        ProcessStatus s = statusByUser.get(AuthUtil.currentUserId());
        return s != null && s.isRunning() && s.getProcessingLots() != null
                && s.getProcessingLots().contains(folderId);
    }

    /**
     * Feature D: retry cac lo SAI — xoa data trich xuat + ket qua cua cac lo (de AI doc LAI,
     * khong lay ket qua cu), roi chay batch SELECTED nhu binh thuong. FE giu so vong (toi da maxRetries).
     */
    public ProcessStatus startRetry(List<Long> folderIds) {
        if (folderIds == null || folderIds.isEmpty())
            throw ApiException.badRequest("Chưa chọn lô để retry.");
        final Long uid = AuthUtil.currentUserId();
        final boolean admin = AuthUtil.isAdmin();
        for (Long id : folderIds) {
            folderRepo.findById(id)
                    .filter(f -> f.getLevel() == FolderLevel.LOT)
                    .filter(f -> admin || uid.equals(f.getOwnerId()))
                    .ifPresent(f -> { try { resetService.resetFolder(id); } catch (Exception ignored) {} });
        }
        return start("SELECTED", folderIds);
    }

    public ProcessStatus start(String scope, List<Long> folderIds) {
        final Long uid = AuthUtil.currentUserId();
        final boolean admin = AuthUtil.isAdmin();
        if (!runningUsers.add(uid)) { // user nay dang co 1 luot xu ly -> khong cho chay chong
            throw ApiException.conflict("Bạn đang xử lý một lượt khác, vui lòng đợi hoàn tất.");
        }
        try {
            List<FolderEntity> lots = resolveLots(scope, folderIds, uid, admin);
            ProcessStatus s = new ProcessStatus();
            s.setRunning(true);
            s.setScope(scope);
            s.setPhase("POI");
            s.setTotalLots(lots.size());
            s.setProcessingLots(lots.stream().map(FolderEntity::getId).toList()); // Feature C: danh dau lo trong batch
            statusByUser.put(uid, s);

            Thread t = new Thread(() -> {
                try {
                    run(lots, s, uid);
                    summarize(lots, s);         // dem lo dung/sai cho user xem
                    s.setPhase("DONE");
                } catch (Exception e) {
                    s.setPhase("ERROR");
                    s.setError(e.getMessage());
                    log.warn("Xu ly data loi: {}", e.getMessage());
                } finally {
                    s.setRunning(false);
                    runningUsers.remove(uid);
                }
            }, "data-processor-" + uid);
            t.setDaemon(true);
            t.start();
            return s;
        } catch (RuntimeException ex) {
            runningUsers.remove(uid);           // resolveLots nem loi -> nha lock ngay
            throw ex;
        }
    }

    /** Dem so lo ĐUNG (tat ca khop) / SAI sau khi doi chieu -> luu vao status cho user. */
    private void summarize(List<FolderEntity> lots, ProcessStatus s) {
        int ok = 0, bad = 0;
        List<ProcessStatus.LotResult> results = new ArrayList<>();
        for (FolderEntity lot : lots) {
            int n = reconcileService.headerBadCount(lot.getId(), null);
            boolean good = (n == 0); // n>0: sai; n==-1: chua/khong doi chieu duoc -> coi nhu chua dung
            if (good) ok++; else bad++;
            results.add(new ProcessStatus.LotResult(
                    lot.getId(), lot.getName(),
                    lot.getFlow() != null ? lot.getFlow().name() : null,
                    good ? "OK" : "BAD", Math.max(n, 0)));
        }
        s.setOkLots(ok);
        s.setBadLots(bad);
        s.setLotResults(results);
    }

    private List<FolderEntity> resolveLots(String scope, List<Long> folderIds, Long uid, boolean admin) {
        if ("ALL".equalsIgnoreCase(scope)) {
            // CHI lo cua user hien tai (admin cung chi xu ly cua chinh minh o day)
            List<FolderEntity> l = new ArrayList<>();
            l.addAll(folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType.IMPORT, FolderLevel.LOT, uid));
            l.addAll(folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType.EXPORT, FolderLevel.LOT, uid));
            return l;
        }
        if (folderIds == null || folderIds.isEmpty()) {
            throw ApiException.badRequest("Chưa chọn folder lô nào.");
        }
        List<FolderEntity> l = new ArrayList<>();
        for (Long id : folderIds) {
            folderRepo.findById(id)
                    .filter(f -> f.getLevel() == FolderLevel.LOT)
                    .filter(f -> admin || uid.equals(f.getOwnerId())) // chi lo cua minh
                    .ifPresent(l::add);
        }
        if (l.isEmpty()) throw ApiException.badRequest("Folder chọn không phải folder lô của bạn.");
        return l;
    }

    private void run(List<FolderEntity> lots, ProcessStatus s, Long uid) throws Exception {
        ensureMasterData(uid); // nap file master data (o cap flow) truoc khi doi chieu

        List<StoredFileEntity> files = new ArrayList<>();
        for (FolderEntity lot : lots) files.addAll(storedFileRepo.findByFolderIdOrderByFileNameAsc(lot.getId()));
        s.setTotal(files.size());

        Map<String, Entry> pdfMap = scanFiles(files, s);

        // PDF -> AI BATCH (nhieu folder / tat ca -> re)
        s.setPdfTotal(pdfMap.size());
        if (!pdfMap.isEmpty()) {
            s.setPhase("AI");
            // Chan goi AI neu so du pool khong du cho so tep nay (bao loi het tien).
            if (anthropicProps.isConfigured()) usageService.ensureBudget(pdfMap.size(), "BATCH");
            if (!anthropicProps.isConfigured()) {
                for (Entry e : pdfMap.values()) {
                    extraction.saveAiResult(e.f(), e.size(), e.mtime(), null, "Chưa cấu hình API key Anthropic");
                    s.incDone();
                }
            } else {
                try {
                    Map<String, AnthropicBatchClient.FileReq> req = reqOf(pdfMap);
                    Map<String, AnthropicBatchClient.FileRes> results = batchClient.extract(req, uid);
                    saveResults(pdfMap, results, s, "BATCH");
                } catch (Exception ex) {
                    for (Entry e : pdfMap.values()) {
                        extraction.saveAiResult(e.f(), e.size(), e.mtime(), null, "AI lỗi: " + ex.getMessage());
                        s.incDone();
                    }
                }
            }
        }

        // Doi chieu tung lo sau khi trich xuat xong
        s.setPhase("RECONCILE");
        for (FolderEntity lot : lots) {
            try { reconcileService.reconcile(lot.getId()); }
            catch (Exception e) { log.warn("Reconcile lo {} loi: {}", lot.getId(), e.getMessage()); }
        }
    }

    /**
     * Xu ly DONG BO 1 lo (goi AI truc tiep, khong batch) roi doi chieu — dung cho nut Doi chieu
     * khi lo chua co data. Chay tren luong request (chan den khi xong).
     */
    public void processLotSync(Long folderId) {
        FolderEntity lot = folderRepo.findById(folderId).filter(f -> f.getLevel() == FolderLevel.LOT).orElse(null);
        if (lot == null) return;
        // CHI 1 lo doi chieu dong bo tai 1 thoi diem -> bam lo khac luc dang chay se bao cho.
        if (!syncRunning.compareAndSet(false, true))
            throw ApiException.conflict("Đang đối chiếu một lô khác, vui lòng đợi lô hiện tại xong rồi thử lại.");
        Long uid = AuthUtil.currentUserId();
        ProcessStatus s = new ProcessStatus();
        s.setPhase("SCAN");
        lotProgress.start(folderId, s); // expose tien trinh de frontend poll %
        try {
            ensureMasterData(uid); // nap master data truoc khi doi chieu
            List<StoredFileEntity> files = storedFileRepo.findByFolderIdOrderByFileNameAsc(folderId);
            s.setTotal(files.size());
            Map<String, Entry> pdfMap = scanFiles(files, s);
            if (!pdfMap.isEmpty()) {
                s.setPhase("AI");
                if (!anthropicProps.isConfigured()) {
                    for (Entry e : pdfMap.values())
                        extraction.saveAiResult(e.f(), e.size(), e.mtime(), null, "Chưa cấu hình API key Anthropic");
                } else {
                    // Chan goi AI neu so du khong du (bao loi het tien, khong goi).
                    usageService.ensureBudget(pdfMap.size(), "SYNC");
                    try {
                        Map<String, AnthropicBatchClient.FileRes> results = batchClient.extractSync(reqOf(pdfMap), uid);
                        saveResults(pdfMap, results, s, "SYNC");
                    } catch (Exception ex) {
                        for (Entry e : pdfMap.values())
                            extraction.saveAiResult(e.f(), e.size(), e.mtime(), null, "AI lỗi: " + ex.getMessage());
                    }
                }
            }
            s.setPhase("RECONCILE");
            reconcileService.reconcile(folderId);
        } finally {
            lotProgress.finish(folderId);
            syncRunning.set(false);
        }
    }

    /** Nap file master data o cap flow (Nhap-khau/Xuat-khau) cua user vao bang tra cuu. */
    private void ensureMasterData(Long uid) { ensureMasterData(uid, false); }

    /**
     * Nap lai master data theo yeu cau (nut tren UI): luon xoa data cu + doc lai cac file.
     * Truoc khi nap: QUET O DIA cap flow root, dang ky moi file bang tinh chua co trong DB
     * (truong hop copy thang vao thu muc, chua upload qua app). Tra ve thong bao de hien toast.
     */
    public String reimportMasterData() {
        Long uid = AuthUtil.currentUserId();
        List<FolderEntity> roots = new ArrayList<>();
        roots.addAll(folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType.IMPORT, FolderLevel.FLOW_ROOT, uid));
        roots.addAll(folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(FlowType.EXPORT, FolderLevel.FLOW_ROOT, uid));
        if (roots.isEmpty())
            return "Chưa có thư mục cấp Nhập-khẩu/Xuất-khẩu — hãy upload 2 file master vào đúng cấp đó.";

        int registered = 0;
        List<String> names = new ArrayList<>();
        for (FolderEntity root : roots) {
            try {
                Path dir = paths.resolveSafe(root.getRelativePath());
                if (!Files.isDirectory(dir)) continue;
                try (var ls = Files.list(dir)) {
                    for (Path p : ls.filter(Files::isRegularFile).toList()) {
                        String name = p.getFileName().toString();
                        if (!ExtractionService.POI_EXTS.contains(ExtractionService.ext(name))) continue;
                        names.add(name);
                        String rel = root.getRelativePath() + "/" + name;
                        StoredFileEntity ent = storedFileRepo.findByRelativePath(rel).orElse(null);
                        boolean isNew = ent == null;
                        if (ent == null) ent = new StoredFileEntity();
                        ent.setFolderId(root.getId());
                        ent.setOwnerId(uid);
                        ent.setUploaderId(uid);
                        ent.setFlow(root.getFlow());
                        ent.setDocType(DocType.MASTER_DATA);
                        ent.setFileName(name);
                        ent.setRelativePath(rel);
                        ent.setSizeBytes(Files.size(p));
                        if (ent.getUploadedAt() == null) ent.setUploadedAt(java.time.Instant.now());
                        storedFileRepo.save(ent);
                        if (isNew) registered++;
                    }
                }
            } catch (Exception ex) {
                log.warn("Quet master dir {} loi: {}", root.getRelativePath(), ex.getMessage());
            }
        }

        ensureMasterData(uid, true); // xoa cu + doc lai
        long rows = masterData.count(uid);
        if (names.isEmpty())
            return "Không thấy file bảng tính nào ở cấp Nhập-khẩu/Xuất-khẩu.";
        String msg = "Tìm thấy " + names.size() + " file (" + String.join(", ", names) + ")"
                + (registered > 0 ? ", đăng ký mới " + registered : "")
                + "; nạp " + rows + " dòng.";
        if (rows == 0) msg += " ⚠ Đọc 0 dòng — kiểm tra sheet (Tooling: 'Verified') & dòng header có cột Part / HS / Declare to customs.";
        return msg;
    }

    /**
     * Nap master data o cap flow (Nhap-khau / Xuat-khau). MOI file bang tinh (xlsx/xls/xlsm/xlsb)
     * nam ngay o cap flow root deu coi la master data (khong phu thuoc ten file).
     * force=true: luon nap lai (xoa cu). force=false: chi nap khi file doi HOAC bang master dang rong
     * (tu phuc hoi khi lan truoc that bai - vd xlsb chua convert duoc).
     */
    private void ensureMasterData(Long uid, boolean force) {
        // Nhap va Xuat la 2 kho master RIENG -> nap TUNG luong.
        ensureMasterDataFlow(uid, FlowType.IMPORT, force);
        ensureMasterDataFlow(uid, FlowType.EXPORT, force);
    }

    /** Nap master data cho 1 luong tu cac file bang tinh nam ngay o cap flow root cua luong do. */
    private void ensureMasterDataFlow(Long uid, FlowType flow, boolean force) {
        List<FolderEntity> roots = folderRepo.findByFlowAndLevelAndOwnerIdOrderByNameAsc(flow, FolderLevel.FLOW_ROOT, uid);
        List<StoredFileEntity> masters = new ArrayList<>();
        for (FolderEntity root : roots) {
            for (StoredFileEntity f : storedFileRepo.findByFolderIdOrderByFileNameAsc(root.getId())) {
                String ext = ExtractionService.ext(f.getFileName());
                if (!ExtractionService.POI_EXTS.contains(ext)) continue; // chi file bang tinh
                if (f.getDocType() != DocType.MASTER_DATA) { f.setDocType(DocType.MASTER_DATA); storedFileRepo.save(f); }
                masters.add(f);
            }
        }
        if (masters.isEmpty()) return;
        try {
            List<Path> srcs = new ArrayList<>();
            boolean changed = force || masterData.count(uid, flow) == 0; // rong -> nap lai (tu phuc hoi)
            for (StoredFileEntity f : masters) {
                Path abs = paths.resolveSafe(f.getRelativePath());
                long size = Files.size(abs), mtime = Files.getLastModifiedTime(abs).toMillis();
                srcs.add(abs);
                if (!extraction.isUpToDate(f, size, mtime)) changed = true;
            }
            if (!changed) return; // tat ca da nap, khong doi
            masterData.importFiles(srcs, uid, flow); // xoa het luong nay roi nap lai (lay het sheet)
            for (StoredFileEntity f : masters) {
                Path abs = paths.resolveSafe(f.getRelativePath());
                extraction.saveAiResult(f, Files.size(abs), Files.getLastModifiedTime(abs).toMillis(),
                        java.util.List.of(), null); // danh dau da xu ly
            }
        } catch (Exception e) {
            log.warn("Nap master data [{}] loi: {}", flow, e.getMessage());
        }
    }

    /** Quet file 1 lo/nhieu lo: POI truc tiep, gom PDF/anh de goi AI. */
    private Map<String, Entry> scanFiles(List<StoredFileEntity> files, ProcessStatus s) {
        Map<String, Entry> pdfMap = new LinkedHashMap<>();
        int idx = 0;
        // Lo co file SCI (<so hoa don>_SCI.pdf) -> bo ban invoice scan, chi gui SCI cho AI.
        java.util.Set<Long> sciLots = new java.util.HashSet<>();
        for (StoredFileEntity f : files) if (classifier.isSci(f.getFileName())) sciLots.add(f.getFolderId());
        for (StoredFileEntity f : files) {
            s.setCurrentFile(f.getFileName());
            try {
                Path abs = paths.resolveSafe(f.getRelativePath());
                long size = Files.size(abs);
                long mtime = Files.getLastModifiedTime(abs).toMillis();
                if (extraction.isUpToDate(f, size, mtime)) { s.incDone(); continue; }

                // Phan loai lai theo ten file (ap dung ngay thay doi classifier, khong can upload lai)
                DocType dt = classifier.classify(f.getFlow(), f.getFileName());
                if (dt != f.getDocType()) { f.setDocType(dt); storedFileRepo.save(f); }
                String ext = ExtractionService.ext(f.getFileName());
                if (dt == DocType.DECLARATION && ExtractionService.POI_EXTS.contains(ext)) {
                    extraction.processPoi(f, abs, size, mtime);
                    s.incDone();
                } else if (dt == DocType.MASTER_DATA) {
                    // Nap GOP tat ca master data cua user (khong ghi de nhau khi co nhieu file)
                    try { ensureMasterData(f.getOwnerId()); }
                    catch (Exception ex) { log.warn("Nap master data {} loi: {}", f.getFileName(), ex.getMessage()); }
                    s.incDone();
                } else if (dt == DocType.JUNK) {
                    s.incDone();
                } else if ((dt == DocType.INVOICE || dt == DocType.INVOICE_AWB)
                        && !classifier.isSci(f.getFileName()) && sciLots.contains(f.getFolderId())) {
                    // Lo da co ban SCI -> bo ban invoice scan (khong gui AI, khong ton token)
                    s.incDone();
                } else {
                    extraction.markPending(f, size, mtime);
                    pdfMap.put("doc" + (idx++), new Entry(f, abs, size, mtime, dt));
                }
            } catch (Exception e) {
                log.warn("Xu ly file {} loi: {}", f.getFileName(), e.getMessage());
                s.incDone();
            }
        }
        return pdfMap;
    }

    private Map<String, AnthropicBatchClient.FileReq> reqOf(Map<String, Entry> pdfMap) {
        Map<String, AnthropicBatchClient.FileReq> req = new LinkedHashMap<>();
        pdfMap.forEach((cid, e) -> req.put(cid, new AnthropicBatchClient.FileReq(e.abs(), e.docType())));
        return req;
    }

    private void saveResults(Map<String, Entry> pdfMap, Map<String, AnthropicBatchClient.FileRes> results,
                             ProcessStatus s, String callType) {
        for (var en : pdfMap.entrySet()) {
            Entry e = en.getValue();
            AnthropicBatchClient.FileRes r = results.get(en.getKey());
            if (r == null) extraction.saveAiResult(e.f(), e.size(), e.mtime(), null, "AI không trả kết quả");
            else extraction.saveAiResult(e.f(), e.size(), e.mtime(), r.values(), null);
            // Log token THEO TUNG FILE/TUNG LAN (gan JOB; luu ten de con khi JOB/file bi xoa).
            if (r != null && (r.inTokens() > 0 || r.outTokens() > 0))
                usageService.logFile(e.f().getOwnerId(), e.f().getFolderId(), jobName(e.f()), e.f().getFileName(),
                        anthropicProps.getModel(), callType, r.inTokens(), r.outTokens(), r.durationMs());
            s.incDone();
        }
    }

    /** Ten JOB (folder lo) de luu vao log. */
    private String jobName(StoredFileEntity f) {
        return folderRepo.findById(f.getFolderId()).map(FolderEntity::getName).orElse(f.getRelativePath());
    }
}
