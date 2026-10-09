package com.deploytool.web;

import com.deploytool.crypto.CryptoService;
import com.deploytool.dto.Vos;
import com.deploytool.entity.MinioConfig;
import com.deploytool.minio.MinioService;
import com.deploytool.repo.MinioConfigRepo;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/minio")
@RequiredArgsConstructor
public class MinioConfigController {

    private final MinioConfigRepo configRepo;
    private final CryptoService crypto;
    private final MinioService minioService;

    @GetMapping("/config")
    public Vos.MinioConfigVo getConfig() {
        MinioConfig c = configRepo.findById(MinioConfig.DEFAULT_ID).orElse(null);
        if (c == null) {
            return new Vos.MinioConfigVo(false, null, null, null, false,
                    "尚未配置 MinIO；配置后 jar 版本归档到 MinIO，不再占用本地/服务器磁盘");
        }
        return new Vos.MinioConfigVo(true, c.getEndpoint(), c.getAccessKey(), c.getBucket(),
                c.getSecretKeyEnc() != null && !c.getSecretKeyEnc().isEmpty(),
                "已配置，部署/回滚时自动归档 jar 版本");
    }

    @PostMapping("/config")
    public Vos.MinioConfigVo save(@RequestBody Vos.MinioConfigRequest req) {
        MinioConfig c = configRepo.findById(MinioConfig.DEFAULT_ID).orElse(null);
        if (c == null) {
            c = new MinioConfig();
        }
        c.setEndpoint(req.endpoint());
        c.setAccessKey(req.accessKey());
        c.setBucket(req.bucket());
        if (req.secretKey() != null && !req.secretKey().isEmpty()) {
            try {
                c.setSecretKeyEnc(crypto.encrypt(req.secretKey()));
            } catch (Exception e) {
                throw new RuntimeException("SecretKey 加密失败: " + e.getMessage(), e);
            }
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