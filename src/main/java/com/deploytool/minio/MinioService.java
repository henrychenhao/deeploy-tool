package com.deploytool.minio;

import com.deploytool.crypto.CryptoService;
import com.deploytool.entity.MinioConfig;
import com.deploytool.repo.MinioConfigRepo;
import io.minio.MinioClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * MinIO 版本库封装：上传/下载/删除/测试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MinioService {

    private final MinioConfigRepo configRepo;
    private final CryptoService crypto;

    public MinioConfig getConfig() {
        return configRepo.findById(MinioConfig.DEFAULT_ID).orElse(null);
    }

    /** 四项都齐全才算启用，避免半截配置导致部署中途报 MinIO 错误。 */
    public boolean isConfigured() {
        MinioConfig c = getConfig();
        return c != null
                && hasText(c.getEndpoint())
                && hasText(c.getAccessKey())
                && hasText(c.getSecretKeyEnc())
                && hasText(c.getBucket());
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private MinioClient client(MinioConfig cfg) throws Exception {
        return MinioClient.builder()
                .endpoint(cfg.getEndpoint())
                .credentials(cfg.getAccessKey(), crypto.decrypt(cfg.getSecretKeyEnc()))
                .build();
    }

    /** 测试连接：bucket 是否存在 */
    public String testConnection(MinioConfig cfg) {
        try {
            MinioClient client = client(cfg);
            boolean exists = client.bucketExists(
                    io.minio.BucketExistsArgs.builder().bucket(cfg.getBucket()).build());
            return exists ? "连接成功，bucket[" + cfg.getBucket() + "]存在"
                    : "连接成功，但 bucket[" + cfg.getBucket() + "]不存在";
        } catch (Exception e) {
            return "连接失败: " + e.getMessage();
        }
    }

    /** 上传本地文件到 MinIO，objectKey 形如 versions/{serviceId}/{version}-{jarName} */
    public void upload(Path localFile, String objectKey) throws Exception {
        MinioConfig cfg = getConfig();
        if (cfg == null) {
            throw new IllegalStateException("MinIO 未配置");
        }
        try (InputStream in = Files.newInputStream(localFile)) {
            client(cfg).putObject(io.minio.PutObjectArgs.builder()
                    .bucket(cfg.getBucket())
                    .object(objectKey)
                    .stream(in, Files.size(localFile), -1)
                    .contentType("application/java-archive")
                    .build());
        }
    }

    /** 下载 MinIO 对象到本地文件 */
    public void download(String objectKey, Path dest) throws Exception {
        MinioConfig cfg = getConfig();
        if (cfg == null) {
            throw new IllegalStateException("MinIO 未配置");
        }
        Files.createDirectories(dest.getParent());
        try (InputStream in = client(cfg).getObject(io.minio.GetObjectArgs.builder()
                .bucket(cfg.getBucket())
                .object(objectKey)
                .build())) {
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 删除对象（不存在时忽略） */
    public void delete(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            MinioConfig cfg = getConfig();
            if (cfg == null) {
                return;
            }
            client(cfg).removeObject(io.minio.RemoveObjectArgs.builder()
                    .bucket(cfg.getBucket())
                    .object(objectKey)
                    .build());
        } catch (Exception e) {
            log.warn("删除 MinIO 对象失败: {}", objectKey, e);
        }
    }
}