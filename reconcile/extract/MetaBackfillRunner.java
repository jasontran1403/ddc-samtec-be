package com.ddc.reconcile.extract;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import com.ddc.reconcile.extract.entity.ExtractedFieldEntity;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.extract.repo.ExtractedFieldRepository;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Luc khoi dong: trich POI (mien phi) cac to khai .xlsx CHUA co thong tin
 * (ten khach hang / so to khai / ngay dang ky) de bao cao lay duoc ngay, khong cho doi chieu.
 * Chay 1 lan, bo qua to khai da co meta -> cac lan khoi dong sau khong lam lai.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MetaBackfillRunner implements ApplicationRunner {

    private final StoredFileRepository storedFileRepo;
    private final ExtractedDocumentRepository docRepo;
    private final ExtractedFieldRepository fieldRepo;
    private final ExtractionService extraction;
    private final PathResolver paths;

    @Override
    public void run(ApplicationArguments args) {
        Thread t = new Thread(this::backfill, "meta-backfill");
        t.setDaemon(true);
        t.start();
    }

    private void backfill() {
        try {
            List<StoredFileEntity> decls = new ArrayList<>();
            decls.addAll(storedFileRepo.findByFlowAndDocTypeOrderByFileNameAsc(FlowType.IMPORT, DocType.DECLARATION));
            decls.addAll(storedFileRepo.findByFlowAndDocTypeOrderByFileNameAsc(FlowType.EXPORT, DocType.DECLARATION));
            int done = 0;
            for (StoredFileEntity f : decls) {
                try {
                    String ext = ExtractionService.ext(f.getFileName());
                    if (!ExtractionService.POI_EXTS.contains(ext)) continue;
                    if (hasMeta(f.getRelativePath())) continue; // da co -> bo qua
                    Path abs = paths.resolveSafe(f.getRelativePath());
                    if (!Files.exists(abs)) continue;
                    long sz = Files.size(abs), mt = Files.getLastModifiedTime(abs).toMillis();
                    extraction.processPoi(f, abs, sz, mt);
                    done++;
                } catch (Exception ex) {
                    log.warn("Backfill meta {} loi: {}", f.getFileName(), ex.getMessage());
                }
            }
            if (done > 0) log.info("Backfill meta to khai: da xu ly {} tep", done);
        } catch (Exception e) {
            log.warn("Backfill meta loi: {}", e.getMessage());
        }
    }

    private boolean hasMeta(String relativePath) {
        ExtractedDocumentEntity doc = docRepo.findByRelativePath(relativePath).orElse(null);
        if (doc == null) return false;
        for (ExtractedFieldEntity f : fieldRepo.findByDocumentId(doc.getId()))
            if (FieldCatalog.META_DECL_DATE.equals(f.getFieldKey())
                    || FieldCatalog.META_CUSTOMER.equals(f.getFieldKey())) return true;
        return false;
    }
}
