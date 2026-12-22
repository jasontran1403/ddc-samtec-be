package com.ddc.reconcile.storage;

import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.config.StorageProperties;
import com.ddc.reconcile.common.enums.FlowType;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Chiu trach nhiem quy doi duong dan tuong doi -> duong dan tuyet doi tren o dia,
 * va bao dam moi duong dan deu nam trong thu muc goc (chong path traversal).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PathResolver {

    private final StorageProperties props;
    private Path baseDir;
    private Path stagingDir;

    @PostConstruct
    void init() throws IOException {
        baseDir = Paths.get(props.getBaseDir()).toAbsolutePath().normalize();
        stagingDir = baseDir.resolve(".staging");
        Files.createDirectories(baseDir);
        Files.createDirectories(baseDir.resolve(".meta"));
        Files.createDirectories(stagingDir);
        // KHONG tao san Nhap-khau/Xuat-khau o day nua.
        // Thu muc luong cua tung user (u<id>/Nhap-khau, u<id>/Xuat-khau)
        // chi duoc tao khi user dang ky tai khoan (xem AuthController.register).
        log.info("Storage base dir = {}", baseDir);
    }

    public Path base() {
        return baseDir;
    }

    public Path staging() {
        return stagingDir;
    }

    public Path flowRoot(FlowType flow) {
        return baseDir.resolve(flow.folderName());
    }

    /** Quy doi relativePath (vd "Nhap-khau/12.2026/04.12/LG.../file.pdf") -> Path tuyet doi, co kiem tra. */
    public Path resolveSafe(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw ApiException.badRequest("Duong dan rong");
        }
        String cleaned = relativePath.replace("\\", "/").trim();
        if (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        Path resolved = baseDir.resolve(cleaned).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw ApiException.badRequest("Duong dan khong hop le: " + relativePath);
        }
        return resolved;
    }

    /** Lay relativePath (chuan "/") tu Path tuyet doi. */
    public String toRelative(Path absolute) {
        return baseDir.relativize(absolute.toAbsolutePath().normalize())
                .toString().replace("\\", "/");
    }
}
