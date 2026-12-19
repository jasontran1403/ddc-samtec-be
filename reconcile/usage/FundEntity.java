package com.ddc.reconcile.usage;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** Lich su nap tien (admin nap cho user). */
@Entity
@Table(name = "funds", indexes = @Index(name = "idx_fund_user", columnList = "user_id,created_at"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FundEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id")
    private Long userId;

    /** So tien nap (USD). */
    @Column(nullable = false)
    private double amount;

    @Column(length = 255)
    private String note;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    void pre() { if (createdAt == null) createdAt = Instant.now(); }
}
