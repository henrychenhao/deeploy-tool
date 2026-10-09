package com.deploytool.deploy;

import com.deploytool.crypto.CryptoService;
import com.deploytool.entity.AppService;
import com.deploytool.entity.AppVersion;
import com.deploytool.entity.DeployRecord;
import com.deploytool.entity.ServerNode;
import com.deploytool.minio.MinioService;
import com.deploytool.repo.AppServiceRepo;
import com.deploytool.repo.AppVersionRepo;
import com.deploytool.repo.DeployRecordRepo;
import com.deploytool.repo.ServerNodeRepo;
import com.deploytool.ssh.SshService;
import com.jcraft.jsch.Session;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * 部署编排：上传 -> 备份 -> 原子替换 -> 重启，全程 SSE 推流。
 * <p>
 * 并发约束：同一服务同一时刻只允许一个部署任务。
 */
@Slf4j
@Service
public class DeployService {

    private final ServerNodeRepo serverRepo;
    private final AppServiceRepo appRepo;
    private final DeployRecordRepo recordRepo;
    private final AppVersionRepo versionRepo;
    private final CryptoService crypto;
    private final SshService ssh;
    private final MinioService minio;
    private final BuildService buildService;

    @Value("${deploy-tool.data-dir:./data}")
    private String dataDir;

    @Value("${deploy-tool.ssh.command-timeout:180000}")
    private long commandTimeout;

    /** serviceId -> 正在运行的 recordId，用于并发锁 */
    private final Map<Long, Long> running = new ConcurrentHashMap<>();

    /** recordId -> 实时日志流 */
    private final Map<Long, DeployStream> streams = new ConcurrentHashMap<>();

    /** 部署流水线线程池 */
    private final ExecutorService pool = Executors.newFixedThreadPool(4, new NamedThreadFactory("deploy"));

    public DeployService(ServerNodeRepo serverRepo, AppServiceRepo appRepo,
                         DeployRecordRepo recordRepo, AppVersionRepo versionRepo,
                         CryptoService crypto, SshService ssh, MinioService minio,
                         BuildService buildService) {
        this.serverRepo = serverRepo;
        this.appRepo = appRepo;
        this.recordRepo = recordRepo;
        this.versionRepo = versionRepo;
        this.crypto = crypto;
        this.ssh = ssh;
        this.minio = minio;
        this.buildService = buildService;
    }

    // ====== 自动构建扫描 ======

