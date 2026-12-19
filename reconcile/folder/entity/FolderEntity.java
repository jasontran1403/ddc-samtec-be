package com.ddc.reconcile.folder.entity;

import com.ddc.reconcile.common.enums.FlowType;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "folders",
        uniqueConstraints = @UniqueConstraint(columnNames = {"relative_path"}),
        indexes = {
                @Index(name = "idx_folder_parent", columnList = "parent_id"),
                @Index(name = "idx_folder_flow", columnList = "flow"),
                @Index(name = "idx_folder_owner", columnList = "owner_id")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FolderEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    /** Duong dan tuong doi tu base-dir, dung "/" lam phan cach.
     length 768 de unique index khong vuot gioi han 3072 byte cua MySQL (utf8mb4). */
    @Column(name = "relative_path", nullable = false, length = 768)
    private String relativePath;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private FlowType flow;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private FolderLevel level;

    @Column(name = "parent_id")
    private Long parentId;

    /** Chu so huu thu muc (user tao). */
    @Column(name = "owner_id")
    private Long ownerId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
