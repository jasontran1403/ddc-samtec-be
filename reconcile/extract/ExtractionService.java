package com.ddc.reconcile.extract;

import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import com.ddc.reconcile.extract.entity.ExtractedFieldEntity;
import com.ddc.reconcile.extract.poi.PoiExtractor;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.extract.repo.ExtractedFieldRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class ExtractionService {

    private final ExtractedDocumentRepository docRepo;
    private final ExtractedFieldRepository fieldRepo;
    private final PoiExtractor poi;

    /** Dinh dang doc bang POI (to khai Excel). */
    public static final Set<String> POI_EXTS = Set.of("xlsx", "xls", "xlsm", "xlsb");

    public static String ext(String name) {
        int d = name.lastIndexOf('.');
        return d >= 0 ? name.substring(d + 1).toLowerCase() : "";
    }

    /** Da trich xuat & file khong doi -> bo qua. */
    @Transactional(readOnly = true)
    public boolean isUpToDate(StoredFileEntity f, long size, long mtime) {
        return docRepo.findByRelativePath(f.getRelativePath())
                .map(d -> "DONE".equals(d.getStatus()) && d.getSourceSize() == size && d.getSourceMtime() == mtime)
                .orElse(false);
    }

    /** Trich xuat to khai bang POI (Excel mau co dinh) - mien phi, chinh xac. */
    @Transactional
    public void processPoi(StoredFileEntity f, Path abs, long size, long mtime) {
        ExtractedDocumentEntity doc = upsert(f, size, mtime, "POI");
        try {
            List<ExtractedValue> values = poi.extract(abs, ext(f.getFileName()));
            persist(doc, values);
            doc.setStatus("DONE");
            doc.setErrorMsg(null);
        } catch (Exception e) {
            doc.setStatus("ERROR");
            doc.setErrorMsg(e.getMessage());
            log.warn("POI extract loi {}: {}", f.getFileName(), e.getMessage());
        }
        docRepo.save(doc);
    }

    /** Luu ket qua AI cho 1 PDF. */
    @Transactional
    public void saveAiResult(StoredFileEntity f, long size, long mtime, List<ExtractedValue> values, String error) {
        // Neu da co data DONE & file khong doi (vd da xu ly dong bo truoc do) -> KHONG ghi de
        // (tranh batch chay sau ghi de ket qua da co).
        if (error == null && isUpToDate(f, size, mtime)) {
            log.info("Bo qua ghi de (da co data): {}", f.getFileName());
            return;
        }
        ExtractedDocumentEntity doc = upsert(f, size, mtime, "AI");
        if (error != null) {
            doc.setStatus("ERROR");
            doc.setErrorMsg(error);
        } else {
            persist(doc, values);
            doc.setStatus("DONE");
            doc.setErrorMsg(null);
        }
        docRepo.save(doc);
    }

    /** Danh dau PDF dang cho AI. */
    @Transactional
    public ExtractedDocumentEntity markPending(StoredFileEntity f, long size, long mtime) {
        ExtractedDocumentEntity doc = upsert(f, size, mtime, "AI");
        doc.setStatus("PROCESSING");
        return docRepo.save(doc);
    }

    private ExtractedDocumentEntity upsert(StoredFileEntity f, long size, long mtime, String method) {
        ExtractedDocumentEntity doc = docRepo.findByRelativePath(f.getRelativePath())
                .orElseGet(ExtractedDocumentEntity::new);
        doc.setFolderId(f.getFolderId());
        doc.setOwnerId(f.getOwnerId());
        doc.setFlow(f.getFlow());
        doc.setDocType(f.getDocType());
        doc.setFileName(f.getFileName());
        doc.setRelativePath(f.getRelativePath());
        doc.setSourceSize(size);
        doc.setSourceMtime(mtime);
        doc.setMethod(method);
        return doc;
    }

    private void persist(ExtractedDocumentEntity doc, List<ExtractedValue> values) {
        if (doc.getId() != null) fieldRepo.deleteByDocumentId(doc.getId());
        ExtractedDocumentEntity saved = docRepo.save(doc); // dam bao co id
        for (ExtractedValue v : values) {
            if (v.getValue() == null || v.getValue().isBlank()) continue;
            String norm = FieldCatalog.isNumeric(v.getFieldKey())
                    ? Normalizer.normNumber(v.getValue()) : Normalizer.norm(v.getValue());
            fieldRepo.save(ExtractedFieldEntity.builder()
                    .documentId(saved.getId())
                    .fieldKey(v.getFieldKey())
                    .lineIndex(v.getLineIndex())
                    .value(v.getValue())
                    .normValue(norm)
                    .locType(v.getLocType())
                    .cellRef(v.getCellRef())
                    .page(v.getPage())
                    .bx(v.getBx()).by(v.getBy()).bw(v.getBw()).bh(v.getBh())
                    .build());
        }
    }
}
