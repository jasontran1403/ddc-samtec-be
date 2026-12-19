package com.ddc.reconcile.folder.entity;

/**
 * Cap do cua 1 folder trong cay thu muc.
 *  FLOW_ROOT : Nhap-khau / Xuat-khau
 *  MONTH     : folder thang (MM.yyyy)
 *  DAY       : folder ngay (dd.MM)
 *  LOT       : folder lo (vd: "LG26120129 - AWB 1Z...")
 */
public enum FolderLevel {
    FLOW_ROOT,
    MONTH,
    DAY,
    LOT
}
