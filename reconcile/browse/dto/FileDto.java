package com.ddc.reconcile.browse.dto;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;

@Data
@Builder
public class FileDto {
    private Long id;
    private Long folderId;
    private String fileName;
    private String relativePath;
    private DocType docType;
    private long sizeBytes;
    private String ext;
    private boolean extracted; // da xu ly (co ExtractedDocument DONE) -> to mau xanh duong
    private Long uploaderId;
    private String uploaderName;   // dien o controller/service tu uploaderId
    private Instant uploadedAt;

    public static FileDto from(StoredFileEntity e) {
        String name = e.getFileName();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase() : "";
        return FileDto.builder()
                .id(e.getId())
                .folderId(e.getFolderId())
                .fileName(name)
                .relativePath(e.getRelativePath())
                .docType(e.getDocType())
                .sizeBytes(e.getSizeBytes())
                .ext(ext)
                .uploaderId(e.getUploaderId())
                .uploadedAt(e.getUploadedAt())
                .build();
    }
}
