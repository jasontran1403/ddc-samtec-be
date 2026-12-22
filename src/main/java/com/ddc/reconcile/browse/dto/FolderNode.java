package com.ddc.reconcile.browse.dto;

import com.ddc.reconcile.folder.entity.FolderLevel;
import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 1 node trong cay thu muc (co children) cho panel trai. */
@Data
@Builder
public class FolderNode {
    private Long id;
    private String name;
    private String relativePath;
    private FolderLevel level;
    @Builder.Default
    private List<FolderNode> children = new ArrayList<>();
    private int fileCount;
}
