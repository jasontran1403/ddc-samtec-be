package com.ddc.reconcile.extract;

import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.extract.repo.ExtractedFieldRepository;
import com.ddc.reconcile.extract.repo.ReconcileResultRepository;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Xoa DATA DA XU LY (ExtractedDocument/Field + ReconcileResult). KHONG dong vao file goc.
 * Sau khi xoa, lan "Xu ly data" tiep theo se trich xuat lai (isUpToDate tra false).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExtractionResetService {

    private final ExtractedDocumentRepository docRepo;
    private final ExtractedFieldRepository fieldRepo;
    private final ReconcileResultRepository resultRepo;
    private final FolderRepository folderRepo;

    /** Xoa data xu ly cua 1 file (theo relativePath). Tra ve true neu co data de xoa. */
    @Transactional
    public boolean resetFile(String relativePath) {
        ExtractedDocumentEntity d = docRepo.findByRelativePath(relativePath).orElse(null);
        if (d == null) return false;
        Long lotId = d.getFolderId();
        fieldRepo.deleteByDocumentId(d.getId());
        docRepo.delete(d);
        resultRepo.deleteByFolderId(lotId); // doi chieu cua lo khong con dung -> xoa, se chay lai
        log.info("Reset data file {} (lo {})", relativePath, lotId);
        return true;
    }

    /** Xoa data xu ly cua toan bo folder (de quy xuong cac lo ben trong). Tra ve so file da xoa. */
    @Transactional
    public int resetFolder(Long folderId) {
        int n = 0;
        for (Long lotId : collectLotIds(folderId)) {
            for (ExtractedDocumentEntity d : docRepo.findByFolderId(lotId)) {
                fieldRepo.deleteByDocumentId(d.getId());
                docRepo.delete(d);
                n++;
            }
            resultRepo.deleteByFolderId(lotId);
        }
        log.info("Reset data folder {} -> {} file", folderId, n);
        return n;
    }

    private List<Long> collectLotIds(Long rootId) {
        List<Long> lots = new ArrayList<>();
        Deque<Long> stack = new ArrayDeque<>();
        stack.push(rootId);
        while (!stack.isEmpty()) {
            Long id = stack.pop();
            FolderEntity f = folderRepo.findById(id).orElse(null);
            if (f == null) continue;
            if (f.getLevel() == FolderLevel.LOT) lots.add(id);
            else for (FolderEntity c : folderRepo.findByParentIdOrderByNameAsc(id)) stack.push(c.getId());
        }
        return lots;
    }
}
