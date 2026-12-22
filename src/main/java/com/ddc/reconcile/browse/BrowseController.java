package com.ddc.reconcile.browse;

import com.ddc.reconcile.browse.dto.FolderContent;
import com.ddc.reconcile.browse.dto.FolderNode;
import com.ddc.reconcile.browse.dto.SearchResult;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.preview.PdfConversionService;
import com.ddc.reconcile.storage.PathResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/browse")
@RequiredArgsConstructor
public class BrowseController {

    private final BrowseService browseService;
    private final PathResolver paths;
    private final PdfConversionService pdfConversion;

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "pdf", "application/pdf",
            "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xls", "application/vnd.ms-excel",
            "xlsb", "application/vnd.ms-excel.sheet.binary.macroEnabled.12",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "doc", "application/msword"
    );

    @GetMapping("/tree")
    public ApiResponse<List<FolderNode>> tree(@RequestParam FlowType flow,
                                              @RequestParam(required = false) Long ownerId) {
        return ApiResponse.ok(browseService.tree(flow, ownerId));
    }

    @GetMapping("/content")
    public ApiResponse<FolderContent> content(@RequestParam Long folderId) {
        return ApiResponse.ok(browseService.content(folderId));
    }

    @GetMapping("/search")
    public ApiResponse<SearchResult> search(@RequestParam FlowType flow, @RequestParam String q,
                                            @RequestParam(required = false) Long ownerId) {
        return ApiResponse.ok(browseService.search(flow, q, ownerId));
    }

    /** Xoa 1 file: data xu ly + ban ghi DB + file tren o dia. */
    @DeleteMapping("/file")
    public ApiResponse<Map<String, Object>> deleteFile(@RequestParam String path) {
        browseService.deleteFile(path);
        return ApiResponse.ok(Map.of("deleted", true), "Đã xóa file");
    }

    /** Tra file goc (download / preview truc tiep). */
    @GetMapping("/file")
    public ResponseEntity<Resource> file(@RequestParam String path,
                                         @RequestParam(defaultValue = "false") boolean download) {
        Path abs = paths.resolveSafe(path);
        if (!Files.isRegularFile(abs)) throw ApiException.notFound("Khong tim thay file: " + path);
        String name = abs.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase() : "";
        String contentType = CONTENT_TYPES.getOrDefault(ext, probe(abs));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition(download, name))
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .contentType(MediaType.parseMediaType(contentType))
                .body(new FileSystemResource(abs));
    }

    /** Convert (xlsx/xls/doc/docx...) -> PDF bang LibreOffice roi tra ve de preview giong Excel. */
    @GetMapping("/file-pdf")
    public ResponseEntity<Resource> filePdf(@RequestParam String path) {
        Path abs = paths.resolveSafe(path);
        if (!Files.isRegularFile(abs)) throw ApiException.notFound("Khong tim thay file: " + path);
        Path pdf = pdfConversion.toPdf(abs);
        String name = abs.getFileName().toString().replaceAll("\\.[^.]+$", "") + ".pdf";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition(false, name))
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .contentType(MediaType.APPLICATION_PDF)
                .body(new FileSystemResource(pdf));
    }

    /** Render 1 trang PDF thanh anh PNG (fallback khi pdf.js hien trang trang tren web). */
    @GetMapping("/file-page-image")
    public ResponseEntity<byte[]> filePageImage(@RequestParam String path,
                                                @RequestParam(defaultValue = "0") int page) {
        Path abs = paths.resolveSafe(path);
        if (!Files.isRegularFile(abs)) throw ApiException.notFound("Khong tim thay file: " + path);
        Path pdf = pdfConversion.toPdf(abs);
        try (org.apache.pdfbox.pdmodel.PDDocument doc = org.apache.pdfbox.Loader.loadPDF(pdf.toFile())) {
            int n = doc.getNumberOfPages();
            if (page < 0 || page >= n) throw ApiException.notFound("Trang khong ton tai"); // de FE biet het trang
            org.apache.pdfbox.rendering.PDFRenderer r = new org.apache.pdfbox.rendering.PDFRenderer(doc);
            java.awt.image.BufferedImage img = r.renderImageWithDPI(page, 150, org.apache.pdfbox.rendering.ImageType.RGB);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(img, "png", bos);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .header(HttpHeaders.CACHE_CONTROL, "max-age=3600")
                    .header("X-Total-Pages", String.valueOf(n))
                    .body(bos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException("Khong render duoc trang PDF: " + e.getMessage(), e);
        }
    }

    private String disposition(boolean download, String name) {
        // filename="..." chi duoc chua ASCII (Tomcat tu choi ky tu ngoai 0-255 nhu 'Đ').
        // Ten day du (co dau) dat o filename*=UTF-8'' da duoc encode.
        String ascii = name.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "_");
        return (download ? "attachment" : "inline") +
                "; filename=\"" + ascii + "\"" +
                "; filename*=UTF-8''" + URLEncoder.encode(name, StandardCharsets.UTF_8);
    }

    private String probe(Path p) {
        try {
            String t = Files.probeContentType(p);
            return t != null ? t : "application/octet-stream";
        } catch (IOException e) {
            return "application/octet-stream";
        }
    }
}
