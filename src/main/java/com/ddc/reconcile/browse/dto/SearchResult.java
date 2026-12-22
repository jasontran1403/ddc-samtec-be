package com.ddc.reconcile.browse.dto;

import java.util.List;

/** Ket qua tim kiem trong cay thu muc. */
public record SearchResult(
        List<Long> expandIds,          // cac folder can mo (de lo ra ket qua)
        List<Long> folderHitIds,       // folder trung ten keyword -> highlight
        List<FileHit> files            // file trung ten keyword -> highlight
) {
    public record FileHit(Long folderId, String relativePath, String fileName) {}
}
