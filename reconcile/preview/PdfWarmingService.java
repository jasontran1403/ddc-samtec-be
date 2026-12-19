package com.ddc.reconcile.preview;

import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chay ngam: quet tat ca file Office va convert san ra PDF cache.
 * - File da cache -> bo qua (toPdf tra ve ngay).
 * - File dang duoc user convert -> dung chung ket qua (toPdf dedup), khong convert lai.
 * - User mo file chua kip warm -> request cua user tu convert; warm toi file do thi thay da co -> bo qua.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PdfWarmingService {

    private final PdfConversionService conversion;
    private final PathResolver paths;

    private static final Set<String> EXTS = Set.of("xlsx", "xls", "xlsm", "xlsb", "doc", "docx");
    private final AtomicBoolean running = new AtomicBoolean(false);

    // Warm lan 1: khi app khoi dong xong
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        warmAsync();
    }

    // Warm lan 2: goi tu UploadSessionService sau khi user upload (commit) xong
    public void warmAsync() {
        if (!running.compareAndSet(false, true)) return; // dang chay thi bo qua
        Thread t = new Thread(() -> {
            try {
                warm();
            } catch (Exception e) {
                log.warn("Warm-up loi: {}", e.getMessage());
            } finally {
                running.set(false);
            }
        }, "pdf-warmer");
        t.setDaemon(true);
        t.start();
    }

    private void warm() {
        int[] count = {0, 0}; // {converted/ensured, skipped-cached}
        for (FlowType flow : FlowType.values()) {
            Path root = paths.flowRoot(flow);
            if (!Files.isDirectory(root)) continue;
            try (var stream = Files.walk(root)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> EXTS.contains(ext(p)))
                        .forEach(p -> {
                            try {
                                if (conversion.isCached(p)) { count[1]++; return; }
                                conversion.toPdf(p); // convert + cache (dedup voi request user)
                                count[0]++;
                            } catch (Exception e) {
                                log.debug("Warm bo qua {}: {}", p.getFileName(), e.getMessage());
                            }
                        });
            } catch (IOException e) {
                log.warn("Khong quet duoc {}: {}", root, e.getMessage());
            }
        }
        if (count[0] > 0) log.info("Warm-up PDF xong: convert {} file, da co san {} file", count[0], count[1]);
    }

    private String ext(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot >= 0 ? n.substring(dot + 1).toLowerCase() : "";
    }
}
