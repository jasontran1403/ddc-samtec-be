package com.ddc.reconcile.browse.dto;

import com.ddc.reconcile.folder.dto.FolderDto;
import lombok.Builder;
import lombok.Data;

import java.util.List;

/** Noi dung 1 thu muc: folder con + file ben trong (panel phai). */
@Data
@Builder
public class FolderContent {
    private FolderDto folder;
    private List<FolderDto> subFolders;
    private List<FileDto> files;
}
