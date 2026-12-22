package com.ddc.reconcile.browse;

import com.ddc.reconcile.browse.dto.FileDto;
import com.ddc.reconcile.browse.dto.FolderContent;
import com.ddc.reconcile.browse.dto.FolderNode;
import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.auth.UserLookup;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.browse.dto.SearchResult;
import com.ddc.reconcile.extract.ExtractionResetService;
import com.ddc.reconcile.extract.Normalizer;
import com.ddc.reconcile.extract.entity.ExtractedDocumentEntity;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.folder.FolderService;
import com.ddc.reconcile.folder.dto.FolderDto;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.repo.FolderRepository;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BrowseService {

    private final FolderRepository folderRepo;
    private final StoredFileRepository storedFileRepo;
    private final FolderService folderService;
    private final ExtractedDocumentRepository extractedDocRepo;
    private final ExtractionResetService resetService;
    private final PathResolver paths;
    private final UserLookup userLookup;

    /** Chu so huu du lieu can xem: mac dinh la minh; admin co the xem user khac. */
    private Long effectiveOwner(Long requested) {
        Long me = AuthUtil.currentUserId();
        if (requested == null || requested.equals(me)) return me;
        if (!AuthUtil.isAdmin()) throw ApiException.forbidden("Không có quyền xem dữ liệu người khác");
        return requested;
    }

    /** Cay thu muc day du cua 1 luong (tru flow root). ownerId: admin xem user khac. */
    @Transactional
    public List<FolderNode> tree(FlowType flow, Long ownerId) {
        Long uid = effectiveOwner(ownerId);
        List<FolderEntity> all = folderRepo.findByFlowAndOwnerIdOrderByRelativePathAsc(flow, uid);
        Map<Long, FolderNode> nodeById = new LinkedHashMap<>();
        FolderEntity root = folderService.ensureFlowRoot(flow, uid);

        for (FolderEntity f : all) {
            nodeById.put(f.getId(), FolderNode.builder()
                    .id(f.getId())
                    .name(f.getName())
                    .relativePath(f.getRelativePath())
                    .level(f.getLevel())
                    .fileCount(storedFileRepo.findByFolderIdOrderByFileNameAsc(f.getId()).size())
                    .build());
        }

        List<FolderNode> roots = new ArrayList<>();
        for (FolderEntity f : all) {
            if (f.getId().equals(root.getId())) continue; // bo flow root
            FolderNode node = nodeById.get(f.getId());
            if (f.getParentId() != null && !f.getParentId().equals(root.getId())
                    && nodeById.containsKey(f.getParentId())) {
                nodeById.get(f.getParentId()).getChildren().add(node);
            } else {
                roots.add(node); // con truc tiep cua flow root (thu muc thang)
            }
        }
        return roots;
    }

    @Transactional
    public FolderContent content(Long folderId) {
        FolderEntity folder = folderService.getOwned(folderId);
        List<FolderDto> subs = folderRepo.findByParentIdOrderByNameAsc(folderId)
                .stream().map(FolderDto::from).collect(Collectors.toList());
        Set<String> doneePaths = extractedDocRepo.findByFolderId(folderId).stream()
                .filter(d -> "DONE".equals(d.getStatus()))
                .map(ExtractedDocumentEntity::getRelativePath)
                .collect(Collectors.toSet());
        var stored = storedFileRepo.findByFolderIdOrderByFileNameAsc(folderId);
        Map<Long, String> uploaders = userLookup.names(stored.stream()
                .map(StoredFileEntity::getUploaderId).filter(java.util.Objects::nonNull).collect(Collectors.toSet()));
        List<FileDto> files = stored.stream().map(e -> {
            FileDto dto = FileDto.from(e);
            dto.setExtracted(doneePaths.contains(e.getRelativePath()));
            dto.setUploaderName(uploaders.get(e.getUploaderId()));
            return dto;
        }).collect(Collectors.toList());
        return FolderContent.builder()
                .folder(FolderDto.from(folder))
                .subFolders(subs)
                .files(files)
                .build();
    }

    /** Xoa 1 file: data xu ly + ban ghi DB + file tren o dia. Chi chu so huu (hoac admin). */
    @Transactional
    public void deleteFile(String relativePath) {
        var sf = storedFileRepo.findByRelativePath(relativePath).orElse(null);
        if (sf != null && !AuthUtil.isAdmin()
                && !AuthUtil.currentUserId().equals(sf.getOwnerId())) {
            throw ApiException.forbidden("Không có quyền xóa file của người khác");
        }
        resetService.resetFile(relativePath); // xoa data xu ly + reconcile (neu co)
        if (sf != null) storedFileRepo.delete(sf);
        try {
            Files.deleteIfExists(paths.resolveSafe(relativePath));
        } catch (Exception e) {
            throw ApiException.badRequest("Không xóa được file trên ổ đĩa: " + e.getMessage());
        }
    }

    /** Tim theo ten thu muc/ten file; tra ve id thu muc can mo + id folder trung ten + file trung ten. */
    @Transactional
    public SearchResult search(FlowType flow, String q, Long ownerId) {
        String kw = q == null ? "" : q.trim();
        if (kw.isEmpty()) return new SearchResult(List.of(), List.of(), List.of());
        String nq = Normalizer.norm(kw);
        Long uid = effectiveOwner(ownerId);

        List<FolderEntity> folders = folderRepo.findByFlowAndOwnerIdOrderByRelativePathAsc(flow, uid);
        Map<Long, FolderEntity> byId = new HashMap<>();
        for (FolderEntity f : folders) byId.put(f.getId(), f);
        FolderEntity root = folderService.ensureFlowRoot(flow, uid);

        Set<Long> expand = new LinkedHashSet<>();
        List<Long> folderHits = new ArrayList<>();
        for (FolderEntity f : folders) {
            if (f.getId().equals(root.getId())) continue;
            if (Normalizer.norm(f.getName()).contains(nq)) {
                folderHits.add(f.getId());
                addAncestors(f.getParentId(), byId, root.getId(), expand);
            }
        }

        List<SearchResult.FileHit> fileHits = new ArrayList<>();
        for (StoredFileEntity sf : storedFileRepo
                .findByFlowAndOwnerIdAndFileNameContainingIgnoreCaseOrderByFileNameAsc(flow, uid, kw)) {
            fileHits.add(new SearchResult.FileHit(sf.getFolderId(), sf.getRelativePath(), sf.getFileName()));
            expand.add(sf.getFolderId()); // mo folder chua file
            addAncestors(sf.getFolderId(), byId, root.getId(), expand);
        }
        return new SearchResult(new ArrayList<>(expand), folderHits, fileHits);
    }

    private void addAncestors(Long id, Map<Long, FolderEntity> byId, Long rootId, Set<Long> out) {
        while (id != null && !id.equals(rootId)) {
            out.add(id);
            FolderEntity f = byId.get(id);
            id = f == null ? null : f.getParentId();
        }
    }
}
