package com.ddc.reconcile.masterdata;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * 1 dong trong file "Material Master Data" (1 part = 1 dong).
 * Dung de tra ma so hang hoa (HS code) va mo ta khai bao (Declare to customs) theo part.
 */
@Entity
@Table(name = "master_data",
        indexes = @Index(name = "idx_master_owner_flow_part", columnList = "owner_id,flow,part_key"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MasterDataEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_id")
    private Long ownerId;

    /** Luong: IMPORT / EXPORT. Master data NHAP va XUAT la 2 kho RIENG (ma part co the trung nhau). */
    @Column(name = "flow", length = 16)
    private String flow;

    /** Part da chuan hoa (Normalizer.partNo) - khoa tra cuu. */
    @Column(name = "part_key", length = 128)
    private String partKey;

    /** Part goc (cot A). */
    @Column(name = "part_raw", length = 255)
    private String partRaw;

    /** HS Code (cot B) = ma so hang hoa tren to khai. */
    @Column(name = "hs_code", length = 32)
    private String hsCode;

    /** Declare to customs (cot C) = mo ta hang hoa tren to khai (sau "<part>#&"). */
    @Column(name = "declare_to_customs", length = 1024)
    private String declareToCustoms;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    void pre() { if (createdAt == null) createdAt = Instant.now(); }
}

