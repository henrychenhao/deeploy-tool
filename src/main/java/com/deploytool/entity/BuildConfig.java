package com.deploytool.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 全局构建环境配置（单行记录，id 恒为 1）。
 * 构建在工具所在机器执行：JAVA_HOME 切到项目的 JDK，PATH 前置 mvn 所在目录。
 */
@Data
@Entity
@Table(name = "build_config")
public class BuildConfig {

    public static final long DEFAULT_ID = 1L;

    @Id
    private Long id = DEFAULT_ID;

    /** mvn 可执行文件绝对路径，如 /Users/xxx/apache-maven-3.8.1/bin/mvn */
    @Column(nullable = false, length = 512)
    private String mavenExecutable;

    /** 构建 JDK 的 JAVA_HOME，如 /Library/Java/JavaVirtualMachines/jdk1.8.0_251.jdk/Contents/Home */
    @Column(nullable = false, length = 512)
    private String javaHome;

    /** 可选：mvn -s 指定的 settings.xml 绝对路径；空=默认 ~/.m2/settings.xml */
    private String settingsXmlPath;

    /** 构建超时（秒），默认 900 */
    @Column(nullable = false)
    private Integer buildTimeoutSec = 900;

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