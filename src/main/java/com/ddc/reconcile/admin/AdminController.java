package com.ddc.reconcile.admin;

import com.ddc.reconcile.auth.UserEntity;
import com.ddc.reconcile.auth.dto.AuthDtos.UserDto;
import com.ddc.reconcile.auth.repo.UserRepository;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.usage.UsageDtos.PoolStat;
import com.ddc.reconcile.usage.UsageDtos.UserUsage;
import com.ddc.reconcile.usage.UsageService;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Trang admin. Bao ve boi role ADMIN (SecurityConfig). */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final UserRepository userRepo;
    private final UsageService usageService;
    private final ReportService reportService;

    /** Tom tat 1 user o danh sach (so lieu rieng). */
    public record UserSummary(UserDto user, double costUsd, long inputTokens, long outputTokens,
                              long filesUploaded, long filesDone, long lotsImport, long lotsExport) {}

    public record Overview(PoolStat pool, List<UserSummary> users) {}

    public record FundRequest(@NotNull Double amount, String note) {}

    @GetMapping("/overview")
    public ApiResponse<Overview> overview() {
        List<UserSummary> users = new ArrayList<>();
        for (UserEntity u : userRepo.findAll()) {
            UserUsage s = usageService.user(u.getId());
            users.add(new UserSummary(UserDto.from(u), s.costUsd(), s.inputTokens(), s.outputTokens(),
                    s.filesUploaded(), s.filesDone(), s.lotsImport(), s.lotsExport()));
        }
        return ApiResponse.ok(new Overview(usageService.pool(), users));
    }

    @GetMapping("/usage")
    public ApiResponse<UserUsage> usage(@RequestParam Long userId) {
        return ApiResponse.ok(usageService.user(userId));
    }

    /** Quan ly THEO JOB: token in/out, model, chi phi, so lan xu ly, lan gan nhat (giu ca JOB da xoa). */
    @GetMapping("/job-usage")
    public ApiResponse<List<com.ddc.reconcile.usage.UsageDtos.JobUsage>> jobUsage() {
        return ApiResponse.ok(usageService.jobUsage());
    }

    /** Log file PHANG -> frontend gom Batch (chenh < 10s) -> JOB -> File, kem thoi luong xu ly. */
    @GetMapping("/file-logs")
    public ApiResponse<List<com.ddc.reconcile.usage.UsageDtos.FileLog>> fileLogs() {
        return ApiResponse.ok(usageService.fileLogs());
    }

    /** Xuat bao cao kiem soat (PDF). userIds rong = tat ca; from/to = khoang thoi gian (yyyy-MM-dd). */
    @GetMapping("/report")
    public ResponseEntity<byte[]> report(
            @RequestParam(required = false) List<Long> userIds,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) List<String> errors) {
        byte[] bytes = reportService.buildPdf(userIds, from, to, errors);
        String fileName = "bao-cao-kiem-soat-" + LocalDate.now() + ".pdf";
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_PDF);
        h.setContentDisposition(ContentDisposition.attachment()
                .filename(fileName, StandardCharsets.UTF_8).build());
        return ResponseEntity.ok().headers(h).body(bytes);
    }

    /** Nap tien vao POOL CHUNG. */
    @PostMapping("/fund")
    public ApiResponse<PoolStat> fund(@RequestBody FundRequest req) {
        if (req.amount() == null || req.amount() == 0) throw ApiException.badRequest("Số tiền không hợp lệ");
        usageService.addFundPool(req.amount(), req.note());
        return ApiResponse.ok(usageService.pool(), "Đã nạp vào quỹ chung");
    }
}
