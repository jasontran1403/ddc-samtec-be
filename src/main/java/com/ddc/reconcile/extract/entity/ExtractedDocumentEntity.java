package com.ddc.reconcile.extract.entity;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** Ket qua trich xuat cua 1 file (tat ca field nam o ExtractedFieldEntity). */
@Entity
@Table(name = "extracted_documents",
        uniqueConstraints = @UniqueConstraint(columnNames = {"relative_path"}),
        indexes = {
                @Index(name = "idx_ed_folder", columnList = "folder_id"),
                @Index(name = "idx_ed_status", columnList = "status")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExtractedDocumentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "folder_id")
    private Long folderId; // folder lo

    @Column(name = "owner_id")
    private Long ownerId; // de thong ke theo user

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private FlowType flow;

    @Enumerated(EnumType.STRING)
    @Column(name = "doc_type", length = 24)
    private DocType docType;

    @Column(name = "file_name", nullable = false)
    private String fileName;

    @Column(name = "relative_path", nullable = false, length = 768)
    private String relativePath;

    /** POI hoac AI */
    @Column(length = 8)
    private String method;

    /** PENDING / PROCESSING / DONE / ERROR */
    @Column(length = 16)
    private String status;

    @Column(name = "error_msg", length = 1024)
    private String errorMsg;

    // De biet file co thay doi khong (tranh xu ly lai)
    @Column(name = "source_size")
    private long sourceSize;

    @Column(name = "source_mtime")
    private long sourceMtime;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @PreUpdate
    @PrePersist
    void touch() { updatedAt = Instant.now(); }
}
