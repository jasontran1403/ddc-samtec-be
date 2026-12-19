package com.ddc.reconcile.upload;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Mot phien upload (giu trong RAM cho den khi commit hoac abort). */
@Getter
@Setter
public class UploadBatch {
    private final String batchId;
    private final FlowType flow;
    private final Path stagingDir;
    private volatile Instant lastActivity = Instant.now();
    private final Map<String, FileSlot> slots = new ConcurrentHashMap<>();

    public UploadBatch(String batchId, FlowType flow, Path stagingDir) {
        this.batchId = batchId;
        this.flow = flow;
        this.stagingDir = stagingDir;
    }

    public void touch() {
        this.lastActivity = Instant.now();
    }

    @Data
    public static class FileSlot {
        private final String uploadId;
        private final String fileName;
        private final long expectedSize;
        private final DocType docType;
        private final Path stagingPath;

        // Cach dich: hoac folderId, hoac month/day/lot
        private final Long targetFolderId;
        private final String month;
        private final String day;
        private final String lot;

        private volatile long receivedBytes = 0;
        private volatile boolean completed = false;

        public boolean usesFolderId() {
            return targetFolderId != null;
        }
    }
}
