package com.ddc.reconcile.extract;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Theo doi tien trinh doi chieu DONG BO 1 lo (processLotSync) de frontend poll % trong khi cho.
 * POST /reconcile/run chay tren 1 luong (chan), frontend poll GET /reconcile/progress tren luong khac.
 */
@Service
public class LotProgressService {

    public record Progress(int done, int total, String phase, boolean running) {}

    private final Map<Long, ProcessStatus> map = new ConcurrentHashMap<>();

    public void start(Long folderId, ProcessStatus s) { map.put(folderId, s); }

    public void finish(Long folderId) {
        ProcessStatus s = map.get(folderId);
        if (s != null) s.setPhase("DONE");
        map.remove(folderId);
    }

    public Progress get(Long folderId) {
        ProcessStatus s = map.get(folderId);
        if (s == null) return new Progress(0, 0, "IDLE", false);
        return new Progress(s.getDone(), s.getTotal(), s.getPhase() == null ? "AI" : s.getPhase(), true);
    }
}
