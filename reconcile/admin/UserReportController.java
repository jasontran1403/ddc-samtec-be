package com.ddc.reconcile.admin;

import com.ddc.reconcile.auth.AuthUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * Bao cao cho USER tu xuat (tren trang quan ly thu muc) - CHI gom file/JOB cua chinh user do.
 * Khac /api/admin/report (admin): endpoint nay moi user dang nhap deu dung duoc, va bi khoa theo userId hien tai.
 */
@RestController
@RequestMapping("/api/reports")
@RequiredArgsConstructor
public class UserReportController {

    private final ReportService reportService;

    /** Xuat bao cao kiem soat (PDF) cua CHINH user dang dang nhap. */
    @GetMapping("/my")
    public ResponseEntity<byte[]> my(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<String> errors) {
        Long uid = AuthUtil.currentUserId();
        byte[] bytes = reportService.buildPdf(List.of(uid), from, to, errors); // khoa theo user hien tai
        String fileName = "bao-cao-kiem-soat-" + LocalDate.now() + ".pdf";
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_PDF);
        h.setContentDisposition(ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build());
        return ResponseEntity.ok().headers(h).body(bytes);
    }
}
