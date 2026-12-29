package com.ddc.reconcile.ecus;

import com.ddc.reconcile.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * HANDOFF v5 (M4 — B-M4-2/B-M4-3/B-M4-4): endpoint USER tự tạo / ngưng tờ khai.
 * Đặt dưới "/api/user" (authenticated — cần owner để scope + đẩy WS create_tokhai_request).
 *
 *   POST /api/user/create_tokhai  body { invoice_ids: [...] }
 *        → { queued, queued_nos, skipped: [{invoice_no, reason}] }  (đẩy WS tới WORKER)
 *   POST /api/user/stop_tokhai    body { invoice_nos: [...] | [] }  ([] = ngưng toàn bộ)
 *        → { rolled_back, rolled_back_nos }  (đẩy WS stop_tokhai tới WORKER)
 */
@RestController
@RequestMapping("/api/user")
@RequiredArgsConstructor
public class CreateTokhaiController {

    private final CreateTokhaiService service;

    public record CreateTokhaiBody(List<Long> invoice_ids) {}
    public record StopTokhaiBody(List<String> invoice_nos) {}

    @PostMapping("/create_tokhai")
    public ApiResponse<Map<String, Object>> create(@RequestBody CreateTokhaiBody body) {
        Map<String, Object> res = service.create(body == null ? null : body.invoice_ids());
        int queued = (int) res.getOrDefault("queued", 0);
        int skipped = ((List<?>) res.getOrDefault("skipped", List.of())).size();
        String msg = skipped == 0
                ? "Đã gửi " + queued + " tờ khai cho worker"
                : "Đã gửi " + queued + " tờ khai, bỏ qua " + skipped + " thiếu dữ liệu";
        return ApiResponse.ok(res, msg);
    }

    @PostMapping("/stop_tokhai")
    public ApiResponse<Map<String, Object>> stop(@RequestBody(required = false) StopTokhaiBody body) {
        Map<String, Object> res = service.stop(body == null ? null : body.invoice_nos());
        return ApiResponse.ok(res, "Đã ngưng, rollback " + res.getOrDefault("rolled_back", 0) + " tờ về chờ làm");
    }
}
