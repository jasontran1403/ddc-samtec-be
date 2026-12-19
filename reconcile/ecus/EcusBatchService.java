package com.ddc.reconcile.ecus;

import com.ddc.reconcile.auth.AuthUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class EcusBatchService {

    private final EcusInvoiceRepository invoiceRepo;
    private final EcusBatchRepository batchRepo;
    private final EcusBatchRunner batchRunner;

    @Value("${ecus.storage.dir:./ecus_storage}")
    private String storageDir;

    public record BatchItemInput(String folderName, String carrier, String tentativeInvoiceNo, String filePartName) {}
    public record BatchCreateResult(Long batchId, String anthropicBatchId, int invoiceCount,
                                     List<String> skipped, List<Map<String, Object>> warnings) {}

    public BatchCreateResult createBatch(String flow, List<BatchItemInput> items,
                                          Map<String, MultipartFile> filesByPartName) throws IOException {
        Long ownerId = AuthUtil.currentUserId();
        List<EcusInvoiceEntity> invoices = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();

        for (BatchItemInput it : items) {
            MultipartFile file = filesByPartName.get(it.filePartName());
            if (file == null || file.isEmpty()) {
                skipped.add(it.tentativeInvoiceNo() + " (missing file)");
                continue;
            }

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
            Path pdfPath = dir.resolve(file.getOriginalFilename() != null
                ? file.getOriginalFilename() : it.tentativeInvoiceNo() + ".pdf");
            try (var is = file.getInputStream()) {
                Files.copy(is, pdfPath, StandardCopyOption.REPLACE_EXISTING);
            }

            EcusInvoiceEntity entity = existingOpt
                    .orElseGet(() -> EcusInvoiceEntity.builder()
                            .invoiceNo(it.tentativeInvoiceNo())
                            .flow(flow).carrier(it.carrier()).ownerId(ownerId).build());

            entity.setFolderName(it.folderName());
            entity.setPdfStoredPath(pdfPath.toString());
            entity.setCarrier(it.carrier());
            entity.setStatus("queued");
            entity.setErrorMessage(null);
            entity.setAiDataJson(null);
            entity.setUpdatedAt(Instant.now());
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

    /** Status của 1 invoice (cho /api/ecus/status?inv=X) */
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

    /** AI data JSON của 1 invoice (cho /api/ecus/data?inv=X) */
    public Optional<EcusExportDto> getInvoiceData(String invoiceNo) {
        Long ownerId = AuthUtil.currentUserId();
        return invoiceRepo.findByInvoiceNo(invoiceNo)
            .filter(inv -> Objects.equals(inv.getOwnerId(), ownerId))
            .filter(inv -> inv.getAiDataJson() != null && !inv.getAiDataJson().isBlank())
            .map(inv -> {
                try {
                    return new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(inv.getAiDataJson(), EcusExportDto.class);
                } catch (Exception e) {
                    log.error("Parse ai_data_json lỗi", e);
                    return null;
                }
            })
            .filter(Objects::nonNull);
    }

    /** Xoá 1 invoice + file storage. Chỉ owner mới được xoá. */
    public boolean deleteInvoice(String invoiceNo) {
        Long ownerId = AuthUtil.currentUserId();
        Optional<EcusInvoiceEntity> opt = invoiceRepo.findByInvoiceNo(invoiceNo);
        if (opt.isEmpty()) return false;
        EcusInvoiceEntity inv = opt.get();
        if (!Objects.equals(inv.getOwnerId(), ownerId)) {
            throw new RuntimeException("Không có quyền xoá invoice của nhân viên khác");
        }
        // Xoá file storage
        if (inv.getPdfStoredPath() != null) {
            try {
                Path p = Path.of(inv.getPdfStoredPath());
                Path parent = p.getParent();
                if (Files.exists(p)) Files.delete(p);
                if (parent != null && Files.exists(parent) && Files.list(parent).count() == 0) {
                    Files.delete(parent);
                }
            } catch (IOException e) {
                log.warn("Xoá file {} lỗi: {}", inv.getPdfStoredPath(), e.getMessage());
            }
        }
        invoiceRepo.delete(inv);
        return true;
    }
}
