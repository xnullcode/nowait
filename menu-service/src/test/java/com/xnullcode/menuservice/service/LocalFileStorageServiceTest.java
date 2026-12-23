package com.xnullcode.menuservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalFileStorageServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void allowsSafeImageExtensionsAndDeletesWithinTenantDir() throws Exception {
        LocalFileStorageService storage = new LocalFileStorageService(tempDir);

        MockMultipartFile png = new MockMultipartFile(
                "image", "photo.PNG", "image/png", new byte[]{1, 2, 3});
        MockMultipartFile jpg = new MockMultipartFile(
                "image", "latte.jpg", "image/jpeg", new byte[]{4, 5, 6});
        MockMultipartFile webp = new MockMultipartFile(
                "image", "cake.webp", "image/webp", new byte[]{7, 8, 9});

        String pngUrl = storage.storeFile(10L, png);
        String jpgUrl = storage.storeFile(10L, jpg);
        String webpUrl = storage.storeFile(10L, webp);

        assertThat(pngUrl).startsWith("/uploads/10/products/").endsWith(".png");
        assertThat(jpgUrl).startsWith("/uploads/10/products/").endsWith(".jpg");
        assertThat(webpUrl).startsWith("/uploads/10/products/").endsWith(".webp");

        Path pngPath = tempDir.resolve("10/products").resolve(Path.of(pngUrl).getFileName());
        assertThat(Files.exists(pngPath)).isTrue();

        storage.deleteFile(10L, pngUrl);
        assertThat(Files.exists(pngPath)).isFalse();
    }

    @Test
    void rejectsUnsafeExtensionsAndMismatchedMimeTypes() {
        LocalFileStorageService storage = new LocalFileStorageService(tempDir);

        MockMultipartFile html = new MockMultipartFile("image", "xss.html", "text/html", "<script/>".getBytes());
        MockMultipartFile svg = new MockMultipartFile("image", "xss.svg", "image/svg+xml", "<svg/>".getBytes());
        MockMultipartFile exe = new MockMultipartFile("image", "run.sh", "application/x-sh", "#!/bin/sh".getBytes());
        MockMultipartFile spoofedPng = new MockMultipartFile("image", "fake.png", "image/svg+xml", "<svg/>".getBytes());
        MockMultipartFile noExt = new MockMultipartFile("image", "noext", "image/png", new byte[]{1});

        assertThatThrownBy(() -> storage.storeFile(10L, html)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.storeFile(10L, svg)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.storeFile(10L, exe)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.storeFile(10L, spoofedPng)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.storeFile(10L, noExt)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deleteFileSkipsAssetsAndPreventsTraversalOrSymlinkEscape() throws Exception {
        LocalFileStorageService storage = new LocalFileStorageService(tempDir);

        // Create a file outside tenant 10's directory
        Path victimFile = tempDir.resolve("victim.txt");
        Files.writeString(victimFile, "do not delete");

        Path tenantDir = tempDir.resolve("10/products");
        Files.createDirectories(tenantDir);
        Path symlink = tenantDir.resolve("escape.png");
        Files.createSymbolicLink(symlink, victimFile);

        storage.deleteFile(10L, "/assets/default_items/masala_chai.png");
        storage.deleteFile(10L, "/uploads/10/products/../../victim.txt");
        storage.deleteFile(10L, "/uploads/10/products/escape.png");

        assertThat(Files.exists(victimFile)).isTrue();
        assertThat(Files.exists(symlink)).isTrue();
    }

    @Test
    void cloudinaryStubRefusesSilentNoOpDelete() {
        CloudinaryStorageService stub = new CloudinaryStorageService();
        assertThatThrownBy(() -> stub.deleteFile(10L, "https://res.cloudinary.com/demo/image/upload/x.png"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
