package com.ddc.reconcile.upload;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.classification.FileClassifier;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.config.UploadProperties;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.folder.FolderService;
import com.ddc.reconcile.preview.PdfWarmingService;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.storage.PathResolver;
import com.ddc.reconcile.upload.dto.InitUploadRequest;
import com.ddc.reconcile.upload.dto.InitUploadResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class UploadSessionService {

    private final PathResolver paths;
    private final FolderService folderService;
    private final FileClassifier classifier;
    private final StoredFileRepository storedFileRepo;
    private final UploadProperties uploadProps;
    private final PdfWarmingService pdfWarmingService;
    private final com.ddc.reconcile.extract.ExtractionResetService resetService;
    private final com.ddc.reconcile.extract.ExtractionService extraction;
    private final com.ddc.reconcile.extract.JobCompletenessService jobCompleteness;

    private final Map<String, UploadBatch> sessions = new ConcurrentHashMap<>();

    /* ---------------- INIT ---------------- */

    public InitUploadResponse init(InitUploadRequest req) {
        FlowType flow = req.getFlow();
        String batchId = UUID.randomUUID().toString();
        Path staging = paths.staging().resolve(batchId);
        try {
            Files.createDirectories(staging);
        } catch (IOException e) {
            throw new RuntimeException("Khong tao duoc staging: " + e.getMessage(), e);
        }

        UploadBatch batch = new UploadBatch(batchId, flow, staging);
        List<InitUploadResponse.InitFileResult> results = new ArrayList<>();

        for (InitUploadRequest.InitFileItem item : req.getFiles()) {
            String fileName = item.getFileName().trim();

            // Upload NHAN tat ca file (ke ca file rac). Viec loc file rac/JUNK chi o buoc DOI CHIEU
            // (classify -> JUNK -> bo qua trong scanFiles), khong chan o upload.

            // Xac dinh folder dich + kiem tra quy tac dat file
            String targetDir = resolveTargetDirForValidation(flow, item);

            // 3) Phan loai
            DocType docType = classifier.classify(flow, fileName);
            // File tai cap goc luong (import) luon coi la master data
            if (item.getTargetFolderId() != null) {
                FolderEntity f = folderService.getOwned(item.getTargetFolderId());
                if (f.getLevel() == FolderLevel.FLOW_ROOT) {
                    docType = DocType.MASTER_DATA;
                }
            }

            String uploadId = UUID.randomUUID().toString();
            Path stagingPath = staging.resolve(uploadId + ".part");
            String finalRel = targetDir + "/" + fileName;

            UploadBatch.FileSlot slot = new UploadBatch.FileSlot(
                    uploadId, fileName, item.getSize(), docType, stagingPath,
                    item.getTargetFolderId(), item.getMonth(), item.getDay(), item.getLot());
            batch.getSlots().put(uploadId, slot);

            results.add(InitUploadResponse.InitFileResult.builder()
                    .clientId(item.getClientId())
                    .uploadId(uploadId)
                    .fileName(fileName)
                    .targetRelativePath(finalRel)
                    .docType(docType)
                    .size(item.getSize())
                    .build());
        }

        sessions.put(batchId, batch);
        log.info("Init batch {} flow={} files={}", batchId, flow, results.size());
        return InitUploadResponse.builder().batchId(batchId).files(results).build();
    }

    /** Tra ve relativePath cua thu muc dich va kiem tra quy tac (chua tao thu muc o buoc nay). */
    private String resolveTargetDirForValidation(FlowType flow, InitUploadRequest.InitFileItem item) {
        boolean hasFolderId = item.getTargetFolderId() != null;
        boolean hasPath = item.getMonth() != null && item.getDay() != null && item.getLot() != null;

        if (hasFolderId == hasPath) {
            throw ApiException.badRequest("Moi file phai co dung 1 cach dich (folderId hoac month/day/lot): " + item.getFileName());
        }

        if (hasFolderId) {
            FolderEntity folder = folderService.getOwned(item.getTargetFolderId());
            if (folder.getFlow() != flow) {
                throw ApiException.badRequest("Folder dich khong thuoc luong " + flow);
            }
            validatePlacement(flow, folder.getLevel());
            return folder.getRelativePath();
        } else {
            // month/day/lot -> file se nam o folder LO (hop le ca 2 luong)
            return flow.folderName() + "/" + item.getMonth() + "/" + item.getDay() + "/" + item.getLot();
        }
    }

    private void validatePlacement(FlowType flow, FolderLevel level) {
        if (flow == FlowType.EXPORT) {
            if (level != FolderLevel.LOT) {
                throw ApiException.badRequest("Xuat khau: file chi duoc dat trong folder lo.");
            }
        } else { // IMPORT
            if (level != FolderLevel.LOT && level != FolderLevel.FLOW_ROOT) {
                throw ApiException.badRequest("Nhap khau: file chi duoc dat o Nhap-khau (master data) hoac folder lo.");
            }
        }
    }

    /* ---------------- CHUNK ---------------- */

    public long appendChunk(String batchId, String uploadId, int chunkIndex, MultipartFile chunk) {
        UploadBatch batch = requireBatch(batchId);
        UploadBatch.FileSlot slot = batch.getSlots().get(uploadId);
        if (slot == null) throw ApiException.notFound("Khong tim thay file trong phien: " + uploadId);
        batch.touch();

        try {
            // Mo che do APPEND (chunk gui tuan tu theo thu tu tang dan)
            try (OutputStream out = Files.newOutputStream(slot.getStagingPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                byte[] bytes = chunk.getBytes();
                out.write(bytes);
                slot.setReceivedBytes(slot.getReceivedBytes() + bytes.length);
            }
        } catch (IOException e) {
            throw new RuntimeException("Loi ghi chunk: " + e.getMessage(), e);
        }
        return slot.getReceivedBytes();
    }

    public void completeFile(String batchId, String uploadId) {
        UploadBatch batch = requireBatch(batchId);
        UploadBatch.FileSlot slot = batch.getSlots().get(uploadId);
        if (slot == null) throw ApiException.notFound("Khong tim thay file: " + uploadId);
        batch.touch();
        if (slot.getReceivedBytes() != slot.getExpectedSize()) {
            throw ApiException.badRequest(String.format(
                    "File %s nhan thieu/du byte (%d/%d)",
                    slot.getFileName(), slot.getReceivedBytes(), slot.getExpectedSize()));
        }
        slot.setCompleted(true);
    }

    /* ---------------- COMMIT (all-or-nothing) ---------------- */

    @Transactional
    public Map<String, Object> commit(String batchId) {
        UploadBatch batch = requireBatch(batchId);

        // Dam bao moi file da hoan tat
        for (UploadBatch.FileSlot slot : batch.getSlots().values()) {
            if (!slot.isCompleted()) {
                throw ApiException.badRequest("Con file chua hoan tat: " + slot.getFileName());
            }
        }

        Long uid = AuthUtil.currentUserId();
        List<Path> copied = new ArrayList<>();
        Map<Long, FolderEntity> touchedLots = new HashMap<>(); // lo nhan file moi
        int saved = 0;
        try {
            for (UploadBatch.FileSlot slot : batch.getSlots().values()) {
                FolderEntity folder = resolveFolderForCommit(batch.getFlow(), slot);
                if (folder.getLevel() == FolderLevel.LOT) touchedLots.put(folder.getId(), folder);
                String finalRel = folder.getRelativePath() + "/" + slot.getFileName();
                Path finalPath = paths.resolveSafe(finalRel);
                Files.createDirectories(finalPath.getParent());
                Files.copy(slot.getStagingPath(), finalPath, StandardCopyOption.REPLACE_EXISTING);
                copied.add(finalPath);

                StoredFileEntity entity = storedFileRepo.findByRelativePath(finalRel)
                        .orElseGet(StoredFileEntity::new);
                entity.setFolderId(folder.getId());
                entity.setFlow(batch.getFlow());
                entity.setDocType(slot.getDocType());
                entity.setFileName(slot.getFileName());
                entity.setRelativePath(finalRel);
                entity.setSizeBytes(slot.getExpectedSize());
                entity.setOwnerId(uid);
                entity.setUploaderId(uid);
                entity.setUploadedAt(java.time.Instant.now());
                storedFileRepo.save(entity);
                saved++;
            }

            // Upload them file vao lo DA XU LY -> dua to khai cua lo ve "chua xu ly"
            // (xoa data trich xuat cua to khai + ket qua doi chieu cua lo).
            for (FolderEntity lot : touchedLots.values()) {
                storedFileRepo.findByFolderIdOrderByFileNameAsc(lot.getId()).stream()
                        .filter(f -> f.getDocType() == DocType.DECLARATION)
                        .findFirst()
                        .ifPresent(decl -> resetService.resetFile(decl.getRelativePath()));
            }

            // Trich xuat POI ngay cho MOI to khai .xlsx trong cac lo vua nhan file
            // -> ten khach hang / so to khai / ngay dang ky co lien (bao cao), KHONG cho den khi doi chieu.
            // POI mien phi (khong goi AI). Chay sau reset de du lieu khong bi xoa.
            for (FolderEntity lot : touchedLots.values()) {
                for (StoredFileEntity decl : storedFileRepo.findByFolderIdOrderByFileNameAsc(lot.getId())) {
                    if (decl.getDocType() != DocType.DECLARATION) continue;
                    String ext = com.ddc.reconcile.extract.ExtractionService.ext(decl.getFileName());
                    if (!com.ddc.reconcile.extract.ExtractionService.POI_EXTS.contains(ext)) continue;
                    try {
                        Path abs = paths.resolveSafe(decl.getRelativePath());
                        if (!Files.exists(abs)) continue;
                        long sz = Files.size(abs), mt = Files.getLastModifiedTime(abs).toMillis();
                        extraction.processPoi(decl, abs, sz, mt);
                    } catch (Exception ex) {
                        log.warn("POI meta luc upload loi {}: {}", decl.getFileName(), ex.getMessage());
                    }
                }
            }

            // Phan loai cac lo vua nhan file: du bo (de doi chieu tu dong) hay con thieu file gi.
            List<Map<String, Object>> jobs = new ArrayList<>();
            for (FolderEntity lot : touchedLots.values()) {
                List<StoredFileEntity> lotFiles = storedFileRepo.findByFolderIdOrderByFileNameAsc(lot.getId());
                var chk = jobCompleteness.check(lot.getFlow(), lot.getName(), lotFiles);
                Map<String, Object> j = new HashMap<>();
                j.put("folderId", lot.getId());
                j.put("name", lot.getName());
                j.put("flow", lot.getFlow() != null ? lot.getFlow().name() : null);
                j.put("complete", chk.complete());
                j.put("missing", chk.missing());
                j.put("invoiceNo", chk.invoiceNo());
                jobs.add(j);
            }

            cleanupStaging(batch);
            sessions.remove(batchId);
            log.info("Commit batch {} -> {} file, {} lo ({} du bo)", batchId, saved, jobs.size(),
                    jobs.stream().filter(j -> Boolean.TRUE.equals(j.get("complete"))).count());
            // Upload xong -> warm cache PDF cho cac file moi (file da cache se bo qua)
            pdfWarmingService.warmAsync();
            Map<String, Object> res = new HashMap<>();
            res.put("batchId", batchId);
            res.put("saved", saved);
            res.put("jobs", jobs); // FE: hien modal ket qua + tu dong doi chieu cac lo du bo
            return res;
        } catch (Exception ex) {
            // ROLLBACK: xoa cac file da copy -> server khong giu lai gi
            for (Path p : copied) {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            }
            cleanupStaging(batch);
            sessions.remove(batchId);
            log.warn("Commit batch {} FAILED, da rollback {} file: {}", batchId, copied.size(), ex.getMessage());
            // Nem lai de @Transactional rollback DB
            throw (ex instanceof RuntimeException re) ? re
                    : new RuntimeException(ex.getMessage(), ex);
        }
    }

    private FolderEntity resolveFolderForCommit(FlowType flow, UploadBatch.FileSlot slot) {
        if (slot.usesFolderId()) {
            FolderEntity f = folderService.getOwned(slot.getTargetFolderId());
            validatePlacement(flow, f.getLevel());
            return f;
        }
        // month/day/lot -> tao chuoi thu muc neu chua co
        return folderService.ensureLotPath(flow, slot.getMonth(), slot.getDay(), slot.getLot());
    }

    /* ---------------- ABORT / TTL ---------------- */

    public void abort(String batchId) {
        UploadBatch batch = sessions.remove(batchId);
        if (batch != null) {
            cleanupStaging(batch);
            log.info("Abort batch {} -> da xoa staging", batchId);
        }
    }

    private void cleanupStaging(UploadBatch batch) {
        deleteRecursively(batch.getStagingDir());
    }

    private void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    /** Don dep cac phien qua han moi phut. */
    @Scheduled(fixedDelay = 60_000)
    public void cleanupExpired() {
        Duration ttl = Duration.ofMinutes(uploadProps.getSessionTtlMinutes());
        Instant now = Instant.now();
        for (UploadBatch batch : new ArrayList<>(sessions.values())) {
            if (Duration.between(batch.getLastActivity(), now).compareTo(ttl) > 0) {
                log.info("Phien {} qua han -> don dep", batch.getBatchId());
                abort(batch.getBatchId());
            }
        }
    }

    private UploadBatch requireBatch(String batchId) {
        UploadBatch b = sessions.get(batchId);
        if (b == null) throw ApiException.notFound("Phien upload khong ton tai hoac da ket thuc: " + batchId);
        b.touch();
        return b;
    }
}
