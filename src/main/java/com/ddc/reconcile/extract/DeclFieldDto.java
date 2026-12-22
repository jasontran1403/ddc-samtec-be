package com.ddc.reconcile.extract;

/** Toa do O (cellRef) cua 1 field da trich tu TO KHAI (xlsx) -> highlight theo O tren SheetPreview. */
public record DeclFieldDto(
        String declFile,     // relativePath cua to khai
        String fieldKey,
        Integer lineIndex,   // null = header; >=0 = dong hang
        String value,
        String cellRef       // vd "H12"
) {}