    /** 扫描本地项目 target 下最新的 jar（排除 sources/javadoc） */
    public Optional<LatestBuild> findLatestBuild(String localProjectPath) {
        if (localProjectPath == null || localProjectPath.isBlank()) {
            return Optional.empty();
        }
        Path target = Paths.get(localProjectPath, "target");
        if (!Files.isDirectory(target)) {
            return Optional.empty();
        }
        try (Stream<Path> files = Files.list(target)) {
            return files
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return !n.contains("-sources") && !n.contains("-javadoc") && !n.contains("-tests");
                    })
                    .max(Comparator.comparingLong(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }))
                    .map(p -> new LatestBuild(
                            p.getFileName().toString(),
                            p.toAbsolutePath().toString(),
                            tryReadSize(p),
                            tryReadTime(p)
                    ));
        } catch (IOException e) {
            log.warn("扫描 target 失败: {}", target, e);
            return Optional.empty();
        }
    }

    private long tryReadSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private String tryReadTime(Path p) {
        try {
            return LocalDateTime.ofInstant(
                    Files.getLastModifiedTime(p).toInstant(),
                    java.time.ZoneId.systemDefault()
            ).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (IOException e) {
            return "";
        }
    }

    // ====== 发起部署 ======

    /**
     * 发起一次部署。
     *
     * @param serviceId      目标服务
     * @param jarFile        本地 jar 路径（自动构建场景已扫描好；上传场景为临时落盘文件）
     * @param sourceDesc     来源描述
     * @param deleteJarAfter 部署结束后是否删除本地 jar 文件（上传临时文件删、自动构建不删）
     * @return recordId
     */
    public synchronized Long startDeploy(Long serviceId, Path jarFile, String sourceDesc,
                                         boolean deleteJarAfter) {
        AppService app = appRepo.findById(serviceId)
                .orElseThrow(() -> new IllegalArgumentException("服务不存在: " + serviceId));
        return startTask(app, jarFile, sourceDesc, deleteJarAfter, null, null);
    }

    /**
     * 构建并部署：先在本地执行服务的构建命令，成功后用本次产物走部署流水线。
     *
     * @param serviceId 目标服务
     * @return recordId
     */
    public synchronized Long startBuildDeploy(Long serviceId) {
        AppService app = appRepo.findById(serviceId)
                .orElseThrow(() -> new IllegalArgumentException("服务不存在: " + serviceId));
        if (app.getBuildCommand() == null || app.getBuildCommand().isBlank()) {
            throw new IllegalStateException("该服务未配置构建命令");
        }
        if (!buildService.isConfigured()) {
            throw new IllegalStateException("构建环境未配置，请到配置管理页填写 Maven 与 JAVA_HOME");
        }
        return startTask(app, null, "构建并部署: " + app.getBuildCommand(), false, null,
                app.getBuildCommand());
    }

    /** 回滚到指定版本（从 MinIO/本地快照取出 jar 重新上传替换并重启）。
     *
     * @param versionId 版本ID
     * @return recordId
     */
    public synchronized Long startRollback(Long versionId) {
        AppVersion version = versionRepo.findById(versionId)
                .orElseThrow(() -> new IllegalArgumentException("版本不存在: " + versionId));
        AppService app = appRepo.findById(version.getServiceId())
                .orElseThrow(() -> new IllegalArgumentException("服务不存在"));
        String sourceDesc = "回滚到版本#" + version.getId()
                + " (" + version.getSource() + ")";

        // MinIO 版本：下载到临时文件，部署后删除
        if (version.getObjectKey() != null && !version.getObjectKey().isBlank()) {
            if (!minio.isConfigured()) {
                throw new IllegalStateException("MinIO 未配置，无法拉取版本 #" + versionId);
            }
            Path tmp = tmpFile(app.getJarName());
            try {
                minio.download(version.getObjectKey(), tmp);
            } catch (Exception e) {
                throw new IllegalStateException("从 MinIO 拉取版本失败: " + e.getMessage());
            }
            return startTask(app, tmp, sourceDesc, true, version, null);
        }

        // 本地快照版本（旧数据/降级模式）
        Path snapshot = Paths.get(version.getLocalFilePath());
        if (!Files.exists(snapshot)) {
            throw new IllegalStateException("版本快照文件已不存在(可能被清理): " + version.getLocalFilePath());
        }
        return startTask(app, snapshot, sourceDesc, false, version, null);
    }

    /** 部署/回滚统一入口 */
    private synchronized Long startTask(AppService app, Path jarFile, String sourceDesc,
                                        boolean deleteJarAfter, AppVersion rollbackTarget,
                                        String buildCommand) {
        if (running.containsKey(app.getId())) {
            throw new IllegalStateException("该服务正在部署中，请等待当前任务完成");
        }

        ServerNode server = serverRepo.findById(app.getServerId())
                .orElseThrow(() -> new IllegalArgumentException("服务器不存在"));

        DeployRecord record = new DeployRecord();
        record.setServerId(server.getId());
        record.setServerName(server.getName());
        record.setServiceId(app.getId());
        record.setServiceName(app.getName());
        record.setSource(sourceDesc);
        record.setStatus(DeployRecord.STATUS_RUNNING);
        record.setLog("");
        record.setStartTime(LocalDateTime.now());
        DeployRecord saved = recordRepo.save(record);

        running.put(app.getId(), saved.getId());
        DeployStream stream = new DeployStream(saved.getId());
        streams.put(saved.getId(), stream);

        pool.submit(() -> runPipeline(server, app, saved, jarFile, sourceDesc, stream,
                deleteJarAfter, rollbackTarget, buildCommand));
        return saved.getId();
    }

    private void runPipeline(ServerNode server, AppService app, DeployRecord record,
                             Path jarFile, String sourceDesc, DeployStream stream,
                             boolean deleteJarAfter, AppVersion rollbackTarget,
                             String buildCommand) {
        boolean success = false;
        String error = null;
        boolean rolledBack = false;
        Session session = null;
        // 部署前归档的旧版本，健康检查失败时的自动回滚目标
        AppVersion archivedOld = null;
        try {
            // 0) 构建（构建并部署模式）：成功才继续，失败直接终止
            if (buildCommand != null) {
                jarFile = buildService.runBuild(app, buildCommand, stream::log);
                stream.log("构建完成，开始部署");
            }

            String password = crypto.decrypt(server.getPasswordEnc());
            stream.log("==== 部署开始 " + now() + " ====");
            stream.log("服务器: " + server.getName() + " (" + server.getHost() + ":" + server.getPort() + ")");
            stream.log("服务  : " + app.getName());
            stream.log("目录  : " + app.getDeployDir());
            stream.log("目标文件: " + app.getJarName());
            stream.log("来源  : " + sourceDesc);

            session = ssh.openSession(server.getHost(), server.getPort(), server.getUsername(), password);
            stream.log("SSH 连接成功");

            String dir = app.getDeployDir();
            String jar = app.getJarName();
            String remoteJar = dir + "/" + jar;

            // 1) 归档服务器当前版本（MinIO 优先；未配置 MinIO 时降级本地快照）
            if (ssh.remoteFileExists(session, remoteJar)) {
                if (minio.isConfigured()) {
                    Path tmp = tmpFile(jar);
                    stream.log("归档服务器当前版本 -> MinIO...");
                    ssh.sftpDownload(session, remoteJar, tmp, (done, total) ->
                            stream.progress(done, total));
                    String objectKey = minioObjectKey(app.getId(), jar);
                    minio.upload(tmp, objectKey);
                    Files.deleteIfExists(tmp);
                    stream.log("已归档到 MinIO: " + objectKey);
                    AppVersion old = new AppVersion();
                    old.setServiceId(app.getId());
                    old.setObjectKey(objectKey);
                    old.setSize(tryReadSize(jarFile));
                    old.setSource("部署前自动归档");
                    old.setIsCurrent(false);
                    old.setDeployTime(LocalDateTime.now());
                    archivedOld = versionRepo.save(old);
                } else {
                    Path snapshot = snapshotPath(app, jar);
                    stream.log("归档服务器当前版本到本地...");
                    ssh.sftpDownload(session, remoteJar, snapshot, (done, total) ->
                            stream.progress(done, total));
                    stream.log("已归档: " + snapshot.getFileName());
                    AppVersion old = new AppVersion();
                    old.setServiceId(app.getId());
                    old.setLocalFilePath(snapshot.toAbsolutePath().toString());
                    old.setSize(tryReadSize(snapshot));
                    old.setSource("部署前自动归档");
                    old.setIsCurrent(false);
                    old.setDeployTime(LocalDateTime.now());
                    archivedOld = versionRepo.save(old);
                }
            }

            // 2) 上传到临时文件
            String tmpName = "." + jar + ".uploading";
            stream.log("上传中... (" + readable(tryReadSize(jarFile)) + ")");
            String remoteTmp = dir + "/" + tmpName;
            ssh.sftpUpload(session, jarFile, remoteTmp, (done, total) ->
                    stream.progress(done, total));
            stream.log("上传完成");

            // 3) 原子替换
            stream.log("替换文件: mv -f " + tmpName + " " + jar);
            int mvExit = ssh.execCommand(session, "cd " + quote(dir)
                    + " && mv -f " + quote(tmpName) + " " + quote(jar), 20000, stream::log);
            if (mvExit != 0) {
                throw new IOException("替换文件失败，退出码 " + mvExit);
            }
            stream.log("文件已替换");

            // 4) 重启（可选 sudo 提权）
            restartService(session, server, app, stream);

            // 5) 健康检查（配置了地址才做）
            boolean healthOk = true;
            if (app.getHealthCheckUrl() != null && !app.getHealthCheckUrl().isBlank()) {
                healthOk = runHealthCheck(session, app, stream);
            }

            if (!healthOk) {
                // 未就绪：按配置决定自动回滚或报失败（null 视为默认开启）
                boolean autoRb = !Boolean.FALSE.equals(app.getAutoRollback());
                if (autoRb && archivedOld != null) {
                    rolledBack = true;
                    rollbackInPipeline(session, server, app, archivedOld, record, stream);
                    error = "健康检查未通过，已自动回滚到部署前版本 #" + archivedOld.getId();
                    stream.log("==== 部署失败已自动回滚 🔙（当前运行版本 #" + archivedOld.getId() + "） ====");
                } else {
                    throw new IOException("健康检查未通过（新版本已部署但可能未就绪，请人工检查）");
                }
            } else {
                // 6) 登记新版本（手动回滚则标记目标版本为当前；普通部署登记快照）
                versionRepo.findByServiceIdAndIsCurrentTrue(app.getId())
                        .ifPresent(v -> {
                            v.setIsCurrent(false);
                            versionRepo.save(v);
                        });
                if (rollbackTarget != null) {
                    rollbackTarget.setIsCurrent(true);
                    rollbackTarget.setDeployRecordId(record.getId());
                    rollbackTarget.setDeployTime(LocalDateTime.now());
                    versionRepo.save(rollbackTarget);
                    record.setVersionId(rollbackTarget.getId());
                } else {
                    if (minio.isConfigured()) {
                        String objectKey = minioObjectKey(app.getId(), jar);
                        minio.upload(jarFile, objectKey);
                        AppVersion cur = new AppVersion();
                        cur.setServiceId(app.getId());
                        cur.setDeployRecordId(record.getId());
                        cur.setObjectKey(objectKey);
                        cur.setSize(tryReadSize(jarFile));
                        cur.setSource(sourceDesc);
                        cur.setIsCurrent(true);
                        cur.setDeployTime(LocalDateTime.now());
                        cur = versionRepo.save(cur);
                        record.setVersionId(cur.getId());
                        stream.log("已登记版本 #" + cur.getId() + " (MinIO: " + objectKey + ")");
                    } else {
                        Path snapshot = snapshotPath(app, jar);
                        Files.copy(jarFile, snapshot, StandardCopyOption.REPLACE_EXISTING);
                        AppVersion cur = new AppVersion();
                        cur.setServiceId(app.getId());
                        cur.setDeployRecordId(record.getId());
                        cur.setLocalFilePath(snapshot.toAbsolutePath().toString());
                        cur.setSize(tryReadSize(snapshot));
                        cur.setSource(sourceDesc);
                        cur.setIsCurrent(true);
                        cur.setDeployTime(LocalDateTime.now());
                        cur = versionRepo.save(cur);
                        record.setVersionId(cur.getId());
                        stream.log("已登记版本 #" + cur.getId() + " (本地快照: " + snapshot.getFileName() + ")");
                    }
                }

                // 7) 清理超出保留数量的旧版本
                cleanupVersions(app, stream);

                stream.log("==== 部署成功 ✅ ====");
                success = true;
            }
        } catch (Exception e) {
            error = e.getMessage();
            if (error == null || error.isBlank()) {
                error = e.getClass().getSimpleName();
            }
            stream.log("==== 部署失败 ❌ " + error + " ====");
            log.error("部署失败 record={}", record, e);
        } finally {
            ssh.closeSession(session);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMs(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            record.setStatus(rolledBack ? DeployRecord.STATUS_ROLLED_BACK
                    : (success ? DeployRecord.STATUS_SUCCESS : DeployRecord.STATUS_FAILED));
            record.setError(error);
            record.setLog(stream.fullLog());
            try {
                recordRepo.save(record);
            } catch (Exception e) {
                log.error("保存部署记录失败", e);
            }
            running.remove(app.getId());
            stream.complete();
            // 清理本地临时文件（上传场景），自动构建场景不动用户源码目录
            if (deleteJarAfter && jarFile != null) {
                try {
                    Files.deleteIfExists(jarFile);
                } catch (IOException ignore) {
                }
            }
        }
    }

    /** 重启服务（可选 sudo 提权），失败抛异常 */
    private void restartService(Session session, ServerNode server, AppService app,
                                DeployStream stream) throws Exception {
        String dir = app.getDeployDir();
        String startCmd = app.getStartCommand();
        boolean useSudo = Boolean.TRUE.equals(server.getSudoEnabled())
                && server.getSudoPwdEnc() != null && !server.getSudoPwdEnc().isEmpty();
        String fullCmd;
        if (useSudo) {
            stream.log("执行重启(sudo -i): " + startCmd);
            String sudoPwd = crypto.decrypt(server.getSudoPwdEnc());
            // sudo -i 会切到 root home，cd 必须包在 sudo 里面执行
            fullCmd = "echo " + quote(sudoPwd)
                    + " | sudo -S -p '' -i bash -c "
                    + quote("cd " + quote(dir) + " && " + startCmd);
        } else {
            stream.log("执行重启: " + startCmd);
            fullCmd = "cd " + quote(dir) + " && " + startCmd;
        }
        int restartExit = ssh.execCommand(session, fullCmd, commandTimeout, stream::log);
        stream.log("(重启命令退出码 " + restartExit + ")");
        if (restartExit != 0) {
            throw new IOException("重启命令退出码非0: " + restartExit);
        }
    }

    /** 部署后在服务器上轮询健康检查，命中接受状态码即就绪 */
    private boolean runHealthCheck(Session session, AppService app, DeployStream stream) throws Exception {
        int timeoutSec = app.getHealthTimeoutSec() == null ? 120 : Math.max(10, app.getHealthTimeoutSec());
        int interval = 5;
        int maxAttempts = Math.max(1, timeoutSec / interval);
        String url = app.getHealthCheckUrl();
        Set<String> acceptCodes = parseAcceptCodes(app.getHealthCheckCodes());
        stream.log("健康检查: " + url + "（接受状态码 " + String.join("/", acceptCodes)
                + "，最长等待 " + timeoutSec + "s）");
        for (int i = 1; i <= maxAttempts; i++) {
            String cmd = "curl -s -o /dev/null -w '%{http_code}' --max-time 5 "
                    + quote(url) + " 2>/dev/null";
            StringBuilder out = new StringBuilder();
            ssh.execCommand(session, cmd, 15000, out::append);
            String code = out.toString().trim();
            if (acceptCodes.contains(code)) {
                stream.log("[健康检查 " + i + "/" + maxAttempts + "] HTTP " + code + " ✓ 服务已就绪");
                return true;
            }
            if (i < maxAttempts) {
                stream.log("[健康检查 " + i + "/" + maxAttempts + "] HTTP "
                        + (code.isEmpty() ? "000(连接失败)" : code) + "，" + interval + "s 后重试…");
                Thread.sleep(interval * 1000L);
            }
        }
        stream.log("[健康检查] 等待超时，服务未就绪 ✗");
        return false;
    }

    /** 解析接受状态码配置，如 "200,401"；null/空 默认 {"200"} */
    private Set<String> parseAcceptCodes(String codes) {
        Set<String> set = new java.util.HashSet<>();
        if (codes == null || codes.isBlank()) {
            set.add("200");
            return set;
        }
        for (String c : codes.split(",")) {
            String t = c.trim();
            if (t.matches("\\d{3}")) {
                set.add(t);
            }
        }
        if (set.isEmpty()) {
            set.add("200");
        }
        return set;
    }

    /** 管道内自动回滚：把 target 版本的 jar 重新推上服务器并重启（不另建任务，避开并发锁） */
    private void rollbackInPipeline(Session session, ServerNode server, AppService app,
                                     AppVersion target, DeployRecord record, DeployStream stream) throws Exception {
        stream.log("---- 健康检查失败，自动回滚到版本 #" + target.getId() + " ----");
        Path localJar;
        boolean tmpDownloaded = false;
        if (target.getObjectKey() != null && !target.getObjectKey().isBlank()) {
            localJar = tmpFile(app.getJarName());
            minio.download(target.getObjectKey(), localJar);
            tmpDownloaded = true;
        } else if (target.getLocalFilePath() != null) {
            localJar = Paths.get(target.getLocalFilePath());
        } else {
            throw new IOException("回滚目标版本 #" + target.getId() + " 无可用 jar 快照");
        }
        try {
            String dir = app.getDeployDir();
            String jar = app.getJarName();
            String tmpName = "." + jar + ".uploading";
            stream.log("上传回滚版本 jar…");
            ssh.sftpUpload(session, localJar, dir + "/" + tmpName, (d, t) -> stream.progress(d, t));
            int mvExit = ssh.execCommand(session, "cd " + quote(dir)
                    + " && mv -f " + quote(tmpName) + " " + quote(jar), 20000, stream::log);
            if (mvExit != 0) {
                throw new IOException("回滚替换文件失败，退出码 " + mvExit);
            }
            restartService(session, server, app, stream);
            // 回滚后再确认一次
            if (app.getHealthCheckUrl() != null && !app.getHealthCheckUrl().isBlank()) {
                boolean ok = runHealthCheck(session, app, stream);
                if (!ok) {
                    stream.log("⚠ 回滚后健康检查仍未通过，请人工检查服务状态");
                }
            }
            // 版本标记：target 为当前
            versionRepo.findByServiceIdAndIsCurrentTrue(app.getId())
                    .ifPresent(v -> {
                        v.setIsCurrent(false);
                        versionRepo.save(v);
                    });
            target.setIsCurrent(true);
            target.setDeployRecordId(record.getId());
            target.setDeployTime(LocalDateTime.now());
            versionRepo.save(target);
            record.setVersionId(target.getId());
        } finally {
            if (tmpDownloaded) {
                try {
                    Files.deleteIfExists(localJar);
                } catch (IOException ignore) {
                }
            }
        }
    }

    // ====== 版本管理 ======

    /** 本地版本库目录：{dataDir}/versions/{serviceId}（MinIO 未配置时的降级目录） */
    private Path versionsDir(Long serviceId) {
        return Paths.get(dataDir, "versions", String.valueOf(serviceId));
    }

    /** 快照文件路径：{dataDir}/versions/{serviceId}/{时间戳}-{jarName} */
    private Path snapshotPath(AppService app, String jarName) {
        return versionsDir(app.getId()).resolve(timestamp() + "-" + jarName);
    }

    /** MinIO 对象 key：versions/{serviceId}/{时间戳}-{jarName} */
    private String minioObjectKey(Long serviceId, String jarName) {
        return "versions/" + serviceId + "/" + timestamp() + "-" + jarName;
    }

    /** 临时文件（MinIO 中转/下载用），用后即删 */
    private Path tmpFile(String jarName) {
        try {
            Path dir = Paths.get(dataDir, "tmp");
            Files.createDirectories(dir);
            return dir.resolve(timestamp() + "-" + jarName);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** 清理超出保留数量的旧版本（删 MinIO 对象/本地文件 + DB 记录），始终保留当前版本 */
    private void cleanupVersions(AppService app, DeployStream stream) {
        int keep = app.getKeepVersions() == null ? 5 : app.getKeepVersions();
        if (keep < 1) {
            keep = 1;
        }
        List<AppVersion> versions = versionRepo.findByServiceIdOrderByDeployTimeDesc(app.getId());
        if (versions.size() <= keep) {
            return;
        }
        List<AppVersion> toDelete = new ArrayList<>(versions.subList(keep, versions.size()));
        for (AppVersion v : toDelete) {
            try {
                if (v.getObjectKey() != null && !v.getObjectKey().isBlank()) {
                    minio.delete(v.getObjectKey());
                } else if (v.getLocalFilePath() != null) {
                    Files.deleteIfExists(Paths.get(v.getLocalFilePath()));
                }
                versionRepo.delete(v);
                stream.log("已清理旧版本 #" + v.getId() + " (保留最近 " + keep + " 个)");
            } catch (Exception e) {
                log.warn("清理版本失败 id={}", v.getId(), e);
            }
        }
    }

    /** 某服务的版本列表 */
    public List<AppVersion> listVersions(Long serviceId) {
        return versionRepo.findByServiceIdOrderByDeployTimeDesc(serviceId);
    }

    /** 删除单个版本（手动清理） */
    public void deleteVersion(Long versionId) {
        AppVersion v = versionRepo.findById(versionId)
                .orElseThrow(() -> new IllegalArgumentException("版本不存在: " + versionId));
        if (Boolean.TRUE.equals(v.getIsCurrent())) {
            throw new IllegalStateException("当前运行中的版本不能删除");
        }
        if (v.getObjectKey() != null && !v.getObjectKey().isBlank()) {
            minio.delete(v.getObjectKey());
        } else if (v.getLocalFilePath() != null) {
            try {
                Files.deleteIfExists(Paths.get(v.getLocalFilePath()));
            } catch (IOException ignore) {
            }
        }
        versionRepo.delete(v);
    }

    // ====== SSE 订阅 ======

    public SseEmitter subscribe(Long recordId) {
        DeployRecord rec = recordRepo.findById(recordId).orElse(null);
        if (rec == null) {
            SseEmitter e = new SseEmitter(0L);
            try {
                e.send(SseEmitter.event().data("部署记录不存在: " + recordId + "\n"));
                e.complete();
            } catch (IOException ex) {
                e.completeWithError(ex);
            }
            return e;
        }
        DeployStream stream = streams.get(recordId);
        if (stream != null && stream.isActive()) {
            return stream.subscribe();
        }
        // 已结束的任务：回放完整日志后立即结束
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onCompletion(() -> { });
        try {
            if (rec.getLog() != null) {
                for (String line : rec.getLog().split("\n")) {
                    if (!line.isEmpty()) {
                        emitter.send(SseEmitter.event().data(line + "\n"));
                    }
                }
            }
            emitter.send(SseEmitter.event().data("==== 历史记录（已结束） ====\n"));
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public record LatestBuild(String fileName, String absolutePath, long size, String buildTime) {
    }

    // ====== 内部：实时流 ======

    private class DeployStream {
        private final Long recordId;
        private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        private final List<SseEmitter> emitters = Collections.synchronizedList(new ArrayList<>());
        private volatile boolean active = true;

        DeployStream(Long recordId) {
            this.recordId = recordId;
        }

        synchronized void log(String line) {
            lines.add(line);
            for (SseEmitter e : new ArrayList<>(emitters)) {
                try {
                    e.send(SseEmitter.event().data(line + "\n"));
                } catch (IOException ex) {
                    emitters.remove(e);
                }
            }
        }

        synchronized void progress(long done, long total) {
            double pct = total <= 0 ? 0 : (done * 100.0 / total);
            for (SseEmitter e : new ArrayList<>(emitters)) {
                try {
                    e.send(SseEmitter.event().name("progress")
                            .data("{\"done\":" + done + ",\"total\":" + total + ",\"percent\":" + String.format("%.1f", pct) + "}"));
                } catch (IOException ex) {
                    emitters.remove(e);
                }
            }
        }

        SseEmitter subscribe() {
            SseEmitter emitter = new SseEmitter(0L);
            emitter.onCompletion(() -> emitters.remove(emitter));
            emitter.onError(t -> emitters.remove(emitter));
            emitter.onTimeout(() -> emitters.remove(emitter));
            try {
                synchronized (this) {
                    for (String line : lines) {
                        emitter.send(SseEmitter.event().data(line + "\n"));
                    }
                }
                if (!active) {
                    emitter.send(SseEmitter.event().data("==== 历史记录（已结束） ====\n"));
                    emitter.complete();
                } else {
                    emitters.add(emitter);
                }
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
            return emitter;
        }

        void complete() {
            active = false;
            for (SseEmitter e : new ArrayList<>(emitters)) {
                try {
                    e.send(SseEmitter.event().data("==== 历史记录（已结束） ====\n"));
                    e.complete();
                } catch (IOException ignore) {
                }
            }
            emitters.clear();
            streams.remove(recordId);
        }

        String fullLog() {
            synchronized (lines) {
                return String.join("\n", lines);
            }
        }

        boolean isActive() {
            return active;
        }
    }

    // ====== 工具 ======

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static String timestamp() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
    }

    private static String readable(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format("%.1fKB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1fMB", bytes / 1024.0 / 1024);
        return String.format("%.2fGB", bytes / 1024.0 / 1024 / 1024);
    }

    private static class NamedThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger counter = new AtomicInteger();

        NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    }
}
