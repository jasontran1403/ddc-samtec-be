package com.ddc.reconcile.extract;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.extract.entity.ReconcileResultEntity;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/reconcile")
@RequiredArgsConstructor
public class ReconcileController {

    private final ReconcileService reconcileService;
    private final ProcessingQueueService queue;
    private final FolderRepository folderRepo;
    private final ExtractionResetService resetService;
    private final LotProgressService lotProgress;
    private final ReconcileProperties reconcileProps;

    /** Feature D: cau hinh retry cho FE (toggle auto-retry + so vong toi da). */
    @GetMapping("/config")
    public ApiResponse<Map<String, Object>> config() {
        return ApiResponse.ok(Map.of(
                "autoRetry", reconcileProps.isAutoRetry(),
                "maxRetries", reconcileProps.getMaxRetries()));
    }

    /** Tien trinh doi chieu dong bo 1 lo (frontend poll trong khi cho /run). */
    @GetMapping("/progress")
    public ApiResponse<LotProgressService.Progress> progress(@RequestParam Long folderId) {
        return ApiResponse.ok(lotProgress.get(folderId));
    }

    /** Ket qua doi chieu cua 1 lo (de highlight khi preview to khai). */
    @GetMapping
    public ApiResponse<List<ReconcileResultEntity>> results(@RequestParam Long folderId) {
        return ApiResponse.ok(reconcileService.results(folderId));
    }

    /**
     * Dam bao co ket qua doi chieu: neu da co -> tra luon (computed=false);
     * neu chua -> goi AI DONG BO xu ly ngay roi tra (computed=true).
     */
    /** Toa do field nguon de highlight nguoc (ke ca PDF scan). */
    @GetMapping("/source-fields")
    public ApiResponse<List<SourceFieldDto>> sourceFields(@RequestParam Long folderId) {
        return ApiResponse.ok(reconcileService.sourceFields(folderId));
    }

    /** Toa do O (cellRef) cua to khai -> highlight theo O (SheetPreview). */
    @GetMapping("/decl-fields")
    public ApiResponse<List<DeclFieldDto>> declFields(@RequestParam Long folderId) {
        return ApiResponse.ok(reconcileService.declFields(folderId));
    }

    @PostMapping("/ensure")
    public ApiResponse<Map<String, Object>> ensure(@RequestParam Long folderId) {
        List<ReconcileResultEntity> existing = reconcileService.results(folderId);
        boolean computed = false;
        if (existing.isEmpty()) {
            queue.processLotSync(folderId);
            existing = reconcileService.results(folderId);
            computed = true;
        }
        return ApiResponse.ok(Map.of("results", existing, "computed", computed));
    }

    /**
     * Doi chieu LAI 1 lo (nut "Đối chiếu lại" o bang to khai):
     * xoa data da xu ly + ket qua doi chieu cua lo, roi xu ly lai (trich xuat + doi chieu).
     * Chi chu so huu lo (hoac admin) moi duoc chay.
     */
    @PostMapping("/redo")
    public ApiResponse<Map<String, Object>> redo(@RequestParam Long folderId) {
        FolderEntity lot = folderRepo.findById(folderId)
                .filter(f -> f.getLevel() == FolderLevel.LOT)
                .orElseThrow(() -> ApiException.badRequest("Không phải folder lô."));
        if (!AuthUtil.isAdmin() && !AuthUtil.currentUserId().equals(lot.getOwnerId()))
            throw ApiException.forbidden("Chỉ được đối chiếu lại lô của bạn.");
        // Feature C: lo dang trong batch -> KHONG gui doi chieu trung, de FE cho ket qua batch.
        if (queue.isLotInBatch(folderId))
            return ApiResponse.ok(Map.of("inBatch", true), "Lô đang được đối chiếu trong batch, vui lòng đợi.");
        resetService.resetFolder(folderId);  // xoa extraction + reconcile cua lo
        queue.processLotSync(folderId);       // trich xuat lai + doi chieu
        return ApiResponse.ok(Map.of("results", reconcileService.results(folderId)), "Đã đối chiếu lại");
    }

    /**
     * Doi chieu 1 LO (nut "Đối chiếu" o header lo): trich xuat (neu chua) + doi chieu TAT CA to khai.
     * Luon chay lai doi chieu de set declFile -> mau dong hien dung (ke ca data cu declFile=null).
     * File da trich xuat se khong goi AI lai (khong ton token).
     */
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run(@RequestParam Long folderId) {
        FolderEntity lot = folderRepo.findById(folderId)
                .filter(f -> f.getLevel() == FolderLevel.LOT)
                .orElseThrow(() -> ApiException.badRequest("Không phải folder lô."));
        if (!AuthUtil.isAdmin() && !AuthUtil.currentUserId().equals(lot.getOwnerId()))
            throw ApiException.forbidden("Chỉ được đối chiếu lô của bạn.");
        // Feature C: lo dang trong batch -> KHONG gui doi chieu trung, de FE cho ket qua batch.
        if (queue.isLotInBatch(folderId))
            return ApiResponse.ok(Map.of("inBatch", true), "Lô đang được đối chiếu trong batch, vui lòng đợi.");
        queue.processLotSync(folderId);
        return ApiResponse.ok(Map.of("results", reconcileService.results(folderId)), "Đã đối chiếu");
    }

    /** Chay lai doi chieu toan bo lo (nut "Doi chieu"). */
    @PostMapping("/run-all")
    public ApiResponse<Map<String, Object>> runAll() {
        int n = 0;
        for (FlowType flow : FlowType.values()) {
            for (FolderEntity lot : folderRepo.findByFlowAndLevelOrderByNameAsc(flow, FolderLevel.LOT)) {
                reconcileService.reconcile(lot.getId());
                n++;
            }
        }
        return ApiResponse.ok(Map.of("lots", n), "Đã đối chiếu " + n + " lô");
    }
}
