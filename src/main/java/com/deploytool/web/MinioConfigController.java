package com.deploytool.web;

import com.deploytool.crypto.CryptoService;
import com.deploytool.dto.Vos;
import com.deploytool.entity.MinioConfig;
import com.deploytool.minio.MinioService;
import com.deploytool.repo.MinioConfigRepo;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/minio")
@RequiredArgsConstructor
public class MinioConfigController {

    private final MinioConfigRepo configRepo;
    private final CryptoService crypto;
    private final MinioService minioService;

    @Value("${deploy-tool.version-dir:./data/versions}")
    private String versionDir;

    @GetMapping("/config")
    public Vos.MinioConfigVo getConfig() {
        MinioConfig c = configRepo.findById(MinioConfig.DEFAULT_ID).orElse(null);
        if (!minioService.isConfigured()) {
            return new Vos.MinioConfigVo(
                    false,
                    c == null ? null : c.getEndpoint(),
                    c == null ? null : c.getAccessKey(),
                    c == null ? null : c.getBucket(),
                    c != null && c.getSecretKeyEnc() != null && !c.getSecretKeyEnc().isEmpty(),
                    "未启用 MinIO：版本快照存本地文件夹 " + versionDir + "/服务ID，无需额外环境");
        }
        return new Vos.MinioConfigVo(true, c.getEndpoint(), c.getAccessKey(), c.getBucket(), true,
                "已启用 MinIO：部署/回滚时自动归档产物版本（jar / 镜像包）");
    }

    /** Endpoint 留空表示关闭 MinIO、回到本地文件夹；已有配置会被删除。 */
    @PostMapping("/config")
    public Vos.MinioConfigVo save(@RequestBody Vos.MinioConfigRequest req) {
        MinioConfig existing = configRepo.findById(MinioConfig.DEFAULT_ID).orElse(null);

        if (req.endpoint() == null || req.endpoint().isBlank()) {
            if (existing != null) {
                configRepo.delete(existing);
            }
            return getConfig();
        }
        if (req.accessKey() == null || req.accessKey().isBlank()
                || req.bucket() == null || req.bucket().isBlank()) {
            throw new IllegalArgumentException("AccessKey 和 Bucket 不能为空");
        }

        MinioConfig c = existing == null ? new MinioConfig() : existing;
        c.setEndpoint(req.endpoint().trim());
        c.setAccessKey(req.accessKey().trim());
        c.setBucket(req.bucket().trim());

        if (req.secretKey() != null && !req.secretKey().isEmpty()) {
            try {
                c.setSecretKeyEnc(crypto.encrypt(req.secretKey()));
            } catch (Exception e) {
                throw new RuntimeException("SecretKey 加密失败: " + e.getMessage(), e);
            }
        } else if (c.getSecretKeyEnc() == null || c.getSecretKeyEnc().isEmpty()) {
            throw new IllegalArgumentException("首次启用 MinIO 必须填写 SecretKey");
        }

        configRepo.save(c);
        return getConfig();
    }

    @PostMapping("/test")
    public Vos.Result test(@RequestBody Vos.MinioConfigRequest req) {
        MinioConfig c = new MinioConfig();
        c.setEndpoint(req.endpoint());
        c.setAccessKey(req.accessKey());
        c.setBucket(req.bucket());
        if (req.secretKey() == null || req.secretKey().isEmpty()) {
            // 留空时复用已保存的密钥
            MinioConfig existing = configRepo.findById(MinioConfig.DEFAULT_ID).orElse(null);
            if (existing == null || existing.getSecretKeyEnc() == null || existing.getSecretKeyEnc().isEmpty()) {
                return Vos.Result.fail("SecretKey 为空，请填写后测试");
            }
            c.setSecretKeyEnc(existing.getSecretKeyEnc());
        } else {
            try {
                c.setSecretKeyEnc(crypto.encrypt(req.secretKey()));
            } catch (Exception e) {
                return Vos.Result.fail("SecretKey 加密失败: " + e.getMessage());
            }
        }
        String msg = minioService.testConnection(c);
        return msg.startsWith("连接成功") ? Vos.Result.ok(msg) : Vos.Result.fail(msg);
    }
}
