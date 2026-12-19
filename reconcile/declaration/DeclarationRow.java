package com.ddc.reconcile.declaration;

import com.ddc.reconcile.browse.dto.FileDto;
import lombok.AllArgsConstructor;
import lombok.Data;

/** 1 dong trong bang: ung voi 1 folder lo. declaration = null -> thieu to khai. */
@Data
@AllArgsConstructor
public class DeclarationRow {
    private Long folderId;
    private String folderName;
    private String folderPath;
    private FileDto declaration;
    private String recColor; // null=chua doi chieu, green/amber/red
    private Integer recBad;  // so field header sai (trong 7); null neu chua doi chieu
    private boolean owned;   // lo cua user hien tai (hoac admin) -> duoc "Doi chieu lai"
}
