package com.ddc.reconcile.upload.dto;

import com.ddc.reconcile.common.enums.DocType;
import lombok.Builder;
import lombok.Data;

import java.util.List;

@Data
@Builder
public class InitUploadResponse {
    private String batchId;
    private List<InitFileResult> files;

    @Data
    @Builder
    public static class InitFileResult {
        private String clientId;
        private String uploadId;
        private String fileName;
        private String targetRelativePath; // duong dan cuoi cung (ke ca ten file)
        private DocType docType;
        private long size;
    }
}
