package com.deploytool.audit;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/** 操作审计记录。只存元数据，不存请求体，避免把密码写进日志。 */
@Data
@Entity
@Table(name = "audit_log")
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private LocalDateTime time;

    @Column(length = 64)
    private String username;

    @Column(length = 16)
    private String method;

    @Column(length = 512)
    private String path;

    private Integer status;

    private Long durationMs;

    @Column(length = 64)
    private String ip;

    @Column(length = 16)
    private String outcome;
}
