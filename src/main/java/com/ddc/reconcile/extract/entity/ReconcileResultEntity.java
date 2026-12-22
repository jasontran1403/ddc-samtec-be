package com.ddc.reconcile.extract.entity;

import jakarta.persistence.*;
import lombok.*;

/**
 * Ket qua doi chieu 1 field cua to khai voi cac file nguon cung lo.
 * status: MATCH (dung) / MISMATCH (sai) / MISSING (thieu nguon).
 */
@Entity
@Table(name = "reconcile_results",
        indexes = @Index(name = "idx_rr_folder", columnList = "folder_id"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReconcileResultEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "folder_id", nullable = false)
    private Long folderId;

    /** To khai nao (relativePath) - 1 lo co the co nhieu to khai. */
    @Column(name = "decl_file", length = 512)
    private String declFile;

    @Column(name = "field_key", nullable = false, length = 64)
    private String fieldKey;

    @Column(name = "line_index")
    private Integer lineIndex;

    @Column(length = 16)
    private String status;

    @Column(name = "tokhai_value", length = 2048)
    private String tokhaiValue;

    @Column(name = "source_doc_type", length = 24)
    private String sourceDocType;

    @Column(name = "source_value", length = 2048)
    private String sourceValue;

    @Column(name = "source_file_name")
    private String sourceFileName;

    /** Ghi chu them cho tooltip (vd: khop theo TONG cac to khai). Null = khong co. */
    @Column(name = "note", length = 512)
    private String note;
}
