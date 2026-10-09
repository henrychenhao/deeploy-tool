package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 服务器节点（一个项目通常对应一台）
 */
@Data
@Entity
@Table(name = "server_node")
public class ServerNode {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 显示名，如"测试环境-项目A" */
    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String host;

    @Column(nullable = false)
    private Integer port = 22;

    @Column(nullable = false)
    private String username;

    /** AES-GCM 加密后的 SSH 登录密码，密钥在本地 data/secret.key */
    @Column(length = 512)
    private String passwordEnc;

    /** AES-GCM 加密后的 sudo 密码（可选）；配置后重启命令自动用 sudo -S 提权 */
    @Column(length = 512)
    private String sudoPwdEnc;

    /** 是否启用 sudo 提权执行重启命令 */
    @Column(nullable = false)
    private Boolean sudoEnabled = false;

    private String remark;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;

    @PrePersist
    public void prePersist() {
        this.createTime = LocalDateTime.now();
        this.updateTime = this.createTime;
    }

    @PreUpdate
    public void preUpdate() {
        this.updateTime = LocalDateTime.now();
    }
}
