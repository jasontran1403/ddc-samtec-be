package com.ddc.reconcile.common.enums;

/**
 * Luong nghiep vu: Nhap khau / Xuat khau.
 * folderName = ten thu muc cap 2 duoi thu muc goc.
 */
public enum FlowType {
    IMPORT("Nhap-khau"),
    EXPORT("Xuat-khau");

    private final String folderName;

    FlowType(String folderName) {
        this.folderName = folderName;
    }

    public String folderName() {
        return folderName;
    }
}
