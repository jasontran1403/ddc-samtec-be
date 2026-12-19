package com.ddc.reconcile.preview;

import com.ddc.reconcile.config.StorageProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Convert xlsx/xls/doc/docx... -> PDF bang LibreOffice, co cache.
 * Dedup theo tung file: 1 file chi convert 1 lan tai 1 thoi diem; moi request/warm
 * doi file do deu cho chung 1 ket qua.
 */
@Slf4j
@Service
public class PdfConversionService {

    private final StorageProperties props;

    @Value("${ddc.libreoffice.path:}")
    private String configuredPath;

    private Path cacheDir;
    // key -> conversion dang chay (de dedup giua warm-up va request cua user)
    private final ConcurrentHashMap<String, CompletableFuture<Path>> inflight = new ConcurrentHashMap<>();
    // toi da 2 conversion song song
    private ExecutorService executor;

    public PdfConversionService(StorageProperties props) {
        this.props = props;
    }

    @PostConstruct
    void init() throws IOException {
        cacheDir = Paths.get(props.getBaseDir(), ".cache", "pdf");
        Files.createDirectories(cacheDir);
        executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "pdf-convert");
            t.setDaemon(true);
            return t;
        });
    }

    /** Tra ve PDF (cache neu co; neu dang convert thi cho; chua co thi convert). */
    public Path toPdf(Path source) {
        String name = source.getFileName().toString().toLowerCase();
        if (name.endsWith(".pdf")) return source;
        final Path out;
        final String key;
        try {
            key = cacheKey(source);
            out = cacheDir.resolve(key + ".pdf");
            if (Files.exists(out) && Files.size(out) > 0) return out;
        } catch (IOException e) {
            throw new RuntimeException("Loi doc file: " + e.getMessage(), e);
        }

        CompletableFuture<Path> future = inflight.computeIfAbsent(key, k ->
                CompletableFuture.supplyAsync(() -> {
                    try {
                        if (Files.exists(out) && Files.size(out) > 0) return out;
                        convert(source, out);
                        return out;
                    } catch (RuntimeException re) {
                        throw re;
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                }, executor).whenComplete((r, e) -> inflight.remove(k)));

        try {
            return future.join();
        } catch (CompletionException ce) {
            Throwable c = ce.getCause() != null ? ce.getCause() : ce;
            throw (c instanceof RuntimeException re) ? re : new RuntimeException(c.getMessage(), c);
        }
    }

    /** Kiem tra da co cache chua (khong convert). */
    public boolean isCached(Path source) {
        try {
            if (source.getFileName().toString().toLowerCase().endsWith(".pdf")) return true;
            Path out = cacheDir.resolve(cacheKey(source) + ".pdf");
            return Files.exists(out) && Files.size(out) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private void convert(Path source, Path out) throws IOException, InterruptedException {
        String lower = source.getFileName().toString().toLowerCase();
        Path pre = (lower.endsWith(".xlsx") || lower.endsWith(".xlsm")) ? preprocessXlsx(source) : null;
        Path work = pre != null ? pre : source;

        String soffice = resolveSoffice();
        Path tmpOut = cacheDir.resolve("tmp-" + UUID.randomUUID());
        Path profile = cacheDir.resolve("prof-" + UUID.randomUUID());
        Files.createDirectories(tmpOut);
        Files.createDirectories(profile);
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    soffice, "--headless", "--norestore", "--convert-to", "pdf",
                    "--outdir", tmpOut.toString(),
                    userInstallationArg(profile),
                    work.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String logOut = new String(p.getInputStream().readAllBytes());
            boolean done = p.waitFor(120, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                throw new RuntimeException("Convert PDF quá thời gian");
            }
            if (p.exitValue() != 0) {
                throw new RuntimeException("LibreOffice lỗi: " + logOut);
            }

            Path produced;
            String base = work.getFileName().toString();
            int dot = base.lastIndexOf('.');
            String pdfName = (dot >= 0 ? base.substring(0, dot) : base) + ".pdf";
            Path expected = tmpOut.resolve(pdfName);
            if (Files.exists(expected)) {
                produced = expected;
            } else {
                try (var s = Files.list(tmpOut)) {
                    produced = s.filter(f -> f.toString().toLowerCase().endsWith(".pdf"))
                            .findFirst()
                            .orElseThrow(() -> new RuntimeException("Không tạo được PDF (log: " + logOut + ")"));
                }
            }
            Files.move(produced, out, StandardCopyOption.REPLACE_EXISTING);
            log.info("Converted {} -> {}", source.getFileName(), out.getFileName());
        } finally {
            deleteDir(tmpOut);
            deleteDir(profile);
            if (pre != null) { try { Files.deleteIfExists(pre); } catch (IOException ignored) {} }
        }
    }

    /** Auto-fit cot AA (index 26) de khong cat mat chuoi barcode *...*. */
    private Path preprocessXlsx(Path source) {
        Path tmp = cacheDir.resolve("pre-" + UUID.randomUUID() + ".xlsx");
        try (InputStream in = Files.newInputStream(source); XSSFWorkbook wb = new XSSFWorkbook(in)) {
            final int AA = 26;
            for (int i = 0; i < wb.getNumberOfSheets(); i++) {
                XSSFSheet sh = wb.getSheetAt(i);
                try { sh.autoSizeColumn(AA); } catch (Throwable ignore) { /* headless/font */ }
                int w = sh.getColumnWidth(AA);
                int min = 30 * 256, max = 120 * 256;
                if (w < min) w = min;
                if (w > max) w = max;
                sh.setColumnWidth(AA, w);
            }
            try (OutputStream o = Files.newOutputStream(tmp)) { wb.write(o); }
            return tmp;
        } catch (Exception e) {
            log.warn("Khong preprocess duoc xlsx ({}): {}", source.getFileName(), e.getMessage());
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            return null;
        }
    }

    /**
     * Convert bat ky file bang tinh (xlsb/xls/csv...) -> .xlsx (de POI doc duoc, vi POI khong doc xlsb).
     * Tra ve file .xlsx tam trong cache; neu input da la .xlsx thi tra ve chinh no.
     */
    public Path toXlsx(Path source) {
        String name = source.getFileName().toString().toLowerCase();
        if (name.endsWith(".xlsx")) return source;
        String soffice = resolveSoffice();
        Path tmpOut = cacheDir.resolve("xlsx-" + UUID.randomUUID());
        Path profile = cacheDir.resolve("prof-" + UUID.randomUUID());
        try {
            Files.createDirectories(tmpOut);
            Files.createDirectories(profile);
            ProcessBuilder pb = new ProcessBuilder(
                    soffice, "--headless", "--norestore", "--convert-to", "xlsx",
                    "--outdir", tmpOut.toString(),
                    userInstallationArg(profile),
                    source.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String logOut = new String(p.getInputStream().readAllBytes());
            boolean done = p.waitFor(180, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); throw new RuntimeException("Convert xlsx qua thoi gian"); }
            if (p.exitValue() != 0) throw new RuntimeException("LibreOffice loi: " + logOut);

            Path produced;
            try (var s = Files.list(tmpOut)) {
                produced = s.filter(f -> f.toString().toLowerCase().endsWith(".xlsx"))
                        .findFirst().orElseThrow(() -> new RuntimeException("Khong tao duoc xlsx (log: " + logOut + ")"));
            }
            Path out = cacheDir.resolve("md-" + UUID.randomUUID() + ".xlsx");
            Files.move(produced, out, StandardCopyOption.REPLACE_EXISTING);
            return out;
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException("Convert xlsx loi: " + e.getMessage(), e);
        } finally {
            deleteDir(tmpOut);
            deleteDir(profile);
        }
    }

    /**
     * Tao tham so -env:UserInstallation voi URI dung chuan file: tren MOI he dieu hanh.
     * Path.toUri() tra ve:
     *   - Unix/Mac: file:///Users/.../prof-uuid
     *   - Windows : file:///C:/.../prof-uuid   (dung dau / va 3 dau gach, tu dong %20-encode)
     * Cach cu ("file://" + path) tao ra "file://C:\\..." tren Windows -> URL sai ->
     * LibreOffice bao loi "bootstrap.ini is corrupt". Bo dau "/" cuoi cho chac.
     */
    private static String userInstallationArg(Path profile) {
        String uri = profile.toAbsolutePath().toUri().toString();
        if (uri.endsWith("/")) uri = uri.substring(0, uri.length() - 1);
        return "-env:UserInstallation=" + uri;
    }

    private String resolveSoffice() {
        List<String> candidates = new ArrayList<>();
        if (configuredPath != null && !configuredPath.isBlank()) candidates.add(configuredPath);
        candidates.add("/Applications/LibreOffice.app/Contents/MacOS/soffice");
        candidates.add("/opt/homebrew/bin/soffice");
        candidates.add("/usr/local/bin/soffice");
        candidates.add("/usr/bin/soffice");
        candidates.add("C:\\Program Files\\LibreOffice\\program\\soffice.exe");
        for (String c : candidates) {
            if (Files.isExecutable(Paths.get(c))) return c;
        }
        for (String c : new String[]{"soffice", "libreoffice"}) {
            if (onPath(c)) return c;
        }
        throw new RuntimeException("Không tìm thấy LibreOffice (soffice). Cài LibreOffice hoặc đặt ddc.libreoffice.path.");
    }

    private boolean onPath(String cmd) {
        try {
            Process p = new ProcessBuilder(cmd, "--version").redirectErrorStream(true).start();
            boolean done = p.waitFor(10, TimeUnit.SECONDS);
            return done && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String cacheKey(Path source) throws IOException {
        long size = Files.size(source);
        long mtime = Files.getLastModifiedTime(source).toMillis();
        String raw = source.toAbsolutePath() + "|" + size + "|" + mtime;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes());
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.substring(0, 32);
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private void deleteDir(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
