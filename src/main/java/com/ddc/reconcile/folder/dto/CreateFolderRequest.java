package com.ddc.reconcile.folder.dto;

import com.ddc.reconcile.common.enums.FlowType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class CreateFolderRequest {
    @NotNull
    private FlowType flow;

    /** null = tao ngay duoi FLOW_ROOT (thu muc thang). */
    private Long parentId;

    @NotBlank
    private String name;
}
