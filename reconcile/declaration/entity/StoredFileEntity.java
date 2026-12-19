package com.ddc.reconcile.declaration.entity;

import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Metadata cua 1 file da duoc luu thanh cong (sau commit).
 * File vat ly nam tren Desktop; ban ghi nay de liet ke / tim kiem / bang to khai.
 */
@Entity
@Table(name = "stored_files",
        uniqueConstraints = @UniqueConstraint(columnNames = {"relative_path"}),
        indexes = {
                @Index(name = "idx_file_folder", columnList = "folder_id"),
                @Index(name = "idx_file_flow_type", columnList = "flow,doc_type"),
                @Index(name = "idx_file_name", columnList = "file_name")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class StoredFileEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "folder_id")
    private Long folderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private FlowType flow;

    @Enumerated(EnumType.STRING)
    @Column(name = "doc_type", nullable = false, length = 24)
    private DocType docType;

    @Column(name = "file_name", nullable = false)
    private String fileName;

    // length 768 de unique index khong vuot gioi han 3072 byte cua MySQL (utf8mb4)
    @Column(name = "relative_path", nullable = false, length = 768)
    private String relativePath;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    /** Chu so huu (= nguoi upload). Dung de co lap du lieu theo user. */
    @Column(name = "owner_id")
    private Long ownerId;

    @Column(name = "uploader_id")
    private Long uploaderId;

    @Column(name = "uploaded_at")
    private Instant uploadedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
