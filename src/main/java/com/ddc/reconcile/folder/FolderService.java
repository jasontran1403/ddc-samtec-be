package com.ddc.reconcile.folder;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.folder.dto.FolderDto;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class FolderService {

    private final FolderRepository folderRepo;
    private final PathResolver paths;
    private final com.ddc.reconcile.declaration.repo.StoredFileRepository storedFileRepo;
    private final com.ddc.reconcile.extract.ExtractionResetService resetService;

    private static final Pattern MONTH_FMT = Pattern.compile("^\\d{2}\\.\\d{4}$"); // MM.yyyy
    private static final Pattern DAY_FMT = Pattern.compile("^\\d{2}\\.\\d{2}$");    // dd.MM

    /** Tien to luu tru rieng moi user: u<id>/... (vat ly & relativePath). */
    public static String userPrefix(Long ownerId) {
        return "u" + ownerId;
    }

    /** Dam bao folder goc cua luong cho USER HIEN TAI ton tai. */
    @Transactional
    public FolderEntity ensureFlowRoot(FlowType flow) {
        return ensureFlowRoot(flow, AuthUtil.currentUserId());
    }

    /** Tao thu muc goc luong cho 1 user cu the (dung luc dang ky, chua co SecurityContext). */
    @Transactional
    public FolderEntity ensureFlowRoot(FlowType flow, Long uid) {
        String rel = userPrefix(uid) + "/" + flow.folderName();
        return folderRepo.findByRelativePath(rel).orElseGet(() -> {
            try {
                Files.createDirectories(paths.resolveSafe(rel));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return folderRepo.save(FolderEntity.builder()
                    .name(flow.folderName())
                    .relativePath(rel)
                    .flow(flow)
                    .level(FolderLevel.FLOW_ROOT)
                    .parentId(null)
                    .ownerId(uid)
                    .build());
        });
    }

    @Transactional
    public List<FolderDto> listChildren(FlowType flow, Long parentId) {
        Long pid = parentId != null ? parentId : ensureFlowRoot(flow).getId();
        return folderRepo.findByParentIdOrderByNameAsc(pid).stream()
                .map(FolderDto::from)
                .collect(Collectors.toList());
    }

    @Transactional
    public FolderDto getFlowRootDto(FlowType flow) {
        return FolderDto.from(ensureFlowRoot(flow));
    }

    /** Folder goc cua 1 user cu the (admin xem user khac). */
    @Transactional
    public FolderDto getFlowRootDto(FlowType flow, Long ownerId) {
        Long me = AuthUtil.currentUserId();
        Long owner = (ownerId == null || ownerId.equals(me)) ? me : ownerId;
        if (!owner.equals(me) && !AuthUtil.isAdmin())
            throw ApiException.forbidden("Không có quyền xem dữ liệu người khác");
        return FolderDto.from(ensureFlowRoot(flow, owner));
    }

    @Transactional
    public List<FolderDto> listAll(FlowType flow) {
        Long uid = AuthUtil.currentUserId();
        return folderRepo.findByFlowAndOwnerIdOrderByRelativePathAsc(flow, uid).stream()
                .map(FolderDto::from).collect(Collectors.toList());
    }

    public FolderEntity get(Long id) {
        return folderRepo.findById(id)
                .orElseThrow(() -> ApiException.notFound("Khong tim thay folder id=" + id));
    }

    /** Lay folder va kiem tra quyen so huu (admin qua het). */
    public FolderEntity getOwned(Long id) {
        FolderEntity f = get(id);
        if (!AuthUtil.isAdmin() && !AuthUtil.currentUserId().equals(f.getOwnerId())) {
            throw ApiException.forbidden("Không có quyền với thư mục này");
        }
        return f;
    }

    /** Tao folder moi (user tu nhap ten). Level tu dong suy ra tu parent. */
    @Transactional
    public FolderDto create(FlowType flow, Long parentId, String rawName) {
        String name = sanitize(rawName);
        FolderEntity parent = parentId == null ? ensureFlowRoot(flow) : getOwned(parentId);
        if (parent.getFlow() != flow) throw ApiException.badRequest("Folder cha khong thuoc luong " + flow);

        // User CHI duoc tao folder Thang (MM.yyyy) o goc. Ngay/Lo do upload tu tao.
        if (parent.getLevel() != FolderLevel.FLOW_ROOT)
            throw ApiException.badRequest("Chỉ được tạo thư mục Tháng (MM.yyyy) ở gốc. Ngày/Lô sẽ tự tạo khi upload.");

        FolderLevel childLevel = nextLevel(parent.getLevel());
        validateName(childLevel, name);

        String rel = parent.getRelativePath() + "/" + name;
        if (folderRepo.existsByRelativePath(rel)) throw ApiException.conflict("Folder da ton tai: " + name);
        try {
            Files.createDirectories(paths.resolveSafe(rel));
        } catch (IOException e) {
            throw new RuntimeException("Khong tao duoc thu muc: " + e.getMessage(), e);
        }
        FolderEntity saved = folderRepo.save(FolderEntity.builder()
                .name(name).relativePath(rel).flow(flow)
                .level(childLevel).parentId(parent.getId())
                .ownerId(parent.getOwnerId())
                .build());
        return FolderDto.from(saved);
    }

    /**
     * Xoa 1 folder (Thang/Ngay/Lo) cua user + toan bo folder con + file + du lieu trich xuat/doi chieu.
     * KHONG cho xoa folder goc (Nhap-khau/Xuat-khau).
     */
    @Transactional
    public void deleteFolder(Long id) {
        FolderEntity target = getOwned(id);
        if (target.getLevel() == FolderLevel.FLOW_ROOT)
            throw ApiException.badRequest("Không thể xóa thư mục gốc (Nhập-khẩu / Xuất-khẩu).");

        String prefix = target.getRelativePath() + "/";
        List<FolderEntity> all = folderRepo
                .findByFlowAndOwnerIdOrderByRelativePathAsc(target.getFlow(), target.getOwnerId()).stream()
                .filter(f -> f.getRelativePath().equals(target.getRelativePath())
                        || f.getRelativePath().startsWith(prefix))
                .toList();

        // Xoa file + du lieu trich xuat/doi chieu cua tung file
        for (FolderEntity f : all) {
            for (StoredFileEntity sf : storedFileRepo.findByFolderIdOrderByFileNameAsc(f.getId())) {
                try { resetService.resetFile(sf.getRelativePath()); } catch (Exception ignored) {}
                storedFileRepo.delete(sf);
            }
        }
        folderRepo.deleteAll(all);

        // Xoa thu muc vat ly (de quy)
        try {
            java.nio.file.Path dir = paths.resolveSafe(target.getRelativePath());
            if (Files.exists(dir)) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
                }
            }
        } catch (Exception e) {
            log.warn("Xoa thu muc vat ly {} loi: {}", target.getRelativePath(), e.getMessage());
        }
        log.info("Da xoa folder {} ({} thu muc con)", target.getRelativePath(), all.size());
    }

    /** Tim/tao chuoi thang/ngay/lo cho USER HIEN TAI, tra ve folder LO. */
    @Transactional
    public FolderEntity ensureLotPath(FlowType flow, String month, String day, String lot) {
        validateName(FolderLevel.MONTH, month);
        validateName(FolderLevel.DAY, day);
        FolderEntity root = ensureFlowRoot(flow);
        FolderEntity m = ensureChild(flow, root, FolderLevel.MONTH, sanitize(month));
        FolderEntity d = ensureChild(flow, m, FolderLevel.DAY, sanitize(day));
        return ensureChild(flow, d, FolderLevel.LOT, sanitize(lot));
    }

    private FolderEntity ensureChild(FlowType flow, FolderEntity parent, FolderLevel level, String name) {
        String rel = parent.getRelativePath() + "/" + name;
        return folderRepo.findByRelativePath(rel).orElseGet(() -> {
            try {
                Files.createDirectories(paths.resolveSafe(rel));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return folderRepo.save(FolderEntity.builder()
                    .name(name).relativePath(rel).flow(flow)
                    .level(level).parentId(parent.getId())
                    .ownerId(parent.getOwnerId())
                    .build());
        });
    }

    private FolderLevel nextLevel(FolderLevel parent) {
        return switch (parent) {
            case FLOW_ROOT -> FolderLevel.MONTH;
            case MONTH -> FolderLevel.DAY;
            case DAY -> FolderLevel.LOT;
            case LOT -> throw ApiException.badRequest("Khong the tao thu muc con trong folder lo (chi chua file).");
        };
    }

    private void validateName(FolderLevel level, String name) {
        if (level == FolderLevel.MONTH && !MONTH_FMT.matcher(name).matches())
            throw ApiException.badRequest("Ten thang phai dang MM.yyyy (vd 12.2026)");
        if (level == FolderLevel.DAY && !DAY_FMT.matcher(name).matches())
            throw ApiException.badRequest("Ten ngay phai dang dd.MM (vd 04.12)");
    }

    private String sanitize(String name) {
        String n = name.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (n.isBlank()) throw ApiException.badRequest("Ten folder khong hop le");
        return n;
    }
}
