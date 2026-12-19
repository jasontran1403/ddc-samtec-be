package com.ddc.reconcile.upload.dto;

import com.ddc.reconcile.common.enums.FlowType;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.util.List;

@Data
public class InitUploadRequest {

    @NotNull
    private FlowType flow;

    @NotEmpty
    private List<InitFileItem> files;

    @Data
    public static class InitFileItem {
        /** id phia client de map ket qua. */
        @NotNull
        private String clientId;

        @NotNull
        private String fileName;

        @NotNull
        private Long size;

        /**
         * Cach 1 (chon file + chon folder dich): dien targetFolderId.
         * Cach 2 (tha nguyen folder co cau truc): dien month/day/lot.
         * Chi dung 1 trong 2 cach cho moi file.
         */
        private Long targetFolderId;
        private String month; // MM.yyyy
        private String day;   // dd.MM
        private String lot;   // ten folder lo
    }
}
