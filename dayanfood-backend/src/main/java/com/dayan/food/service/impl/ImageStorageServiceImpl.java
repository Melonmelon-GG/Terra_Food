package com.dayan.food.service.impl;

import com.dayan.food.entity.po.ImageAsset;
import com.dayan.food.entity.vo.ImageExportVO;
import com.dayan.food.image.ImageDimensions;
import com.dayan.food.mapper.AppUserMapper;
import com.dayan.food.mapper.ImageAssetMapper;
import com.dayan.food.security.AuthenticatedActor;
import com.dayan.food.service.ImageStorageService;
import com.dayan.food.service.UploadTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

@Service
public class ImageStorageServiceImpl implements ImageStorageService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImageStorageServiceImpl.class);
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp");

    private final Path uploadDirectory;
    private final long maxImageBytes;
    private final AppUserMapper appUserMapper;
    private final ImageAssetMapper imageAssetMapper;
    private final JdbcTemplate jdbc;
    private final long userBudgetBytes;
    private final int dailyFiles;
    private final long minimumFreeBytes;
    private final @Nullable TransactionTemplate txTemplate;
    private final Semaphore uploadSlots = new Semaphore(4);

    public ImageStorageServiceImpl(
            String uploadDirectory,
            long maxImageBytes,
            AppUserMapper appUserMapper,
            ImageAssetMapper imageAssetMapper,
            JdbcTemplate jdbc,
            long userBudgetBytes,
            int dailyFiles,
            long minimumFreeBytes
    ) {
        this(uploadDirectory, maxImageBytes, appUserMapper, imageAssetMapper, jdbc,
                userBudgetBytes, dailyFiles, minimumFreeBytes, null);
    }

    @Autowired
    public ImageStorageServiceImpl(
            @Value("${app.upload-directory:uploads}") String uploadDirectory,
            @Value("${app.upload.max-image-bytes:5242880}") long maxImageBytes,
            AppUserMapper appUserMapper,
            ImageAssetMapper imageAssetMapper,
            JdbcTemplate jdbc,
            @Value("${app.upload.user-budget-bytes:524288000}") long userBudgetBytes,
            @Value("${app.upload.daily-files:50}") int dailyFiles,
            @Value("${app.upload.minimum-free-bytes:2147483648}") long minimumFreeBytes,
            @Nullable PlatformTransactionManager transactionManager
    ) {
        this.uploadDirectory = Path.of(uploadDirectory).toAbsolutePath().normalize();
        this.maxImageBytes = maxImageBytes;
        this.appUserMapper = appUserMapper;
        this.imageAssetMapper = imageAssetMapper;
        this.jdbc = jdbc;
        this.userBudgetBytes = userBudgetBytes;
        this.dailyFiles = dailyFiles;
        this.minimumFreeBytes = minimumFreeBytes;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    @Override
    public int cleanupOrphans() {
        // Fail closed even if an old deployment accidentally enables the former URL-only cleaner.
        // The maintenance inventory reports candidates; deletion needs verified asset references.
        throw new IllegalStateException("Automatic image deletion is isolated until asset references are verified");
    }

    @Override
    public String store(MultipartFile file) {
        if (!uploadSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "图片上传繁忙，请稍后重试");
        }
        try {
            return storeReserved(file);
        } finally {
            uploadSlots.release();
        }
    }

    private String storeReserved(MultipartFile file) {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("上传图片不能为空");
        }
        if (file.getSize() > maxImageBytes) {
            throw new UploadTooLargeException("上传图片不能超过 5MB");
        }

        String extension = getExtension(file.getOriginalFilename());
        if (!ALLOWED_EXTENSIONS.contains(extension)) {
            throw new IllegalArgumentException("仅支持 jpg、jpeg、png 和 webp 图片");
        }

        String username = AuthenticatedActor.principal().username();
        Path temporary = null;
        Path stored = null;
        boolean registered = false;
        try {
            byte[] content = file.getBytes();
            String detectedExtension = detectImageExtension(content);
            String normalizedExtension = extension.equals("jpeg") ? "jpg" : extension;
            if (!detectedExtension.equals(normalizedExtension)) {
                throw new IllegalArgumentException("图片内容与文件扩展名不一致");
            }
            ImageDimensions dimensions = ImageDimensions.read(content);

            Files.createDirectories(uploadDirectory);
            if (Files.getFileStore(uploadDirectory).getUsableSpace() - file.getSize() < minimumFreeBytes) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "图片存储空间暂时不足");
            }

            String storedName = UUID.randomUUID() + "." + detectedExtension;
            Path target = uploadDirectory.resolve(storedName).normalize();
            if (!target.startsWith(uploadDirectory)) {
                throw new IllegalArgumentException("无效的文件名");
            }

            temporary = Files.createTempFile(uploadDirectory, ".upload-", ".tmp");
            Files.write(temporary, content);
            setWorldReadableIfPosix(temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            stored = target;

            String url = "/uploads/" + storedName;
            long byteSize = file.getSize();
            registerUploadInTransaction(username, url, dimensions, byteSize, target);
            registered = true;
            return url;
        } catch (IOException exception) {
            throw new IllegalStateException("图片保存失败", exception);
        } finally {
            try {
                if (temporary != null) Files.deleteIfExists(temporary);
                if (!registered && stored != null) Files.deleteIfExists(stored);
            } catch (IOException ignored) {
                LOGGER.warn("upload_cleanup_failed");
            }
        }
    }

    private void registerUploadInTransaction(
            String username,
            String url,
            ImageDimensions dimensions,
            long byteSize,
            Path target
    ) {
        Runnable dbWork = () -> {
            var actor = AuthenticatedActor.resolve(appUserMapper, username);
            // Lock only for quota accounting + single asset row insertion, never around disk I/O.
            jdbc.queryForObject("SELECT id FROM image_upload_budget_guard WHERE id=1 FOR UPDATE", Integer.class);
            Long used = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(byte_size),0) FROM image_asset WHERE owner_user_id=?",
                    Long.class, actor.getId());
            Long today = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM image_asset WHERE owner_user_id=? AND created_at>=CURRENT_DATE()",
                    Long.class, actor.getId());
            if (used + byteSize > userBudgetBytes || today >= dailyFiles) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "图片上传额度已用完，请稍后重试或联系管理员");
            }
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            try { Files.deleteIfExists(target); }
                            catch (IOException ignored) { LOGGER.warn("upload_rollback_cleanup_failed"); }
                        }
                    }
                });
            }
            ImageAsset asset = new ImageAsset(url, dimensions.width(), dimensions.height(), actor.getId(), byteSize);
            imageAssetMapper.insert(asset);
            if (dimensions.pixels() > 24_000_000L) {
                imageAssetMapper.markFailed(asset.getId(), "PIXEL_LIMIT");
            }
        };
        if (txTemplate != null) {
            txTemplate.executeWithoutResult(status -> dbWork.run());
        } else {
            dbWork.run();
        }
    }

    @Override
    public ImageExportVO readForExport(String imageUrl) {
        if (imageUrl == null || !imageUrl.startsWith("/uploads/")) {
            throw new IllegalArgumentException("无效的站内图片地址");
        }
        Path target = uploadDirectory.resolve(imageUrl.substring("/uploads/".length())).normalize();
        if (!target.startsWith(uploadDirectory) || !Files.isRegularFile(target)) {
            throw new IllegalArgumentException("站内图片不存在");
        }
        try {
            Path realRoot = uploadDirectory.toRealPath();
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realRoot) || !Files.isRegularFile(realTarget)) {
                throw new IllegalArgumentException("无效的站内图片路径");
            }
            // Reject historical oversized files before allocating. The bounded second read
            // also handles a file growing after the metadata check.
            if (Files.size(realTarget) > maxImageBytes) {
                throw new UploadTooLargeException("图片不能超过配置的大小限制");
            }
            byte[] content;
            try (var input = Files.newInputStream(realTarget)) {
                content = input.readNBytes(Math.toIntExact(Math.min(maxImageBytes, 5_242_880L)) + 1);
            }
            if (content.length > Math.min(maxImageBytes, 5_242_880L)) {
                throw new UploadTooLargeException("图片不能超过配置的大小限制");
            }
            String extension = detectImageExtension(content);
            ImageDimensions dimensions = ImageDimensions.read(content);
            if (dimensions.pixels() > 24_000_000L) {
                throw new IllegalArgumentException("图片像素过多");
            }
            String contentType = extension.equals("jpg") ? "image/jpeg" : "image/" + extension;
            return new ImageExportVO(content, contentType);
        } catch (IOException exception) {
            throw new IllegalStateException("站内图片读取失败", exception);
        }
    }

    private static void setWorldReadableIfPosix(Path path) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    private String getExtension(String filename) {
        if (filename == null || !filename.contains(".")) {
            return "";
        }
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private String detectImageExtension(byte[] content) {
        if (content.length >= 3
                && unsigned(content[0]) == 0xff
                && unsigned(content[1]) == 0xd8
                && unsigned(content[2]) == 0xff) {
            return "jpg";
        }
        if (content.length >= 8
                && unsigned(content[0]) == 0x89
                && content[1] == 'P'
                && content[2] == 'N'
                && content[3] == 'G'
                && unsigned(content[4]) == 0x0d
                && unsigned(content[5]) == 0x0a
                && unsigned(content[6]) == 0x1a
                && unsigned(content[7]) == 0x0a) {
            return "png";
        }
        if (content.length >= 12
                && content[0] == 'R'
                && content[1] == 'I'
                && content[2] == 'F'
                && content[3] == 'F'
                && content[8] == 'W'
                && content[9] == 'E'
                && content[10] == 'B'
                && content[11] == 'P') {
            return "webp";
        }
        throw new IllegalArgumentException("文件内容不是受支持的图片格式");
    }

    private int unsigned(byte value) {
        return Byte.toUnsignedInt(value);
    }
}
