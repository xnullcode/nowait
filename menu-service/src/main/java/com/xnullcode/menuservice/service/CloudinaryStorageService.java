package com.xnullcode.menuservice.service;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * Placeholder storage service for the {@code cloudinary} Spring profile.
 * Not active by default; configure Cloudinary SDK dependencies and credentials
 * (CLOUDINARY_CLOUD_NAME, CLOUDINARY_API_KEY, CLOUDINARY_API_SECRET) before
 * enabling {@code spring.profiles.active=cloudinary}.
 */
@Service
@Profile("cloudinary")
public class CloudinaryStorageService implements StorageService {

    @Override
    public String storeFile(Long ownerId, MultipartFile file) throws IOException {
        throw new UnsupportedOperationException(
                "Cloudinary storage is not configured; provide credentials and implementation before activating the 'cloudinary' profile");
    }

    @Override
    public void deleteFile(Long ownerId, String fileUrl) {
        if (fileUrl == null || fileUrl.isBlank() || fileUrl.startsWith("/assets/")) {
            return;
        }
        throw new UnsupportedOperationException(
                "Cloudinary deletion is not configured; refusing to silently no-op delete for " + fileUrl);
    }
}
