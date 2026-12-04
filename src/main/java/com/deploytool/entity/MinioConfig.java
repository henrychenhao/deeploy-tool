package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * MinIO 版本库配置（单行记录，id 恒为 1，可选）。
 * 不配置时版本快照存本地 version-dir；配置后归档到 MinIO。
 */
@Data
@Entity
@Table(name = "minio_config")
public class MinioConfig {

    public static final long DEFAULT_ID = 1L;

    @Id
    private Long id = DEFAULT_ID;

    /** 如 http://minio.example.com:9000；留空表示不使用 MinIO，改存本地文件夹 */
    private String endpoint;

    private String accessKey;

    /** AES-GCM 加密存储 */
    @Column(length = 512)
    private String secretKeyEnc;

    private String bucket;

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