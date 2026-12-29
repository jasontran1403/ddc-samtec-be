package com.ddc.reconcile.common.enums;

/**
 * Patch 37.63: Them vai tro WORKER.
 *
 * - ADMIN:  quan tri he thong, xem tat ca
 * - WORKER: role xu ly batch (scan + tao to khai) cho TAT CA user. 1 instance tool chay o may server,
 *           dang nhap bang account WORKER. Khi bam Start → tool quet DB 30 phut/lan,
 *           lay invoice chua xu ly cua moi user roi chay AI + ECUS tu dong.
 * - USER:   nguoi upload ho so. Chi xem invoice CUA MINH, khong co quyen chon/xu ly.
 */
public enum Role {
    ADMIN,
    WORKER,
    USER
}
