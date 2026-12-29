package com.ddc.reconcile.ecus;

import com.ddc.reconcile.auth.AuthUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * HANDOFF v5 (M4 — B-M4-2/B-M4-4): USER chủ động tạo / ngưng tờ khai.
 *
 * create(): validate từng invoice đủ data (status="ready" + đã build xlsx). Thiếu → đưa
 *   vào `skipped` kèm lý do, KHÔNG queue. Hợp lệ → set lockedForProcessing=true + đẩy WS
 *   create_tokhai_request cho WORKER tool (WORKER tạo queue, group flow XK→NK, chạy ECUS).
 *
 * stop(): rollback các invoice CHƯA XONG của owner về "chờ làm" (status="ready"),
 *   lockedForProcessing=false + đẩy WS stop_tokhai cho WORKER ngưng JOB.
 *
 * Trạng thái dùng lại cột `status` (ready=chờ làm · ecus_processing=đang làm · done=xong ·
 * error=lỗi) — không thêm cột processing_status riêng.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CreateTokhaiService {

    private final EcusInvoiceRepository invoiceRepo;
    private final EcusWebSocketHandler ws;

    @Transactional
    public Map<String, Object> create(List<Long> invoiceIds) {
        Long owner = AuthUtil.currentUserId();
        if (invoiceIds == null || invoiceIds.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("queued", 0);
            out.put("queued_nos", List.of());
            out.put("skipped", List.of());
            return out;
        }
        List<EcusInvoiceEntity> list = invoiceRepo.findAllById(invoiceIds);
        List<EcusInvoiceEntity> ok = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();

        for (EcusInvoiceEntity inv : list) {
            String reason = validate(owner, inv);
            if (reason != null) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("invoice_no", inv.getInvoiceNo());
                s.put("reason", reason);
                skipped.add(s);
                continue;
            }
            ok.add(inv);
        }

        List<Long> okIds = new ArrayList<>();
        List<String> okNos = new ArrayList<>();
        for (EcusInvoiceEntity inv : ok) {
            inv.setLockedForProcessing(true);
            inv.setClaimedByWorkerId(null);
            inv.setErrorMessage(null);
            inv.setUpdatedAt(Instant.now());
            invoiceRepo.save(inv);
            okIds.add(inv.getId());
            okNos.add(inv.getInvoiceNo());
        }

        if (!ok.isEmpty()) {
            try { ws.broadcastCreateTokhaiRequest(owner, okIds, okNos); }
            catch (Exception e) { log.warn("broadcast create_tokhai_request fail: {}", e.getMessage()); }
        }

        log.info("create_tokhai owner={} queued={} skipped={}", owner, okIds.size(), skipped.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queued", okIds.size());
        out.put("queued_nos", okNos);
        out.put("skipped", skipped);
        return out;
    }

    /** null = hợp lệ; ngược lại trả lý do skip. */
    private String validate(Long owner, EcusInvoiceEntity inv) {
        if (!Objects.equals(owner, inv.getOwnerId())) return "Không thuộc tài khoản của bạn";
        String st = inv.getStatus();
        if ("error".equals(st)) {
            return inv.getErrorMessage() != null && !inv.getErrorMessage().isBlank()
                    ? "Thiếu dữ liệu: " + inv.getErrorMessage()
                    : "Invoice đang lỗi — không tạo được tờ khai";
        }
        if ("done".equals(st)) return "Đã tạo tờ khai rồi";
        if ("ecus_processing".equals(st) || inv.isLockedForProcessing())
            return "Đang trong hàng đợi/đang xử lý";
        if (!"ready".equals(st)) return "Chưa sẵn sàng (status=" + st + ")";
        if (inv.getXlsxStoredPath() == null || inv.getXlsxStoredPath().isBlank())
            return "Chưa có file xlsx (HS code thiếu?) — không tạo được tờ khai";
        return null;
    }

    @Transactional
    public Map<String, Object> stop(List<String> invoiceNos) {
        Long owner = AuthUtil.currentUserId();
        List<EcusInvoiceEntity> list;
        if (invoiceNos == null || invoiceNos.isEmpty()) {
            // Ngưng toàn bộ JOB của owner: mọi invoice đang khóa + chưa xong.
            list = invoiceRepo.findByOwnerIdOrderByCreatedAtAsc(owner);
        } else {
            list = invoiceRepo.findByInvoiceNoInAndOwnerId(
                    invoiceNos.stream().filter(s -> s != null && !s.isBlank()).distinct().toList(), owner);
        }

        int rolledBack = 0;
        List<String> rolledNos = new ArrayList<>();
        for (EcusInvoiceEntity inv : list) {
            String st = inv.getStatus();
            boolean unfinished = !"done".equals(st) && !"error".equals(st);
            if (inv.isLockedForProcessing() || unfinished) {
                if (unfinished) inv.setStatus("ready"); // về "chờ làm"
                inv.setLockedForProcessing(false);
                inv.setClaimedByWorkerId(null);
                inv.setUpdatedAt(Instant.now());
                invoiceRepo.save(inv);
                rolledBack++;
                rolledNos.add(inv.getInvoiceNo());
            }
        }

        try { ws.broadcastStopTokhai(owner, rolledNos); }
        catch (Exception e) { log.warn("broadcast stop_tokhai fail: {}", e.getMessage()); }

        log.info("stop_tokhai owner={} rolledBack={}", owner, rolledBack);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rolled_back", rolledBack);
        out.put("rolled_back_nos", rolledNos);
        return out;
    }
}
