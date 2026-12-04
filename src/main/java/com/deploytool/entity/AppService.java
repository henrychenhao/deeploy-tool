package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部署在服务器上的服务。
 *
 * <p>两种部署类型：
 * <ul>
 *   <li>{@code JAR}（默认）：上传 jar → 原子替换 → 执行启动脚本。适合 Spring Boot 服务。</li>
 *   <li>{@code DOCKER}：上传离线镜像包（{@code docker save} 出来的 tar.gz）→
 *       {@code docker load} → {@code docker compose up -d}。适合大屏、边车这类
 *       打包成镜像的 Node/Python 服务。</li>
 * </ul>
 * 两者共用同一套「归档 → 上传 → 替换 → 重启 → 健康检查 → 回滚」流水线，
 * 差别只在「产物扫描方式」和「发布动作」两步。
 */
@Data
@Entity
@Table(name = "app_service")
public class AppService {

    public static final String TYPE_JAR = "JAR";
    public static final String TYPE_DOCKER = "DOCKER";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long serverId;

    /** 服务名，如"ERP服务" */
    @Column(nullable = false)
    private String name;

    /**
     * 部署类型：JAR / DOCKER。
     * <p>可空以兼容旧数据（旧行没有这一列，读出 null 时按 JAR 处理）。
     */
    private String deployType = TYPE_JAR;

    /**
     * 部署后的目标文件名，必须和启动脚本（或 compose 里的 image 包）一致。
     * <p>JAR：如 {@code sctel-erp-service.jar}；
     * <p>DOCKER：服务器上保留的镜像包名，如 {@code dashboard-mcp-1.0.0-image-amd64.tar.gz}。
     */
    @Column(nullable = false)
    private String jarName;

    /** 服务器上的部署目录（绝对路径），jar/镜像包、启动脚本、compose 文件都在这里 */
    @Column(nullable = false)
    private String deployDir;

    /** 重启命令，在该目录下执行。JAR 默认 sh start.sh；DOCKER 默认 docker compose up -d */
    @Column(nullable = false)
    private String startCommand = "sh start.sh";

    /** 部署前是否自动备份旧产物 */
    @Column(nullable = false)
    private Boolean backupEnabled = true;

    /** 服务器上保留的备份版本数量（含当前版本），超出自动清理最旧的 */
    @Column(nullable = false)
    private Integer keepVersions = 5;

    /** 本地项目根目录（可选）；配置后部署时可自动抓取构建产物 */
    private String localProjectPath;

    /**
     * 构建命令（选配）。
     * <p>JAR：如 {@code mvn clean install -DskipTests}；
     * <p>DOCKER：如 {@code ./package-image.sh --as-image}（在打包机上出离线镜像包）。
     */
    private String buildCommand;

    /**
     * DOCKER 专用：镜像全名，如 {@code sctel/dashboard-mcp:1.0.0}。
     * <p>只用于部署后核对「load 进来的镜像标签对不对」——标签不对时
     * {@code docker compose up -d} 会安静地复用旧镜像，表现为"部署成功但代码没变"。
     */
    private String imageName;

    /**
     * DOCKER 专用：随镜像一起上传的 compose 文件（相对 localProjectPath 的路径）。
     * <p>填了且本地存在就上传到 {@code <deployDir>/docker-compose.yml}，
     * 保证服务器上的编排文件与仓库里的一致；留空则用服务器上已有的那份。
     */
    private String composeFile;

    /**
     * DOCKER 专用：随镜像一起上传的环境变量文件（相对 localProjectPath，通常 {@code .env}）。
     * <p>大屏服务的 {@code PUBLIC_BASE_URL} / {@code ARTIFACT_SECRET} 必须在这里，
     * 否则 compose 会取默认值：前者让远程用户打开产物白屏，后者换了机器旧链接全失效。
     */
    private String envFile;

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

    /** 是否镜像部署（旧数据 deployType 为 null 时按 JAR 处理）。 */
    public boolean isDocker() {
        return TYPE_DOCKER.equalsIgnoreCase(deployType == null ? "" : deployType.trim());
    }

    /** 人类可读的部署类型，日志与列表里用。 */
    public String deployTypeLabel() {
        return isDocker() ? "DOCKER" : "JAR";
    }

    @PrePersist
    public void prePersist() {
        if (deployType == null || deployType.isBlank()) {
            deployType = TYPE_JAR;
        }
        this.createTime = LocalDateTime.now();
        this.updateTime = this.createTime;
    }

    @PreUpdate
    public void preUpdate() {
        this.updateTime = LocalDateTime.now();
    }
}
