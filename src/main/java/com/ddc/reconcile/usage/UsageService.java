package com.ddc.reconcile.usage;

import com.ddc.reconcile.ai.AnthropicProperties;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.extract.repo.ExtractedDocumentRepository;
import com.ddc.reconcile.folder.entity.FolderLevel;
import com.ddc.reconcile.folder.repo.FolderRepository;
import com.ddc.reconcile.usage.UsageDtos.*;
import com.ddc.reconcile.usage.repo.FundRepository;
import com.ddc.reconcile.usage.repo.UsageLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class UsageService {

    private final UsageLogRepository usageRepo;
    private final FundRepository fundRepo;
    private final StoredFileRepository storedFileRepo;
    private final ExtractedDocumentRepository extractedDocRepo;
    private final FolderRepository folderRepo;
    private final AnthropicProperties props;

    private record Cached<T>(T data, long ts) {}
    private final ConcurrentHashMap<Long, Cached<UserUsage>> userCache = new ConcurrentHashMap<>();
    private volatile Cached<PoolStat> poolCache;
    private static final long TTL_MS = 2 * 60_000L; // cache 2 phut

    /* ---------------- GHI LOG ---------------- */

    /** Ghi log 1 FILE da xu ly (1 lan goi AI cho 1 file). Luu ten JOB/file dang TEXT -> song sot khi xoa. */
    @Transactional
    public void logFile(Long userId, Long folderId, String jobName, String fileName,
                        String model, String callType, long in, long out, long durationMs) {
        if (userId == null || (in == 0 && out == 0)) return;
        usageRepo.save(UsageLogEntity.builder()
                .userId(userId).folderId(folderId)
                .jobName(trunc(jobName, 512)).fileName(trunc(fileName, 512))
                .model(model).callType(callType)
                .inputTokens(in).outputTokens(out).fileCount(1).durationMs(durationMs).build());
        userCache.remove(userId);
        poolCache = null;
    }

    /** Nap tien vao POOL CHUNG (userId = null). */
    @Transactional
    public void addFundPool(double amount, String note) {
        fundRepo.save(FundEntity.builder().userId(null).amount(amount).note(note).build());
        poolCache = null;
    }

    /* ---------------- DON GIA THEO MODEL ---------------- */

    /** Don gia USD / 1 trieu token theo MODEL: [input, output]. Fallback = gia trong config. */
    private double[] priceFor(String model) {
        String m = model == null ? "" : model.toLowerCase();
        if (m.contains("opus-5"))   return new double[]{4.0, 20.0};
        if (m.contains("sonnet-5")) return new double[]{2.0, 10.0};
        if (m.contains("haiku-5"))  return new double[]{0.10, 0.50};
        return new double[]{props.getPriceInputPerMtok(), props.getPriceOutputPerMtok()};
    }

    /** Chi phi 1 lan goi (dung don gia cua CHINH model do; BATCH giam gia). */
    public double costFor(String model, long in, long out, String callType) {
        double[] p = priceFor(model);
        double base = in / 1_000_000.0 * p[0] + out / 1_000_000.0 * p[1];
        return "BATCH".equalsIgnoreCase(callType) ? base * props.getBatchDiscount() : base;
    }

    // Uoc luong token trung binh 1 tep (PDF) de kiem tra so du truoc khi goi AI.
    private static final long EST_IN_PER_FILE = 95_000;
    private static final long EST_OUT_PER_FILE = 7_000;

    /** So du con lai cua pool (= tong nap - tong chi phi). */
    @Transactional(readOnly = true)
    public double remaining() { return pool().balance(); }

    /** Uoc tinh chi phi xu ly {fileCount} tep theo loai goi + model hien tai. */
    public double estimateCost(int fileCount, String callType) {
        if (fileCount <= 0) return 0;
        return fileCount * costFor(props.getModel(), EST_IN_PER_FILE, EST_OUT_PER_FILE, callType);
    }

    /** Chan goi AI neu so du khong du cho {fileCount} tep. Nem loi "het tien". */
    @Transactional(readOnly = true)
    public void ensureBudget(int fileCount, String callType) {
        if (fileCount <= 0) return;
        double need = estimateCost(fileCount, callType);
        double have = remaining();
        if (have < need)
            throw com.ddc.reconcile.common.ApiException.badRequest(String.format(
                    "Số dư không đủ để xử lý %d tệp (cần ~$%.2f, còn $%.2f). Vui lòng nạp thêm trước khi xử lý.",
                    fileCount, need, have));
    }

    /* ---------------- THONG KE ---------------- */

    /** So lieu chung (pool): so du = tong nap - tong chi phi (theo tung model cua moi log). */
    @Transactional(readOnly = true)
    public PoolStat pool() {
        Cached<PoolStat> c = poolCache;
        if (c != null && System.currentTimeMillis() - c.ts() < TTL_MS) return c.data();
        long in = usageRepo.sumAllInput();
        long out = usageRepo.sumAllOutput();
        double totalCost = 0;
        for (UsageLogEntity u : usageRepo.findAll())
            totalCost += costFor(u.getModel(), u.getInputTokens(), u.getOutputTokens(), u.getCallType());
        double funded = fundRepo.sumAll();
        List<FundRow> funds = fundRepo.findTop100ByOrderByCreatedAtDesc().stream()
                .map(f -> new FundRow(f.getCreatedAt(), f.getAmount(), f.getNote())).toList();
        PoolStat data = new PoolStat(funded - totalCost, totalCost, in, out, funds);
        poolCache = new Cached<>(data, System.currentTimeMillis());
        return data;
    }

    @Transactional(readOnly = true)
    public UserUsage user(Long userId) {
        Cached<UserUsage> c = userCache.get(userId);
        if (c != null && System.currentTimeMillis() - c.ts() < TTL_MS) return c.data();

        long in = usageRepo.sumInput(userId);
        long out = usageRepo.sumOutput(userId);
        double costUsd = 0;
        for (UsageLogEntity u : usageRepo.findByUserId(userId))
            costUsd += costFor(u.getModel(), u.getInputTokens(), u.getOutputTokens(), u.getCallType());
        long uploaded = storedFileRepo.countByOwnerId(userId);
        long done = extractedDocRepo.countByOwnerIdAndStatus(userId, "DONE");
        long lotsImp = folderRepo.countByFlowAndLevelAndOwnerId(FlowType.IMPORT, FolderLevel.LOT, userId);
        long lotsExp = folderRepo.countByFlowAndLevelAndOwnerId(FlowType.EXPORT, FolderLevel.LOT, userId);
        List<UsageRow> recent = usageRepo.findTop100ByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(u -> new UsageRow(u.getCreatedAt(), u.getModel(), u.getCallType(),
                        u.getInputTokens(), u.getOutputTokens(),
                        costFor(u.getModel(), u.getInputTokens(), u.getOutputTokens(), u.getCallType()), u.getFileCount()))
                .toList();
        UserUsage data = new UserUsage(costUsd, in, out, uploaded, done, lotsImp, lotsExp, recent);
        userCache.put(userId, new Cached<>(data, System.currentTimeMillis()));
        return data;
    }

    /** Thong ke THEO JOB (cho admin): token in/out, model, chi phi, so lan xu ly, lan gan nhat. */
    @Transactional(readOnly = true)
    public List<JobUsage> jobUsage() {
        Map<String, JobAgg> map = new LinkedHashMap<>();
        for (UsageLogEntity u : usageRepo.findAllByOrderByCreatedAtDesc()) {
            String key = u.getFolderId() != null ? "F" + u.getFolderId()
                    : (u.getJobName() != null ? "N" + u.getJobName() : "I" + u.getId());
            JobAgg a = map.computeIfAbsent(key, k -> new JobAgg(u.getJobName(), u.getFolderId()));
            a.userId = u.getUserId();
            a.in += u.getInputTokens();
            a.out += u.getOutputTokens();
            a.cost += costFor(u.getModel(), u.getInputTokens(), u.getOutputTokens(), u.getCallType());
            if (u.getModel() != null) a.models.add(u.getModel());
            a.runs++;
            a.files.add(new JobFile(u.getFileName(), u.getModel(), u.getCallType(),
                    u.getInputTokens(), u.getOutputTokens(),
                    costFor(u.getModel(), u.getInputTokens(), u.getOutputTokens(), u.getCallType()),
                    u.getCreatedAt()));
            if (a.lastTime == null || (u.getCreatedAt() != null && u.getCreatedAt().isAfter(a.lastTime)))
                a.lastTime = u.getCreatedAt();
        }
        return map.values().stream()
                .map(a -> new JobUsage(a.jobName, a.folderId, a.userId, String.join(", ", a.models),
                        a.in, a.out, a.cost, a.runs, a.lastTime, a.files))
                .toList();
    }

    /** Tat ca log file PHANG (moi nhat -> cu nhat) cho admin gom Batch -> JOB -> File. */
    @Transactional(readOnly = true)
    public List<FileLog> fileLogs() {
        List<FileLog> out = new ArrayList<>();
        for (UsageLogEntity u : usageRepo.findAllByOrderByCreatedAtDesc())
            out.add(new FileLog(u.getFolderId(), u.getJobName(), u.getFileName(), u.getUserId(),
                    u.getModel(), u.getCallType(), u.getInputTokens(), u.getOutputTokens(),
                    costFor(u.getModel(), u.getInputTokens(), u.getOutputTokens(), u.getCallType()),
                    u.getDurationMs() == null ? 0L : u.getDurationMs(), u.getCreatedAt()));
        return out;
    }

    private static final class JobAgg {
        final String jobName; final Long folderId; Long userId;
        long in, out; double cost; int runs; Instant lastTime;
        final LinkedHashSet<String> models = new LinkedHashSet<>();
        final List<JobFile> files = new ArrayList<>();
        JobAgg(String jobName, Long folderId) { this.jobName = jobName; this.folderId = folderId; }
    }

    private static String trunc(String s, int max) { return s == null ? null : (s.length() <= max ? s : s.substring(0, max)); }
}
