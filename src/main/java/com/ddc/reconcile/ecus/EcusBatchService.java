package com.ddc.reconcile.ecus;

import com.ddc.reconcile.auth.AuthUtil;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/**
 * Patch 37.32: Mở rộng hỗ trợ IMPORT multi-file-per-invoice.
 *
 * BatchItemInput giờ có `maLoaiHinh` + `files[]` (list of {partName, role, fileName}).
 * Backward compat: giữ `filePartName` (first file partName) cho EXPORT legacy.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EcusBatchService {

    private final EcusInvoiceRepository invoiceRepo;
    private final EcusBatchRepository batchRepo;
    private final EcusBatchRunner batchRunner;
    private final ObjectMapper om = new ObjectMapper();

    @Value("${ecus.storage.dir:./ecus_storage}")
    private String storageDir;

    /** 1 file trong batch item (export: 1; import: SCI + AWB + NOTICE). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BatchFileRef(String partName, String role, String fileName) {}

    /**
     * Patch 37.32: Mở rộng với `files[]` + `maLoaiHinh`.
     * `filePartName` giữ cho legacy compat (= files[0].partName).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BatchItemInput(
            String folderName,
            String carrier,
            String tentativeInvoiceNo,
            String filePartName,              // legacy: dùng khi files == null
            String maLoaiHinh,                // import only
            List<BatchFileRef> files          // import: SCI+AWB+NOTICE; export: 1 file
    ) {
        /** Danh sách files normalized (ưu tiên `files`, fallback về `filePartName`). */
        public List<BatchFileRef> resolvedFiles() {
            if (files != null && !files.isEmpty()) return files;
            if (filePartName != null && !filePartName.isBlank()) {
                return List.of(new BatchFileRef(filePartName, "SCI", null));
            }
            return List.of();
        }
    }

    public record BatchCreateResult(Long batchId, String anthropicBatchId, int invoiceCount,
                                    List<String> skipped, List<Map<String, Object>> warnings) {}

    public BatchCreateResult createBatch(String flow, List<BatchItemInput> items,
                                         Map<String, MultipartFile> filesByPartName) throws IOException {
        Long ownerId = AuthUtil.currentUserId();
        List<EcusInvoiceEntity> invoices = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();

        for (BatchItemInput it : items) {
            List<BatchFileRef> fileRefs = it.resolvedFiles();
            if (fileRefs.isEmpty()) {
                skipped.add(it.tentativeInvoiceNo() + " (no files)");
                continue;
            }
            // Validate ít nhất file đầu tiên tồn tại trong multipart
            MultipartFile mainFile = filesByPartName.get(fileRefs.get(0).partName());
            if (mainFile == null || mainFile.isEmpty()) {
                skipped.add(it.tentativeInvoiceNo() + " (missing main file)");
                continue;
            }

            // Duplicate check (unchanged)
            Optional<EcusInvoiceEntity> existingOpt = invoiceRepo.findByInvoiceNo(it.tentativeInvoiceNo());
            if (existingOpt.isPresent()) {
                EcusInvoiceEntity existing = existingOpt.get();
                boolean diffOwner = !Objects.equals(existing.getOwnerId(), ownerId);
                boolean diffFolder = !Objects.equals(existing.getFolderName(), it.folderName());
                if (diffOwner || diffFolder) {
                    Map<String, Object> w = new LinkedHashMap<>();
                    w.put("invoice_no", it.tentativeInvoiceNo());
                    w.put("existing_folder", existing.getFolderName());
                    w.put("existing_status", existing.getStatus());
                    w.put("message", diffOwner
                            ? "đã có nhân viên khác xử lý"
                            : String.format("đã có trong folder \"%s\" (status: %s)",
                            existing.getFolderName(), existing.getStatus()));
                    warnings.add(w);
                    log.warn("Duplicate invoice: inv={} newOwner={} vs existingOwner={}",
                            it.tentativeInvoiceNo(), ownerId, existing.getOwnerId());
                    continue;
                }
            }

            Path dir = Paths.get(storageDir, flow.toLowerCase(), it.tentativeInvoiceNo());
            Files.createDirectories(dir);

            // Store main file (role=SCI với IMPORT, role=MAIN với EXPORT - both go to pdfStoredPath)
            Path mainPath = dir.resolve(resolveStoredName(mainFile, fileRefs.get(0).fileName(),
                    it.tentativeInvoiceNo(), 0));
            try (var is = mainFile.getInputStream()) {
                Files.copy(is, mainPath, StandardCopyOption.REPLACE_EXISTING);
            }

            // Store extras (role=AWB, NOTICE...) → extraFilesJson
            List<Map<String, String>> extras = new ArrayList<>();
            for (int j = 1; j < fileRefs.size(); j++) {
                BatchFileRef ref = fileRefs.get(j);
                MultipartFile mf = filesByPartName.get(ref.partName());
                if (mf == null || mf.isEmpty()) {
                    log.warn("Extra file missing: inv={} partName={} role={}",
                            it.tentativeInvoiceNo(), ref.partName(), ref.role());
                    continue;
                }
                Path extraPath = dir.resolve(resolveStoredName(mf, ref.fileName(),
                        it.tentativeInvoiceNo(), j));
                try (var is = mf.getInputStream()) {
                    Files.copy(is, extraPath, StandardCopyOption.REPLACE_EXISTING);
                }
                Map<String, String> em = new LinkedHashMap<>();
                em.put("role", ref.role() != null ? ref.role() : "UNKNOWN");
                em.put("path", extraPath.toString());
                extras.add(em);
            }

            EcusInvoiceEntity entity = existingOpt
                    .orElseGet(() -> EcusInvoiceEntity.builder()
                            .invoiceNo(it.tentativeInvoiceNo())
                            .flow(flow).carrier(it.carrier()).ownerId(ownerId).build());

            entity.setFolderName(it.folderName());
            entity.setPdfStoredPath(mainPath.toString());
            entity.setCarrier(it.carrier());
            entity.setStatus("queued");
            entity.setErrorMessage(null);
            entity.setAiDataJson(null);
            entity.setUpdatedAt(Instant.now());
            // Patch 37.32:
            entity.setMaLoaiHinh(it.maLoaiHinh());
            entity.setExtraFilesJson(extras.isEmpty() ? null : om.writeValueAsString(extras));
            invoiceRepo.save(entity);
            invoices.add(entity);
        }

        if (invoices.isEmpty() && warnings.isEmpty()) {
            throw new IOException("Batch rỗng — không file nào hợp lệ");
        }
        if (invoices.isEmpty()) {
            return new BatchCreateResult(null, null, 0, skipped, warnings);
        }

        EcusBatchEntity batch = EcusBatchEntity.builder()
                .status("created").invoiceCount(invoices.size()).ownerId(ownerId).build();
        batchRepo.save(batch);

        for (EcusInvoiceEntity inv : invoices) {
            inv.setBatchId(batch.getId());
            inv.setBatchCustomId("inv-" + inv.getId());
            invoiceRepo.save(inv);
        }

        batchRunner.submitAsync(batch.getId());
        return new BatchCreateResult(batch.getId(), null, invoices.size(), skipped, warnings);
    }

    /** Resolve tên file lưu trên disk: ưu tiên fileName từ Rust, fallback originalFilename, fallback generic. */
    private static String resolveStoredName(MultipartFile mf, String declaredName, String invNo, int idx) {
        if (declaredName != null && !declaredName.isBlank()) return declaredName;
        String orig = mf.getOriginalFilename();
        if (orig != null && !orig.isBlank()) return orig;
        return invNo + "_" + idx;
    }

    public Optional<EcusBatchEntity> getBatch(Long id) { return batchRepo.findById(id); }

    public Map<String, Object> getBatchDetail(Long id) {
        EcusBatchEntity batch = batchRepo.findById(id).orElse(null);
        if (batch == null) return Map.of("found", false);
        List<EcusInvoiceEntity> invoices = invoiceRepo.findByBatchId(id);
        List<Map<String, Object>> invList = new ArrayList<>();
        int done = 0, error = 0, pending = 0;
        for (EcusInvoiceEntity inv : invoices) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("invoice_no", inv.getInvoiceNo());
            m.put("status", inv.getStatus());
            m.put("error", inv.getErrorMessage());
            invList.add(m);
            switch (inv.getStatus()) {
                case "done" -> done++;
                case "error" -> error++;
                default -> pending++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true); out.put("id", batch.getId());
        out.put("anthropic_batch_id", batch.getAnthropicBatchId());
        out.put("status", batch.getStatus());
        out.put("invoice_count", batch.getInvoiceCount());
        out.put("done_count", done); out.put("error_count", error); out.put("pending_count", pending);
        out.put("submitted_at", batch.getSubmittedAt());
        out.put("ended_at", batch.getEndedAt());
        out.put("error_message", batch.getErrorMessage());
        out.put("invoices", invList);
        return out;
    }

    public Map<String, Object> getInvoiceStatus(String invoiceNo) {
        Long ownerId = AuthUtil.currentUserId();
        Optional<EcusInvoiceEntity> opt = invoiceRepo.findByInvoiceNo(invoiceNo);
        Map<String, Object> out = new LinkedHashMap<>();
        if (opt.isEmpty() || !Objects.equals(opt.get().getOwnerId(), ownerId)) {
            out.put("status", "not_found"); out.put("message", null);
            return out;
        }
        EcusInvoiceEntity inv = opt.get();
        out.put("status", inv.getStatus());
        out.put("progress_pct", "done".equals(inv.getStatus()) ? 100.0f :
                "processing".equals(inv.getStatus()) ? 50.0f : 10.0f);
        out.put("message", inv.getErrorMessage());
        return out;
    }

    public Optional<EcusExportDto> getInvoiceData(String invoiceNo) {
        Long ownerId = AuthUtil.currentUserId();
        return invoiceRepo.findByInvoiceNo(invoiceNo)
                .filter(inv -> Objects.equals(inv.getOwnerId(), ownerId))
                .filter(inv -> inv.getAiDataJson() != null && !inv.getAiDataJson().isBlank())
                .map(inv -> {
                    try {
                        return om.readValue(inv.getAiDataJson(), EcusExportDto.class);
                    } catch (Exception e) {
                        log.error("Parse ai_data_json lỗi", e);
                        return null;
                    }
                })
                .filter(Objects::nonNull);
    }

    /**
     * Patch 37.37: Hủy 1 batch đang chạy trên Anthropic.
     * Steps:
     *   1. Load batch entity + verify ownership.
     *   2. Nếu đã done/processed → return "already finished".
     *   3. Gọi Anthropic cancel API (qua EcusBatchRunner).
     *   4. Mark batch status = "canceled"; mark pending invoices = error "Đã hủy bởi user".
     *   5. Broadcast job_done để Rust tool reset UI (clear active_batch_ids).
     * Fire-and-forget: trả OK ngay cho tool, không chờ Anthropic ack.
     */
    public Map<String, Object> cancelBatch(Long batchId) {
        Long ownerId = AuthUtil.currentUserId();
        EcusBatchEntity batch = batchRepo.findById(batchId).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        if (batch == null) {
            out.put("success", false); out.put("message", "Batch không tồn tại");
            return out;
        }
        if (!Objects.equals(batch.getOwnerId(), ownerId)) {
            out.put("success", false); out.put("message", "Không có quyền hủy batch của người khác");
            return out;
        }
        String st = batch.getStatus();
        if ("processed".equals(st) || "canceled".equals(st) || "failed".equals(st)) {
            out.put("success", true); out.put("message", "Batch đã kết thúc trước đó (status=" + st + ")");
            return out;
        }

        // 3. Gọi Anthropic cancel (fire-and-forget — log lỗi nhưng không fail call)
        batchRunner.cancelAnthropicBatch(batch);

        // 4. Mark batch + pending invoices
        batch.setStatus("canceled");
        batch.setErrorMessage("Đã hủy bởi user");
        batch.setEndedAt(Instant.now());
        batchRepo.save(batch);

        List<EcusInvoiceEntity> invs = invoiceRepo.findByBatchId(batchId);
        for (EcusInvoiceEntity inv : invs) {
            if (!"done".equals(inv.getStatus())) {
                inv.setStatus("error");
                inv.setErrorMessage("Đã hủy bởi user (cancel batch)");
                invoiceRepo.save(inv);
            }
        }

        // 5. Broadcast job_done để tool reset active_batch_ids + UI rows
        batchRunner.emitJobDonePublic(batchId);

        out.put("success", true);
        out.put("message", "Đã gửi lệnh hủy JOB #" + batchId + " tới Anthropic");
        out.put("cancelled_invoices", invs.size());
        return out;
    }

    public boolean deleteInvoice(String invoiceNo) {
        Long ownerId = AuthUtil.currentUserId();
        Optional<EcusInvoiceEntity> opt = invoiceRepo.findByInvoiceNo(invoiceNo);
        if (opt.isEmpty()) return false;
        EcusInvoiceEntity inv = opt.get();
        if (!Objects.equals(inv.getOwnerId(), ownerId)) {
            throw new RuntimeException("Không có quyền xoá invoice của nhân viên khác");
        }
        // Xoá main file + extra files (Patch 37.32)
        deleteStoredFile(inv.getPdfStoredPath());
        if (inv.getExtraFilesJson() != null && !inv.getExtraFilesJson().isBlank()) {
            try {
                var tf = om.getTypeFactory();
                var mapType = tf.constructMapType(LinkedHashMap.class, String.class, String.class);
                var listType = tf.constructCollectionType(List.class, mapType);
                List<Map<String, String>> extras = om.readValue(inv.getExtraFilesJson(), listType);
                for (Map<String, String> ex : extras) {
                    deleteStoredFile(ex.get("path"));
                }
            } catch (Exception e) {
                log.warn("Parse extraFilesJson khi delete lỗi: {}", e.getMessage());
            }
        }
        // Xoá thư mục invoice nếu rỗng
        if (inv.getPdfStoredPath() != null) {
            try {
                Path parent = Path.of(inv.getPdfStoredPath()).getParent();
                if (parent != null && Files.exists(parent) && Files.list(parent).findAny().isEmpty()) {
                    Files.delete(parent);
                }
            } catch (IOException ignored) {}
        }
        invoiceRepo.delete(inv);
        return true;
    }

    private static void deleteStoredFile(String path) {
        if (path == null) return;
        try {
            Path p = Path.of(path);
            if (Files.exists(p)) Files.delete(p);
        } catch (IOException e) {
            log.warn("Xoá file {} lỗi: {}", path, e.getMessage());
        }
    }
}
