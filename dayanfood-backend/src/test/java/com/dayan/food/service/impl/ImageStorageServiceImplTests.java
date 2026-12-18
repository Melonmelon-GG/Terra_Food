package com.dayan.food.service.impl;

import com.dayan.food.entity.enums.UserRole;
import com.dayan.food.entity.po.ImageAsset;
import com.dayan.food.mapper.AppUserMapper;
import com.dayan.food.mapper.ImageAssetMapper;
import com.dayan.food.support.TestActors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ImageStorageServiceImplTests {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        TestActors.clear();
    }

    @Test
    void storeSetsWorldReadablePosixPermissionsAndPersistsOwnerInSingleInsert() throws Exception {
        var userMapper = mock(AppUserMapper.class);
        var imageAssetMapper = mock(ImageAssetMapper.class);
        var jdbc = mock(JdbcTemplate.class);
        TestActors.bind(userMapper, "uploader", 1L, UserRole.USER);

        when(jdbc.queryForObject(eq("SELECT id FROM image_upload_budget_guard WHERE id=1 FOR UPDATE"), eq(Integer.class)))
                .thenReturn(1);
        when(jdbc.queryForObject(contains("SUM(byte_size)"), eq(Long.class), eq(1L))).thenReturn(0L);
        when(jdbc.queryForObject(contains("COUNT(*)"), eq(Long.class), eq(1L))).thenReturn(0L);

        var service = new ImageStorageServiceImpl(
                tempDir.toString(),
                5_242_880L,
                userMapper,
                imageAssetMapper,
                jdbc,
                524_288_000L,
                50,
                0L
        );

        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        var multipart = new MockMultipartFile("file", "sample.png", "image/png", png.toByteArray());

        TransactionSynchronizationManager.initSynchronization();
        String url = service.store(multipart);
        assertTrue(url.startsWith("/uploads/") && url.endsWith(".png"));

        verify(imageAssetMapper).insert(argThat((ImageAsset asset) ->
                url.equals(asset.getOriginalUrl()) && asset.getOwnerUserId().equals(1L) && asset.getByteSize() == multipart.getSize()));
        verify(jdbc, never()).update(contains("UPDATE image_asset"), any(), any(), any());

        Path stored = tempDir.resolve(url.substring("/uploads/".length()));
        assertTrue(Files.isRegularFile(stored));
        if (Files.getFileStore(stored).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(stored);
            assertEquals(Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.OTHERS_READ
            ), perms);
        }
    }

    @Test
    void storeDeletesWrittenFileWhenQuotaExceeded() throws Exception {
        var userMapper = mock(AppUserMapper.class);
        var imageAssetMapper = mock(ImageAssetMapper.class);
        var jdbc = mock(JdbcTemplate.class);
        TestActors.bind(userMapper, "uploader", 1L, UserRole.USER);

        when(jdbc.queryForObject(eq("SELECT id FROM image_upload_budget_guard WHERE id=1 FOR UPDATE"), eq(Integer.class)))
                .thenReturn(1);
        when(jdbc.queryForObject(contains("SUM(byte_size)"), eq(Long.class), eq(1L))).thenReturn(0L);
        when(jdbc.queryForObject(contains("COUNT(*)"), eq(Long.class), eq(1L))).thenReturn(50L);

        var service = new ImageStorageServiceImpl(
                tempDir.toString(),
                5_242_880L,
                userMapper,
                imageAssetMapper,
                jdbc,
                524_288_000L,
                50,
                0L
        );

        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        var multipart = new MockMultipartFile("file", "sample.png", "image/png", png.toByteArray());

        var ex = assertThrows(ResponseStatusException.class, () -> service.store(multipart));
        assertEquals(429, ex.getStatusCode().value());
        verifyNoInteractions(imageAssetMapper);
        try (var files = Files.list(tempDir)) {
            assertEquals(0, files.count(), "Rejected upload must not leave orphaned files on disk");
        }
    }
}
