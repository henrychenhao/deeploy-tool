package com.deploytool.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 面板登录配置，对应 application.yml 中的 deploy-tool.auth。 */
@Component
@ConfigurationProperties(prefix = "deploy-tool.auth")
public class AuthProperties {

    /** 是否启用登录；仅开发调试时可关闭。 */
    private boolean enabled = true;

    private String username = "admin";

    /** 留空表示启动时生成随机密码。 */
    private String password = "";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }
}
