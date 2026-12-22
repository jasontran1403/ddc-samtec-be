package com.ddc.reconcile.masterdata;

import com.ddc.reconcile.auth.AuthUtil;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.enums.DocType;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.declaration.entity.StoredFileEntity;
import com.ddc.reconcile.declaration.repo.StoredFileRepository;
import com.ddc.reconcile.extract.ExtractionResetService;
import com.ddc.reconcile.extract.ExtractionService;
import com.ddc.reconcile.folder.FolderService;
import com.ddc.reconcile.folder.entity.FolderEntity;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Nap LAI master data theo luong (Nhap-khau / Xuat-khau):
 *  B1 preview: upload file -> staging, tra ve danh sach sheet de user chon.
 *  B2 import : xoa master cu (file o cap flow root + DB cua luong) -> chuyen file vao flow root
 *              -> nap DB tu cac sheet da chon (dong/sheet/file sau de dong truoc).
 * Chi chap nhan xlsx/xlsb/xls/xlsm/csv (du lieu, khong cong thuc).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MasterUploadService {

    private final PathResolver paths;
    private final FolderService folderService;
    private final StoredFileRepository storedFileRepo;
    private final MasterDataService masterData;
    private final ExtractionService extraction;
    private final ExtractionResetService resetService;

    private final Map<String, Staged> sessions = new ConcurrentHashMap<>();

    private record StagedFile(String fileName, Path path, List<String> sheets) {}
    private record Staged(Long uid, FlowType flow, Path dir, List<StagedFile> files, Instant at) {}

    // --------------------------------------------------------------
    // B1: PREVIEW (upload + liet ke sheet)
    // --------------------------------------------------------------
    public Map<String, Object> preview(FlowType flow, MultipartFile[] files) {
        if (flow == null) throw ApiException.badRequest("Thiếu luồng (nhập/xuất).");
        if (files == null || files.length == 0) throw ApiException.badRequest("Chưa chọn file.");
        Long uid = AuthUtil.currentUserId();
        for (MultipartFile mf : files) {
            String fn = baseName(mf.getOriginalFilename());
            if (!MasterDataService.allowedExt(fn))
                throw ApiException.badRequest("Chỉ chấp nhận .xlsx .xlsb .xls .xlsm .csv — file: " + fn);
        }
        String previewId = UUID.randomUUID().toString();
        Path dir = paths.staging().resolve("master-" + previewId);
        List<StagedFile> sfs = new ArrayList<>();
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Files.createDirectories(dir);
            for (MultipartFile mf : files) {
                String fn = uniqueName(baseName(mf.getOriginalFilename()), sfs);
                Path p = dir.resolve(fn);
                mf.transferTo(p);
                List<String> sheets;
                try { sheets = masterData.sheetNames(p); }
                catch (Exception e) { log.warn("Doc sheet {} loi: {}", fn, e.getMessage()); sheets = List.of(); }
                sfs.add(new StagedFile(fn, p, sheets));
                out.add(Map.of("fileName", fn, "sheets", sheets));
            }
        } catch (IOException e) {
            deleteRecursively(dir);
            throw new RuntimeException("Không lưu được file tạm: " + e.getMessage(), e);
        }
        sessions.put(previewId, new Staged(uid, flow, dir, sfs, Instant.now()));
        Map<String, Object> res = new HashMap<>();
        res.put("previewId", previewId);
        res.put("flow", flow.name());
        res.put("files", out);
        return res;
    }

    // --------------------------------------------------------------
    // B2: IMPORT (xoa cu + chuyen file + nap DB)
    // --------------------------------------------------------------
    @Transactional
    public Map<String, Object> importMaster(String previewId, Map<String, List<String>> selections) {
        Staged s = sessions.get(previewId);
        if (s == null) throw ApiException.notFound("Phiên nạp master đã hết hạn, vui lòng chọn lại file.");
        Long me = AuthUtil.currentUserId();
        if (!me.equals(s.uid())) throw ApiException.forbidden("Không có quyền với phiên này.");
        FlowType flow = s.flow();
        FolderEntity root = folderService.ensureFlowRoot(flow, s.uid());

        // 1) XOA master cu (chi file bang tinh o cap flow root) — file + DB stored_file
        for (StoredFileEntity f : storedFileRepo.findByFolderIdOrderByFileNameAsc(root.getId())) {
            if (!MasterDataService.allowedExt(f.getFileName())) continue; // bo qua file khac (neu co)
            try { resetService.resetFile(f.getRelativePath()); } catch (Exception ignored) {}
            try { Files.deleteIfExists(paths.resolveSafe(f.getRelativePath())); } catch (Exception ignored) {}
            storedFileRepo.delete(f);
        }

        // 2) Chuyen file staging -> flow root + dang ky stored_file
        List<Path> moved = new ArrayList<>();
        List<String> movedRel = new ArrayList<>();
        Map<String, Set<String>> sel = new HashMap<>();
        try {
            for (StagedFile sf : s.files()) {
                String rel = root.getRelativePath() + "/" + sf.fileName();
                Path dest = paths.resolveSafe(rel);
                Files.createDirectories(dest.getParent());
                Files.copy(sf.path(), dest, StandardCopyOption.REPLACE_EXISTING);
                moved.add(dest);
                movedRel.add(rel);

                StoredFileEntity e = storedFileRepo.findByRelativePath(rel).orElseGet(StoredFileEntity::new);
                e.setFolderId(root.getId());
                e.setFlow(flow);
                e.setDocType(DocType.MASTER_DATA);
                e.setFileName(sf.fileName());
                e.setRelativePath(rel);
                e.setSizeBytes(Files.size(dest));
                e.setOwnerId(s.uid());
                e.setUploaderId(me);
                e.setUploadedAt(Instant.now());
                storedFileRepo.save(e);

                List<String> chosen = selections == null ? null : selections.get(sf.fileName());
                if (chosen != null && !chosen.isEmpty()) sel.put(sf.fileName(), new LinkedHashSet<>(chosen));
            }

            // 3) Nap DB cho luong nay (xoa het dong cu cua luong + doc sheet da chon, dong sau de dong truoc)
            int rows = masterData.importFiles(moved, s.uid(), flow, sel.isEmpty() ? null : sel);

            // 4) Danh dau file da xu ly -> ensureMasterData se KHONG tu doc lai (het sheet) de khong de len lua chon
            for (int i = 0; i < moved.size(); i++) {
                StoredFileEntity e = storedFileRepo.findByRelativePath(movedRel.get(i)).orElse(null);
                if (e == null) continue;
                Path abs = moved.get(i);
                extraction.saveAiResult(e, Files.size(abs), Files.getLastModifiedTime(abs).toMillis(),
                        java.util.List.of(), null);
            }

            deleteRecursively(s.dir());
            sessions.remove(previewId);
            log.info("Master re-import [{}] user {}: {} file -> {} dong", flow, s.uid(), moved.size(), rows);
            Map<String, Object> res = new HashMap<>();
            res.put("flow", flow.name());
            res.put("rows", rows);
            res.put("files", s.files().size());
            return res;
        } catch (Exception ex) {
            // Khong rollback file da copy o day: @Transactional se rollback DB; file master cu da bi xoa.
            // De an toan, nem loi ro de user nap lai.
            log.warn("Master re-import [{}] loi: {}", flow, ex.getMessage());
            throw (ex instanceof RuntimeException re) ? re : new RuntimeException(ex.getMessage(), ex);
        }
    }

    public void abort(String previewId) {
        Staged s = sessions.remove(previewId);
        if (s != null) deleteRecursively(s.dir());
    }

    // --------------------------------------------------------------
    private static String baseName(String name) {
        if (name == null || name.isBlank()) throw ApiException.badRequest("Tên file rỗng.");
        String n = name.replace('\\', '/');
        int i = n.lastIndexOf('/');
        n = (i >= 0 ? n.substring(i + 1) : n).trim();
        n = n.replaceAll("[:*?\"<>|]", "_");
        if (n.isBlank()) throw ApiException.badRequest("Tên file không hợp lệ.");
        return n;
    }

    private static String uniqueName(String fn, List<StagedFile> existing) {
        boolean dup = existing.stream().anyMatch(f -> f.fileName().equalsIgnoreCase(fn));
        if (!dup) return fn;
        int dot = fn.lastIndexOf('.');
        String stem = dot < 0 ? fn : fn.substring(0, dot);
        String ext = dot < 0 ? "" : fn.substring(dot);
        for (int k = 2; ; k++) {
            String cand = stem + " (" + k + ")" + ext;
            boolean c = existing.stream().anyMatch(f -> f.fileName().equalsIgnoreCase(cand));
            if (!c) return cand;
        }
    }

    private void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}

