package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部署在服务器上的服务（一个 jar 包）
 */
@Data
@Entity
@Table(name = "app_service")
public class AppService {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long serverId;

    /** 服务名，如"ERP服务" */
    @Column(nullable = false)
    private String name;

    /** 部署后的目标文件名，必须和 start.sh 里引用的名字一致 */
    @Column(nullable = false)
    private String jarName;

    /** 服务器上的部署目录（绝对路径），jar 和 start.sh 都在这里 */
    @Column(nullable = false)
    private String deployDir;

    /** 重启命令，在该目录下执行，默认 sh start.sh */
    @Column(nullable = false)
    private String startCommand = "sh start.sh";

    /** 部署前是否自动备份旧 jar */
    @Column(nullable = false)
    private Boolean backupEnabled = true;

    /** 服务器上保留的备份版本数量（含当前版本），超出自动清理最旧的 */
    @Column(nullable = false)
    private Integer keepVersions = 5;

    /** 本地项目根目录（可选）；配置后部署时可自动抓取 target 下最新 jar */
    private String localProjectPath;

    /** 构建命令（选配）；配置后部署页可选「构建并部署」，如 mvn clean install -DskipTests */
    private String buildCommand;

    /** 部署后健康检查地址（可选，在服务器上 curl），如 http://localhost:8080/actuator/health */
    private String healthCheckUrl;

    /** 健康检查接受的状态码（逗号分隔，如 "200,401"）；null 默认只认 200 */
    private String healthCheckCodes;

    /** 健康检查总等待时长（秒），期间每 5 秒探测一次；列可空兼容旧数据，代码层默认 120 */
    private Integer healthTimeoutSec = 120;

    /** 健康检查失败后是否自动回滚到部署前版本；列可空兼容旧数据，代码层默认 true */
    private Boolean autoRollback = true;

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
