package com.ddc.reconcile.extract.entity;

import jakarta.persistence.*;
import lombok.*;

/**
 * 1 gia tri trich xuat tu 1 document.
 * lineIndex = null -> field header; >=0 -> dong hang hoa thu i.
 * Vi tri de highlight: locType CELL (cellRef) hoac PDF_BBOX (page + x,y,w,h chuan hoa 0..1) hoac TEXT.
 */
@Entity
@Table(name = "extracted_fields",
        indexes = {
                @Index(name = "idx_ef_doc", columnList = "document_id"),
                @Index(name = "idx_ef_key", columnList = "field_key")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExtractedFieldEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "document_id", nullable = false)
    private Long documentId;

    @Column(name = "field_key", nullable = false, length = 64)
    private String fieldKey;

    @Column(name = "line_index")
    private Integer lineIndex;

    @Column(length = 2048)
    private String value;

    @Column(name = "norm_value", length = 2048)
    private String normValue;

    /** CELL / PDF_BBOX / TEXT */
    @Column(name = "loc_type", length = 12)
    private String locType;

    @Column(name = "cell_ref", length = 16)
    private String cellRef;

    private Integer page;
    @Column(name = "box_x")
    private Double bx;

    @Column(name = "box_y")
    private Double by;

    @Column(name = "box_w")
    private Double bw;

    @Column(name = "box_h")
    private Double bh;
}
