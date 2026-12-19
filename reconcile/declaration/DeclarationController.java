package com.ddc.reconcile.declaration;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.auth.UserLookup;
import com.ddc.reconcile.browse.dto.FileDto;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.extract.ReconcileService;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Bang theo tung folder LO. Moi lo 1 dong:
 *  - co to khai (ToKhaiHQ...) -> tra file
 *  - khong co -> declaration = null (FE hien "Thieu file to khai hai quan")
 */
@RestController
@RequestMapping("/api/declarations")
@RequiredArgsConstructor
public class DeclarationController {

    private final FolderRepository folderRepo;
    private final StoredFileRepository storedFileRepo;
    private final ReconcileService reconcileService;
    private final UserLookup userLookup;

    @GetMapping
    public ApiResponse<List<DeclarationRow>> list(@RequestParam FlowType flow,
                                                  @RequestParam(required = false, defaultValue = "") String q) {
        String kw = q.trim().toLowerCase();
        List<FolderEntity> lots = folderRepo.findByFlowAndLevelOrderByNameAsc(flow, FolderLevel.LOT);

        List<DeclarationRow> rows = new ArrayList<>();
        for (FolderEntity lot : lots) {
            boolean lotMatch = kw.isEmpty() || lot.getName().toLowerCase().contains(kw);
            boolean owned = AuthUtil.isAdmin()
                    || (lot.getOwnerId() != null && lot.getOwnerId().equals(AuthUtil.currentUserId()));

            // 1 lo co the co NHIEU to khai -> moi to khai 1 dong
            List<StoredFileEntity> decls = storedFileRepo.findByFolderIdOrderByFileNameAsc(lot.getId()).stream()
                    .filter(f -> f.getDocType() == DocType.DECLARATION)
                    .toList();

            if (decls.isEmpty()) {
                if (!lotMatch) continue;
                rows.add(new DeclarationRow(lot.getId(), lot.getName(), lot.getRelativePath(),
                        null, null, null, owned)); // thieu to khai
                continue;
            }

            for (StoredFileEntity decl : decls) {
                if (!kw.isEmpty() && !lotMatch && !decl.getFileName().toLowerCase().contains(kw)) continue;

                String recColor = null;
                Integer recBad = null;
                int bad = reconcileService.headerBadCount(lot.getId(), decl.getRelativePath());
                // Data cu truoc khi co cot declFile (null) -> lo 1 to khai van to mau dung.
                if (bad < 0 && decls.size() == 1) bad = reconcileService.headerBadCount(lot.getId(), null);
                if (bad >= 0) { recBad = bad; recColor = bad == 0 ? "green" : bad <= 2 ? "amber" : "red"; }

                FileDto declDto = FileDto.from(decl);
                declDto.setUploaderName(userLookup.name(decl.getUploaderId()));
                rows.add(new DeclarationRow(lot.getId(), lot.getName(), lot.getRelativePath(),
                        declDto, recColor, recBad, owned));
            }
        }

        rows.sort(Comparator.comparing(DeclarationRow::getFolderPath)
                .thenComparing(r -> r.getDeclaration() == null ? "" : r.getDeclaration().getFileName()));
        return ApiResponse.ok(rows);
    }
}
