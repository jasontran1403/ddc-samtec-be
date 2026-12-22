package com.ddc.reconcile.extract;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Gia tri trich xuat (truoc khi luu DB). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ExtractedValue {
    private String fieldKey;
    private Integer lineIndex; // null = header
    private String value;
    private String locType;    // CELL / PDF_BBOX / TEXT
    private String cellRef;
    private Integer page;
    private Double bx, by, bw, bh;
}
