package com.ddc.reconcile.usage;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** 1 lan goi AI: token in/out, model, loai (SYNC goi thang / BATCH). */
@Entity
@Table(name = "usage_logs", indexes = @Index(name = "idx_usage_user", columnList = "user_id,created_at"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UsageLogEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id")
    private Long userId;

    /** JOB (folder lo) da xu ly - luu ca id va TEN (text) de con ghi nho khi JOB/file bi xoa. */
    @Column(name = "folder_id")
    private Long folderId;

    @Column(name = "job_name", length = 512)
    private String jobName;

    @Column(name = "file_name", length = 512)
    private String fileName;

    @Column(length = 64)
    private String model;

    @Column(name = "call_type", length = 16)
    private String callType; // SYNC | BATCH

    @Column(name = "input_tokens")
    private long inputTokens;

    @Column(name = "output_tokens")
    private long outputTokens;

    @Column(name = "file_count")
    private int fileCount;

    /** Thoi luong xu ly file nay (ms): thoi gian AI phan hoi. SYNC = wall-time moi file; BATCH = tong/so file.
     *  Kieu Long (nhan null) de doc duoc cac log CU (cot duration_ms = NULL truoc khi them cot). */
    @Column(name = "duration_ms")
    private Long durationMs;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    void pre() { if (createdAt == null) createdAt = Instant.now(); }
}
