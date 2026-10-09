package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一次部署的完整记录
 */
@Data
@Entity
@Table(name = "deploy_record")
public class DeployRecord {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    /** 新版本部署后健康检查未通过，已自动回滚到部署前版本 */
    public static final String STATUS_ROLLED_BACK = "ROLLED_BACK";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long serverId;

    private String serverName;

    private Long serviceId;

    private String serviceName;

    /** 本次部署产生的版本号（AppVersion.id），成功后填充 */
    private Long versionId;

    /** 本次 jar 来源描述：上传的本地文件名，或"自动构建"的路径 */
    private String source;

    /** @see #STATUS_RUNNING #STATUS_SUCCESS #STATUS_FAILED */
    @Column(nullable = false, length = 16)
    private String status;

    /** 全程日志（含实时输出） */
    @Column(columnDefinition = "LONGTEXT")
    private String log = "";

    private String error;

    private LocalDateTime startTime;

    private LocalDateTime endTime;

    private Long durationMs;
}
