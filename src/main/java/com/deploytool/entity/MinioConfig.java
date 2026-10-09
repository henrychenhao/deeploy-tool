package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * MinIO 版本库配置（单行记录，id 恒为 1）。
 * jar 版本快照统一存放在 MinIO，不占本地磁盘也不占服务器磁盘。
 */
@Data
@Entity
@Table(name = "minio_config")
public class MinioConfig {

    public static final long DEFAULT_ID = 1L;

    @Id
    private Long id = DEFAULT_ID;

    /** 如 http://minio.example.com:9000 */
    @Column(nullable = false)
    private String endpoint;

    @Column(nullable = false)
    private String accessKey;

    /** AES-GCM 加密存储 */
    @Column(nullable = false, length = 512)
    private String secretKeyEnc;

    @Column(nullable = false)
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