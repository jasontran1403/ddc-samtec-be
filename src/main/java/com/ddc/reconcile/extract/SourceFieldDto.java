package com.ddc.reconcile.extract;

/** Toa do 1 field da trich tu file nguon (invoice/awb/arrival) -> highlight nguoc tren PDF (ke ca PDF scan). */
public record SourceFieldDto(
        String fileName,
        String docType,
        String fieldKey,
        Integer lineIndex,
        String value,
        Integer page,
        Double bx, Double by, Double bw, Double bh
) {}
