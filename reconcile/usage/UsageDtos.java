package com.ddc.reconcile.usage;

import java.time.Instant;
import java.util.List;

public class UsageDtos {

    /** So lieu CHUNG (pool) - mọi user thay giong nhau. */
    public record PoolStat(
            double balance,            // = tong nap - tong chi phi (tat ca user)
            double totalCost,
            long totalInputTokens,
            long totalOutputTokens,
            List<FundRow> recentFunds  // lich su nap chung
    ) {}

    /** So lieu RIENG cua 1 user. */
    public record UserUsage(
            double costUsd,
            long inputTokens,
            long outputTokens,
            long filesUploaded,
            long filesDone,
            long lotsImport,
            long lotsExport,
            List<UsageRow> recentUsage
    ) {}

    public record UsageRow(Instant time, String model, String callType,
                           long inputTokens, long outputTokens, double costUsd, int fileCount) {}

    /** Thong ke 1 JOB (cho admin): giu lai du JOB/file da bi xoa. files = tung lan xu ly 1 file. */
    public record JobUsage(String jobName, Long folderId, Long userId, String models,
                           long inputTokens, long outputTokens, double costUsd, int runs, Instant lastTime,
                           List<JobFile> files) {}

    /** 1 dong = 1 lan xu ly 1 file (file cung ten xu ly nhieu lan -> nhieu dong). */
    public record JobFile(String fileName, String model, String callType,
                          long inputTokens, long outputTokens, double costUsd, Instant time) {}

    /** 1 log file PHANG (co du JOB/user/thoi luong) -> frontend tu gom Batch -> JOB -> File. */
    public record FileLog(Long folderId, String jobName, String fileName, Long userId,
                          String model, String callType, long inputTokens, long outputTokens,
                          double costUsd, long durationMs, Instant time) {}

    public record FundRow(Instant time, double amount, String note) {}
}
