package com.xnullcode.menuservice.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@Profile({"local", "default"})
public class LocalFileStorageService implements StorageService {

    private static final Logger log = LoggerFactory.getLogger(LocalFileStorageService.class);
    private static final Map<String, Set<String>> ALLOWED_EXTENSIONS_TO_MIME = Map.of(
            ".png", Set.of("image/png"),
            ".jpg", Set.of("image/jpeg"),
            ".jpeg", Set.of("image/jpeg"),
            ".webp", Set.of("image/webp")
    );

    private final Path baseUploadDir;

    public LocalFileStorageService() {
        this(Paths.get("uploads"));
    }

    public LocalFileStorageService(Path baseUploadDir) {
        this.baseUploadDir = baseUploadDir.toAbsolutePath().normalize();
    }

    private Path resolveOwnerDir(Long ownerId, boolean create) throws IOException {
        if (ownerId == null) {
            throw new IllegalArgumentException("Owner ID is required");
        }
        Path ownerDir = baseUploadDir.resolve(ownerId.toString()).resolve("products").normalize();
        if (!ownerDir.startsWith(baseUploadDir)) {
            throw new IllegalArgumentException("Invalid tenant upload directory");
        }
        if (create && !Files.exists(ownerDir)) {
            Files.createDirectories(ownerDir);
        }
        return Files.exists(ownerDir) ? ownerDir.toRealPath() : ownerDir;
    }

    private String validateAndExtractExtension(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Uploaded file is empty");
        }
        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || !originalFilename.contains(".")) {
            throw new IllegalArgumentException("File must have a valid image extension (.png, .jpg, .jpeg, .webp)");
        }
        String extension = originalFilename
                .substring(originalFilename.lastIndexOf("."))
                .toLowerCase(Locale.ROOT);
        Set<String> allowedMimes = ALLOWED_EXTENSIONS_TO_MIME.get(extension);
        if (allowedMimes == null) {
            throw new IllegalArgumentException("Unsupported image extension: " + extension);
        }

        String contentType = file.getContentType();
        if (contentType == null) {
            throw new IllegalArgumentException("Image content type is required");
        }
        String normalizedMime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!allowedMimes.contains(normalizedMime)) {
            throw new IllegalArgumentException("Unsupported or mismatched MIME type: " + normalizedMime);
        }
        return extension;
    }

    @Override
    public String storeFile(Long ownerId, MultipartFile file) throws IOException {
        String extension = validateAndExtractExtension(file);
        String newFilename = UUID.randomUUID() + extension;

        Path ownerRealPath = resolveOwnerDir(ownerId, true);
        Path targetPath = ownerRealPath.resolve(newFilename).normalize();
        if (!targetPath.startsWith(ownerRealPath)) {
            throw new IllegalArgumentException("Invalid target file path");
        }

        Files.copy(file.getInputStream(), targetPath, StandardCopyOption.REPLACE_EXISTING);
        return "/uploads/" + ownerId + "/products/" + newFilename;
    }

    @Override
    public void deleteFile(Long ownerId, String fileUrl) {
        if (fileUrl == null || fileUrl.isBlank() || fileUrl.startsWith("/assets/")) {
            return;
        }
        try {
            Path ownerRealPath = resolveOwnerDir(ownerId, false);
            if (!Files.exists(ownerRealPath)) {
                return;
            }
            Path urlPath = Paths.get(fileUrl).getFileName();
            if (urlPath == null) {
                return;
            }
            String filename = urlPath.toString();
            if (filename.isBlank() || filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
                log.warn("Rejected unsafe file delete path for owner {}: {}", ownerId, fileUrl);
                return;
            }
            Path filePath = ownerRealPath.resolve(filename).normalize();
            if (!filePath.startsWith(ownerRealPath)) {
                log.warn("Rejected path traversal delete attempt for owner {}: {}", ownerId, fileUrl);
                return;
            }
            if (Files.exists(filePath) && !filePath.toRealPath().startsWith(ownerRealPath)) {
                log.warn("Rejected symlink escape delete attempt for owner {}: {}", ownerId, fileUrl);
                return;
            }
            Files.deleteIfExists(filePath);
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Failed to delete file '{}' for owner {}: {}", fileUrl, ownerId, e.getMessage());
        }
    }
}
