package com.ddc.reconcile.extract;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

/** Trang thai tac vu xu ly data (poll tu FE). */
@Getter
@Setter
public class ProcessStatus {
    private volatile boolean running;
    private volatile String scope;      // ALL / SELECTED
    private volatile String phase;      // IDLE / POI / AI / RECONCILE / DONE / ERROR
    private volatile int total;
    private volatile int done;
    private volatile int pdfTotal;
    private volatile String currentFile = "";
    private volatile String error;
    // Ket qua sau khi xong (hien len modal cho user da bam xu ly)
    private volatile int totalLots;   // tong so lo da xu ly luot nay
    private volatile int okLots;      // so lo DUNG (tat ca field khop)
    private volatile int badLots;     // so lo SAI (con field lech/thieu)
    // Ket qua TUNG LO (hien danh sach JOB dung/sai trong modal ket qua batch)
    private volatile List<LotResult> lotResults = List.of();
    // Cac folderId (lo) dang nam trong luot batch nay -> FE kiem tra de KHONG gui doi chieu trung (Feature C)
    private volatile List<Long> processingLots = List.of();

    /** Ket qua doi chieu 1 lo. status: OK (khop het) / BAD (con lech-thieu). */
    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LotResult {
        private Long folderId;
        private String name;
        private String flow;      // IMPORT / EXPORT
        private String status;    // OK / BAD
        private int badCount;     // so field lech/thieu (0 neu OK)
    }

    public static ProcessStatus idle() {
        ProcessStatus s = new ProcessStatus();
        s.phase = "IDLE";
        return s;
    }

    public synchronized void incDone() { done++; }
}
