package com.deploytool.crypto;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 密码 AES-GCM 加解密。
 * 密钥文件 {data-dir}/secret.key 首次启动自动生成，仅存在本机。
 * 丢掉密钥文件 = 所有已存密码无法解密，只能重新录入。
 */
@Slf4j
@Service
public class CryptoService {

    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int KEY_BITS = 256;

    @Value("${deploy-tool.data-dir:./data}")
    private String dataDir;

    private SecretKey key;

    @PostConstruct
    public void init() throws Exception {
        Path dir = Paths.get(dataDir);
        Files.createDirectories(dir);
        Path keyFile = dir.resolve("secret.key");
        if (Files.exists(keyFile)) {
            key = new SecretKeySpec(Files.readAllBytes(keyFile), "AES");
        } else {
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(KEY_BITS, new SecureRandom());
            key = gen.generateKey();
            Files.write(keyFile, key.getEncoded());
            log.info("已生成新的密码加密密钥: {}", keyFile.toAbsolutePath());
        }
    }

    /** 明文 -> Base64(iv + 密文) */
    public String encrypt(String plain) throws Exception {
        if (plain == null || plain.isEmpty()) {
            return "";
        }
        byte[] iv = new byte[GCM_IV_LEN];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] enc = cipher.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + enc.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(enc, 0, out, iv.length, enc.length);
        return Base64.getEncoder().encodeToString(out);
    }

    /** Base64(iv + 密文) -> 明文 */
    public String decrypt(String encoded) throws Exception {
        if (encoded == null || encoded.isEmpty()) {
            return "";
        }
        byte[] all = Base64.getDecoder().decode(encoded);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, all, 0, GCM_IV_LEN));
        byte[] plain = cipher.doFinal(all, GCM_IV_LEN, all.length - GCM_IV_LEN);
        return new String(plain, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 便捷方法：密钥文件是否存在（用于前端提醒） */
    public boolean keyFileExists() {
        try {
            return Files.exists(Paths.get(dataDir, "secret.key"));
        } catch (Exception e) {
            return false;
        }
    }
}
