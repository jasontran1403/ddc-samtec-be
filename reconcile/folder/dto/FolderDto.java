package com.ddc.reconcile.folder.dto;

import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.folder.entity.FolderLevel;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class FolderDto {
    private Long id;
    private String name;
    private String relativePath;
    private FlowType flow;
    private FolderLevel level;
    private Long parentId;

    public static FolderDto from(FolderEntity e) {
        return FolderDto.builder()
                .id(e.getId())
                .name(e.getName())
                .relativePath(e.getRelativePath())
                .flow(e.getFlow())
                .level(e.getLevel())
                .parentId(e.getParentId())
                .build();
    }
}
