package com.deploytool.dto;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 所有对外 VO 集中定义。时间为字符串，避免前端时区/格式问题。
 */
public class Vos {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static String fmt(LocalDateTime t) {
        return t == null ? null : t.format(FMT);
    }

    /** 服务器（查询响应不含密码，仅 hasPassword 标记） */
    public static record ServerNodeVo(
            Long id, String name, String host, Integer port, String username,
            Boolean hasPassword, Boolean sudoEnabled, Boolean hasSudoPassword, String remark,
            String createTime, String updateTime) {
    }

    /** 服务器新增/更新请求；password 留空表示不修改 */
    public static record ServerNodeRequest(
            String name, String host, Integer port, String username, String password,
            Boolean sudoEnabled, String sudoPassword, String remark) {
    }

    /** 服务配置（请求与响应共用） */
    public static record AppServiceVo(
            Long id, Long serverId, String name, String deployType, String jarName, String deployDir,
            String startCommand, Boolean backupEnabled, Integer keepVersions,
            String localProjectPath, String buildCommand,
            String imageName, String composeFile, String envFile,
            String healthCheckUrl, String healthCheckCodes,
            Integer healthTimeoutSec, Boolean autoRollback, String remark,
            String createTime, String updateTime) {

        /** 前端渲染用：镜像部署与 jar 部署的字段标签不同。 */
        public boolean docker() {
            return "DOCKER".equalsIgnoreCase(deployType == null ? "" : deployType.trim());
        }
    }

    /** 本地最新构建扫描结果 */
    public static record LatestBuildVo(
            boolean ready, String fileName, long size, String sizeReadable, String buildTime, String message) {
    }

    /** 简单结果 */
    public static record Result(boolean ok, String message, Object data) {
        public static Result ok(String msg) {
            return new Result(true, msg, null);
        }

        public static Result ok(Object data) {
            return new Result(true, null, data);
        }

        public static Result fail(String msg) {
            return new Result(false, msg, null);
        }
    }

    /** 部署记录（列表时 log 留空，详情时填充） */
    public static record DeployRecordVo(
            Long id, Long versionId, String serverName, String serviceName, String source,
            String status, String startTime, String endTime, Long durationMs,
            String error, String log) {
    }

/** 版本信息 */
    public static record AppVersionVo(
            Long id, Long serviceId, Long deployRecordId, String source,
            String fileName, Long size, String sizeReadable,
            Boolean isCurrent, String deployTime) {
    }

    /** MinIO 配置（响应不含 secretKey 明文） */
    public static record MinioConfigVo(
            Boolean configured, String endpoint, String accessKey, String bucket,
            Boolean hasSecretKey, String message) {
    }

    /** MinIO 配置请求 */
    public static record MinioConfigRequest(
            String endpoint, String accessKey, String secretKey, String bucket) {
    }

    /** 构建环境配置（响应） */
    public static record BuildConfigVo(
            Boolean configured, String mavenExecutable, String javaHome,
            String settingsXmlPath, Integer buildTimeoutSec, String message) {
    }

    /** 构建环境配置（请求） */
    public static record BuildConfigRequest(
            String mavenExecutable, String javaHome, String settingsXmlPath, Integer buildTimeoutSec) {
    }
}
