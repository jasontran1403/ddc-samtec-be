package com.ddc.reconcile.masterdata;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * 1 dong trong file "Material Master Data" (1 part = 1 dong).
 * Dung de tra ma so hang hoa (HS code) va mo ta khai bao (Declare to customs) theo part.
 *
 * ─────────── HANDOFF v5 (M1) ───────────
 * Them 3 cot MOI (nullable, bo sung — KHONG dong cham cot/logic cu `flow`/`part_key`):
 *   - unit                 : don vi tinh. Luon set 'PCE' khi insert tu luong upload moi
 *                            (KHONG doc tu file). Default DB 'PCE'.
 *   - description_of_goods : ten mo ta hang hoa, LAM KHOA LOOKUP cho XUAT KHAU.
 *                            NHAP khau = NULL (khong dung cot nay).
 *   - type                 : "nhap" | "xuat" — phan loai dong master cho luong build xlsx moi.
 *                            Cac dong CU (luong Doi chieu) co type = NULL → khong lan sang.
 *
 * Lookup luong moi (GLOBAL, khong theo owner):
 *   - NK: WHERE type='nhap' AND part_raw = ?            (idx_md_nk)
 *   - XK: WHERE type='xuat' AND description_of_goods = ? (idx_md_xk)
 * Trung → lay record created_at moi nhat.
 */
@Entity
@Table(name = "master_data",
        indexes = {
                @Index(name = "idx_master_owner_flow_part", columnList = "owner_id,flow,part_key"),
                // HANDOFF v5: index cho lookup build xlsx (master_data co the 400-500k dong)
                @Index(name = "idx_md_nk", columnList = "type,part_raw"),
                @Index(name = "idx_md_xk", columnList = "type,description_of_goods"),
        })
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

    // ─────────── HANDOFF v5 (M1): 3 cot moi ───────────

    /** Don vi tinh. Luon 'PCE' khi insert tu luong upload moi (khong doc tu file). */
    @Column(name = "unit", length = 32, columnDefinition = "VARCHAR(32) DEFAULT 'PCE'")
    private String unit;

    /** Ten mo ta hang hoa — KHOA LOOKUP cho XUAT KHAU. NULL voi NHAP khau. */
    @Column(name = "description_of_goods", length = 512)
    private String descriptionOfGoods;

    /** Phan loai dong master cho luong build xlsx moi: "nhap" | "xuat". NULL voi dong cu. */
    @Column(name = "type", length = 16)
    private String type;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    void pre() {
        if (createdAt == null) createdAt = Instant.now();
        if (unit == null || unit.isBlank()) unit = "PCE";
    }
}
