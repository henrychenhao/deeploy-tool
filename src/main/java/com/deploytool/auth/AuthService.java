package com.deploytool.auth;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** 本地面板登录：不设弱默认密码，未配置时每次启动生成随机密码并打印一次。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    public static final String SESSION_USER = "AUTH_USER";
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";

    private final AuthProperties props;
    private String effectivePassword;

    @PostConstruct
    public void init() {
        String configured = props.getPassword();
        if (configured != null && !configured.isBlank()) {
            effectivePassword = configured;
            log.info("面板登录已启用，用户: {}", props.getUsername());
        } else {
            effectivePassword = randomPassword(16);
            log.warn("============================================================");
            log.warn("未配置 DEPLOY_AUTH_PASSWORD，已生成随机登录密码：{}", effectivePassword);
            log.warn("请在启动日志中保存该密码；重启后若仍不配置会再次随机生成。");
            log.warn("============================================================");
        }
    }

    public boolean isEnabled() {
        return props.isEnabled();
    }

    public String username() {
        return props.getUsername();
    }

    /** 恒定时间比较，避免通过响应时间推断密码。 */
    public boolean check(String user, String password) {
        if (user == null || password == null) {
            return false;
        }
        return constantEquals(user, props.getUsername())
                && constantEquals(password, effectivePassword);
    }

    public String currentUser(HttpSession session) {
        if (session == null || !props.isEnabled()) {
            return null;
        }
        Object value = session.getAttribute(SESSION_USER);
        return value instanceof String s ? s : null;
    }

    private static boolean constantEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String randomPassword(int length) {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
