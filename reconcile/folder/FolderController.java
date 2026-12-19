package com.ddc.reconcile.folder;

import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.folder.dto.CreateFolderRequest;
import com.ddc.reconcile.folder.dto.FolderDto;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/folders")
@RequiredArgsConstructor
public class FolderController {

    private final FolderService folderService;

    /** Folder goc cua 1 luong. ownerId: admin xem user khac. */
    @GetMapping("/root")
    public ApiResponse<FolderDto> root(@RequestParam FlowType flow,
                                       @RequestParam(required = false) Long ownerId) {
        return ApiResponse.ok(folderService.getFlowRootDto(flow, ownerId));
    }

    /** Liet ke folder con. parentId null = con cua flow root. */
    @GetMapping("/children")
    public ApiResponse<List<FolderDto>> children(@RequestParam FlowType flow,
                                                 @RequestParam(required = false) Long parentId) {
        return ApiResponse.ok(folderService.listChildren(flow, parentId));
    }

    /** Toan bo folder cua 1 luong (phang, de FE dung dung lam cay). */
    @GetMapping("/all")
    public ApiResponse<List<FolderDto>> all(@RequestParam FlowType flow) {
        return ApiResponse.ok(folderService.listAll(flow));
    }

    @PostMapping
    public ApiResponse<FolderDto> create(@Valid @RequestBody CreateFolderRequest req) {
        return ApiResponse.ok(folderService.create(req.getFlow(), req.getParentId(), req.getName()),
                "Da tao thu muc");
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        folderService.deleteFolder(id);
        return ApiResponse.ok(null, "Đã xóa thư mục");
    }
}
