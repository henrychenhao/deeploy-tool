package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一个部署版本（jar 快照保存在本地 data/versions 目录，不占用服务器磁盘）。
 * isCurrent=true 表示当前正在运行的版本。
 */
@Data
@Entity
@Table(name = "app_version")
public class AppVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long serviceId;

    private Long deployRecordId;

    /** 来源描述，与 DeployRecord.source 一致 */
    private String source;

    /** MinIO 对象 key（如 versions/3/20261008171800-sctel-erp-service.jar） */
    private String objectKey;

    /** 本地快照文件绝对路径（MinIO 未配置时的降级方案；MinIO 模式此字段为空） */
    private String localFilePath;

    private Long size;

    @Column(nullable = false)
    private Boolean isCurrent = false;

    private LocalDateTime deployTime;
}