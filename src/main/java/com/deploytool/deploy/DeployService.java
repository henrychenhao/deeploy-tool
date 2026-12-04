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
 * 部署编排：上传 -> 备份 -> 原子替换 -> 发布，全程 SSE 推流。
 * <p>
 * 两种部署类型共用同一条流水线，只有两处不同：
 * <ul>
 *   <li><b>产物扫描</b>：JAR 看 {@code target/*.jar}，DOCKER 看 {@code dist/*image*.tar.gz}；</li>
 *   <li><b>发布动作</b>：JAR 执行启动脚本，DOCKER 先 {@code docker load} 再
 *       {@code docker compose up -d}（绝不带 {@code --build}，见 {@link #rebuildCompose}）。</li>
 * </ul>
 * 归档、上传、原子替换、健康检查、失败自动回滚、版本登记全部一致——所以镜像包
 * 和 jar 一样能"回滚到上一版"：把上一版的 tar.gz 重新 load 进去即可。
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

    /** 本地版本库根目录；MinIO 未配置时所有快照都放这里。 */
    @Value("${deploy-tool.version-dir:./data/versions}")
    private String versionDir;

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

    /** 按服务类型挑最新产物：JAR → target 下最新 jar；DOCKER → dist 下最新镜像包。 */
    public Optional<LatestBuild> findLatestArtifact(AppService app) {
        if (app == null) {
            return Optional.empty();
        }
        return app.isDocker()
                ? findLatestImage(app.getLocalProjectPath())
                : findLatestBuild(app.getLocalProjectPath());
    }

    /** 扫描本地项目 target 下最新的 jar（排除 sources/javadoc） */
    public Optional<LatestBuild> findLatestBuild(String localProjectPath) {
        if (localProjectPath == null || localProjectPath.isBlank()) {
            return Optional.empty();
        }
        Path target = Paths.get(localProjectPath, "target");
        if (!Files.isDirectory(target)) {
            return Optional.empty();
        }
        return newestMatching(target, p -> {
            String n = p.getFileName().toString();
            return n.endsWith(".jar")
                    && !n.contains("-sources") && !n.contains("-javadoc") && !n.contains("-tests");
        });
    }

    /**
     * 扫描 {@code dist/} 下最新的镜像包。
     * <p>排除基础镜像包（{@code node-*-alpine-*}）与构建上下文包（{@code *-offline*}）：
     * 前者 load 进去是 node 官方镜像，后者没有镜像层，{@code docker load} 会直接失败。
     */
    public Optional<LatestBuild> findLatestImage(String localProjectPath) {
        if (localProjectPath == null || localProjectPath.isBlank()) {
            return Optional.empty();
        }
        Path dist = Paths.get(localProjectPath, "dist");
        if (!Files.isDirectory(dist)) {
            return Optional.empty();
        }
        return newestMatching(dist, p -> {
            String n = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            return (n.endsWith(".tar.gz") || n.endsWith(".tgz") || n.endsWith(".tar"))
                    && !n.contains("-offline") && !n.startsWith("node-");
        });
    }

    private Optional<LatestBuild> newestMatching(Path dir, java.util.function.Predicate<Path> filter) {
        try (Stream<Path> files = Files.list(dir)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(filter)
                    // 名字带 -image 的优先（同目录里可能还有其它 tar.gz）
                    .max(Comparator
                            .comparing((Path p) -> p.getFileName().toString().contains("-image"))
                            .thenComparingLong(p -> {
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
            log.warn("扫描产物目录失败: {}", dir, e);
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
        // 镜像打包（package-image.sh）只依赖 docker，不需要 Maven/JAVA_HOME
        if (!app.isDocker() && !buildService.isConfigured()) {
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
                jarFile = app.isDocker()
                        ? buildService.runImageBuild(app, buildCommand, stream::log)
                        : buildService.runBuild(app, buildCommand, stream::log);
                stream.log("构建完成，开始部署");
            }

            String password = crypto.decrypt(server.getPasswordEnc());
            stream.log("==== 部署开始 " + now() + " ====");
            stream.log("服务器: " + server.getName() + " (" + server.getHost() + ":" + server.getPort() + ")");
            stream.log("服务  : " + app.getName() + "  [" + app.deployTypeLabel() + "]");
            stream.log("目录  : " + app.getDeployDir());
            stream.log(app.isDocker() ? "目标镜像包: " + app.getJarName() : "目标文件: " + app.getJarName());
            stream.log("来源  : " + sourceDesc);

            session = ssh.openSession(server.getHost(), server.getPort(), server.getUsername(), password);
            stream.log("SSH 连接成功");

            if (app.isDocker()) {
                // docker 环境问题（守护进程没起、没有 compose、当前用户没权限）先暴露，
                // 别等到把 70MB 镜像推上去才失败
                probeDocker(session, server, app, stream);
            }

            String dir = app.getDeployDir();
            String jar = app.getJarName();
            String remoteJar = dir + "/" + jar;

            // 1) 归档服务器当前版本（MinIO 优先；未配置 MinIO 时降级本地快照）
            if (ssh.remoteFileExists(session, remoteJar)) {                if (minio.isConfigured()) {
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
            } else if (app.isDocker()) {
                // 接手一个「手工部署过、但服务器上没有镜像包文件」的服务时走这里。
                // 不归档的话，本次部署就是"零回滚点"：健康检查失败时既没有文件可退回，
                // 也没有镜像可重载。用 docker save 把正在跑的镜像导出成可回滚版本。
                archivedOld = archiveRunningImage(session, server, app, stream);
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

            // 4) 发布（JAR=执行启动脚本；DOCKER=docker load + compose up -d）
            releaseRemote(session, server, app, stream);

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

    // ====== 发布动作（两种部署类型的唯一分叉点） ======

    /** 把服务器上已替换好的产物"生效"：jar 走启动脚本，镜像走 load + compose up。 */
    private void releaseRemote(Session session, ServerNode server, AppService app,
                               DeployStream stream) throws Exception {
        if (app.isDocker()) {
            dockerRelease(session, server, app, stream);
        } else {
            restartService(session, server, app, stream);
        }
    }

    /** 重启 jar 服务（可选 sudo 提权），失败抛异常 */
    private void restartService(Session session, ServerNode server, AppService app,
                                DeployStream stream) throws Exception {
        String startCmd = app.getStartCommand() == null || app.getStartCommand().isBlank()
                ? "sh start.sh" : app.getStartCommand();
        stream.log("执行重启" + (usesSudo(server) ? "(sudo -i)" : "") + ": " + startCmd);
        int restartExit = execInDir(session, server, app.getDeployDir(), startCmd,
                commandTimeout, stream::log);
        stream.log("(重启命令退出码 " + restartExit + ")");
        if (restartExit != 0) {
            throw new IOException("重启命令退出码非0: " + restartExit);
        }
    }

    /**
     * 镜像发布：docker load → 校验镜像标签 → docker compose up -d → compose ps。
     *
     * <p>顺序有讲究：<b>先 load 再 up</b>。反过来 compose 会先按旧镜像把容器拉起来，
     * 再被 load 覆盖，最后跑的是旧代码，而日志显示"成功"。
     */
    private void dockerRelease(Session session, ServerNode server, AppService app,
                               DeployStream stream) throws Exception {
        String dir = app.getDeployDir();
        String imageFile = app.getJarName();

        // 1) compose / .env 随包一起推：镜像换了编排文件还是旧的，是最常见的"部署成功但没变化"
        uploadSidecarFile(session, app, app.getComposeFile(), stream);
        uploadSidecarFile(session, app, app.getEnvFile(), stream);

        // 2) docker load（tar.gz 可以直接喂给 load，不需要先解压）
        stream.log("导入镜像: docker load -i " + imageFile);
        int loadExit = execInDir(session, server, dir,
                "docker load -i " + quote(imageFile), commandTimeout, stream::log);
        if (loadExit != 0) {
            throw new IOException("docker load 失败（退出码 " + loadExit + "）。"
                    + "常见原因：包不是镜像（是构建上下文/基础镜像包）、包不完整、"
                    + "或镜像架构与服务器不符（在 Apple Silicon 上打包没钉 linux/amd64）");
        }

        // 3) 校验镜像标签：标签对不上时 compose 会安静地继续用旧镜像
        verifyLoadedImage(session, server, app, stream);

        // 4) compose up -d（v1/v2 自动适配，且强制去掉 --build）
        String startCmd = composeUpCommand(session, server, app, stream);
        stream.log("启动容器: " + startCmd);
        int upExit = execInDir(session, server, dir, startCmd, commandTimeout, stream::log);
        if (upExit != 0) {
            throw new IOException("容器启动失败（退出码 " + upExit + "）。"
                    + "看上面 stderr：端口被占、环境变量缺失、镜像架构不符都会在这里暴露");
        }

        // 5) 打印容器状态（不致命，纯粹让人一眼看到 Up/Exited）
        StringBuilder ps = new StringBuilder();
        String composeCmd = startCmd.contains("docker-compose") ? "docker-compose" : "docker compose";
        execInDir(session, server, dir, composeCmd + " ps", 20000, line -> {
            ps.append(line).append('\n');
            stream.log("[ps] " + line);
        });
    }

    /** 确认 load 进来的镜像标签存在，并打印镜像 ID 与架构。 */
    private void verifyLoadedImage(Session session, ServerNode server, AppService app,
                                   DeployStream stream) throws Exception {
        String image = app.getImageName();
        if (image == null || image.isBlank()) {
            stream.log("提示: 未配置 imageName，跳过镜像标签校验");
            return;
        }
        StringBuilder out = new StringBuilder();
        int code = execInDir(session, server, app.getDeployDir(),
                "docker image inspect " + quote(image) + " --format '{{.Id}} {{.Architecture}}'",
                20000, out::append);
        String v = out.toString().trim();
        if (code != 0 || v.isEmpty()) {
            throw new IOException("导入后找不到镜像 " + image + "。"
                    + "说明镜像包里的 tag 和服务配置的 imageName 不一致——"
                    + "改 imageName，或让打包脚本输出同一个 tag");
        }
        stream.log("镜像就绪: " + image + " → " + v);
    }

    /**
     * 生成 compose 启动命令。
     * <p>两个必须处理的现场问题：
     * <ol>
     *   <li><b>绝不带 --build</b>：离线镜像包场景下 {@code up -d --build} 会在
     *       {@code load metadata} 卡住（现场 registry-mirrors 常是坏的）。
     *       这里主动剥掉并提示，而不是让它挂在那里。</li>
     *   <li><b>compose v1/v2 差异</b>：老服务器只有 {@code docker-compose}，
     *       新装的是 {@code docker compose}。探测一次再决定用哪个。</li>
     * </ol>
     */
    private String composeUpCommand(Session session, ServerNode server, AppService app,
                                    DeployStream stream) throws Exception {
        String cmd = app.getStartCommand() == null ? "" : app.getStartCommand().trim();
        if (cmd.isEmpty()) {
            cmd = "docker compose up -d";
        }
        if (cmd.contains("--build")) {
            cmd = cmd.replaceAll("\\s*--build\\b", "").trim();
            stream.log("已忽略 --build：离线镜像包部署不需要构建，"
                    + "现场带 --build 会卡在 load metadata（拉不到基础镜像）");
        }

        StringBuilder out = new StringBuilder();
        execInDir(session, server, app.getDeployDir(),
                "docker compose version >/dev/null 2>&1 && echo COMPOSE_V2 || true; "
                        + "docker-compose version >/dev/null 2>&1 && echo COMPOSE_V1 || true",
                20000, out::append);
        String v = out.toString();

        if (!v.contains("COMPOSE_V2") && !v.contains("COMPOSE_V1")) {
            throw new IOException("服务器上没有 docker compose（v1/v2 都没有）。"
                    + "装 docker-compose 插件，或改用 docker run 脚本并相应修改启动命令");
        }
        if (!v.contains("COMPOSE_V2") && cmd.startsWith("docker compose")) {
            String swapped = cmd.replaceFirst("^docker compose", "docker-compose");
            stream.log("服务器只有 docker-compose v1，命令改为: " + swapped);
            return swapped;
        }
        return cmd;
    }

    /**
     * docker 环境预检：守护进程可达 + compose 可用。
     * <p>放在推送镜像之前，是因为"推完 70MB 才发现服务器没装 docker"是最浪费时间的失败。
     */
    private void probeDocker(Session session, ServerNode server, AppService app,
                             DeployStream stream) throws Exception {
        StringBuilder out = new StringBuilder();
        execInDir(session, server, app.getDeployDir(),
                "docker info >/dev/null 2>&1 && echo DOCKER_OK || echo DOCKER_FAIL; "
                        + "docker compose version >/dev/null 2>&1 && echo COMPOSE_V2 || true; "
                        + "docker-compose version >/dev/null 2>&1 && echo COMPOSE_V1 || true",
                30000, out::append);
        String v = out.toString();
        if (!v.contains("DOCKER_OK")) {
            throw new IOException("服务器上 docker 不可用（守护进程没起，或当前用户不在 docker 组）。"
                    + "用 sudo 提权，或把 SSH 用户加入 docker 组");
        }
        if (v.contains("COMPOSE_V2")) {
            stream.log("预检通过: docker 可用，compose 为 v2（docker compose）");
        } else if (v.contains("COMPOSE_V1")) {
            stream.log("预检通过: docker 可用，compose 为 v1（docker-compose）");
        } else {
            throw new IOException("服务器上 docker 可用但没有 compose 插件，无法 up -d");
        }
    }

    /** 在服务器上、指定目录内执行命令（自动处理 sudo 提权）。返回退出码。 */
    private int execInDir(Session session, ServerNode server, String dir, String cmd,
                          long timeoutMs, java.util.function.Consumer<String> logLine) throws Exception {
        if (cmd == null || cmd.isBlank()) {
            return 0;
        }
        String full;
        if (usesSudo(server)) {
            String sudoPwd = crypto.decrypt(server.getSudoPwdEnc());
            // sudo -i 会切到 root home，cd 必须包在 sudo 里面执行
            full = "echo " + quote(sudoPwd) + " | sudo -S -p '' -i bash -c "
                    + quote("cd " + quote(dir) + " && " + cmd);
        } else {
            full = "cd " + quote(dir) + " && " + cmd;
        }
        return ssh.execCommand(session, full, timeoutMs, logLine);
    }

    /** 是否对该服务器启用 sudo 提权。 */
    private boolean usesSudo(ServerNode server) {
        return Boolean.TRUE.equals(server.getSudoEnabled())
                && server.getSudoPwdEnc() != null && !server.getSudoPwdEnc().isEmpty();
    }

    /**
     * 上传随镜像一起下发的文本文件（compose / .env）。
     * <p>只在「配置了 + 本地存在」时才传：不配置就表示服务器上那份才是准的。
     */
    private void uploadSidecarFile(Session session, AppService app, String localRel,
                                   DeployStream stream) throws Exception {
        if (localRel == null || localRel.isBlank()) {
            return;
        }
        if (app.getLocalProjectPath() == null || app.getLocalProjectPath().isBlank()) {
            // 纯上传模式（没有本地项目）也可能配了 composeFile，这种情况下没有源文件可传
            stream.log("提示: 未配置本地项目路径，跳过上传 " + localRel + "（沿用服务器上已有的那份）");
            return;
        }
        Path local = Paths.get(app.getLocalProjectPath(), localRel);
        if (!Files.isRegularFile(local)) {
            stream.log("提示: 本地未找到 " + local + "，跳过上传（沿用服务器上已有的那份）");
            return;
        }
        String name = local.getFileName().toString();
        String remote = app.getDeployDir() + "/" + name;
        stream.log("上传编排文件: " + name + " -> " + remote);
        ssh.sftpUpload(session, local, remote, (d, t) -> stream.progress(d, t));
        if ("docker-compose.yml".equals(name) || "docker-compose.yaml".equals(name)
                || "compose.yml".equals(name) || "compose.yaml".equals(name)) {
            return;
        }
        stream.log("警告: " + name + " 不是 compose 的默认文件名，"
                + "启动命令里要显式写 -f " + name + "，否则 compose 找不到它");
    }

    /**
     * 把服务器上正在运行的镜像导出成一份可回滚的版本（仅镜像部署、且没有旧包文件时）。
     *
     * <p>场景：某个服务是别人手工 {@code docker load + up} 部署的，服务器上没有 tar.gz，
     * 工具第一次接手时既没有文件可归档、也没有版本记录。此时如果新版本健康检查失败，
     * 用户就会「部署一次、丢一个能用的版本」——所以这里用 {@code docker save} 反推。
     *
     * <p>整段是 best-effort：镜像名没配、没有容器在跑、save 失败，都只告警不中断部署。
     * 理由：归档失败不该阻止一次本来可以成功的部署，但日志要明确写出"本次没有回滚点"。
     */
    private AppVersion archiveRunningImage(Session session, ServerNode server, AppService app,
                                           DeployStream stream) {
        try {
            return doArchiveRunningImage(session, server, app, stream);
        } catch (Exception e) {
            // 归档是"有更好、没有也能部署"的动作：不能因为导出旧镜像失败就把整次部署干掉
            stream.log("警告: 导出运行中镜像失败（" + e.getMessage()
                    + "），本次部署没有可回滚的旧版本");
            log.warn("归档运行中镜像失败 service={}", app.getName(), e);
            return null;
        }
    }

    private AppVersion doArchiveRunningImage(Session session, ServerNode server, AppService app,
                                             DeployStream stream) throws Exception {
        String image = app.getImageName();
        if (image == null || image.isBlank()) {
            stream.log("提示: 服务器上没有旧镜像包，且未配置 imageName，本次部署没有可回滚的旧版本");
            return null;
        }
        String dir = app.getDeployDir();
        StringBuilder list = new StringBuilder();
        execInDir(session, server, dir, "docker ps --format '{{.Names}}|{{.Image}}' 2>/dev/null || true",
                20000, line -> list.append(line).append('\n'));
        boolean running = false;
        for (String line : list.toString().split("\n")) {
            String[] parts = line.trim().split("\\|", 2);
            if (parts.length == 2 && parts[1].trim().equals(image)) {
                running = true;
                break;
            }
        }
        if (!running) {
            stream.log("提示: 没有容器在用 " + image + "，本次部署没有可回滚的旧版本");
            return null;
        }

        String tmpName = ".rollback-" + timestamp() + ".tar.gz";
        stream.log("服务器上已有运行中的 " + image + "，导出为可回滚版本（docker save）...");
        int code = execInDir(session, server, dir,
                "docker save " + quote(image) + " | gzip > " + quote(tmpName),
                Math.max(commandTimeout, 300000), stream::log);
        if (code != 0) {
            stream.log("警告: docker save 失败（退出码 " + code + "），本次部署没有可回滚的旧版本");
            return null;
        }
        String remoteTmp = dir + "/" + tmpName;
        Path local = tmpFile(app.getJarName());
        AppVersion old = null;
        try {
            stream.log("下载导出的旧镜像...");
            ssh.sftpDownload(session, remoteTmp, local, (d, t) -> stream.progress(d, t));
            if (minio.isConfigured()) {
                String objectKey = minioObjectKey(app.getId(), app.getJarName());
                minio.upload(local, objectKey);
                stream.log("已归档到 MinIO: " + objectKey);
                old = new AppVersion();
                old.setServiceId(app.getId());
                old.setObjectKey(objectKey);
            } else {
                Path snapshot = snapshotPath(app, app.getJarName());
                Files.createDirectories(snapshot.getParent());
                Files.copy(local, snapshot, StandardCopyOption.REPLACE_EXISTING);
                stream.log("已归档到本地: " + snapshot.getFileName());
                old = new AppVersion();
                old.setServiceId(app.getId());
                old.setLocalFilePath(snapshot.toAbsolutePath().toString());
            }
            old.setSize(tryReadSize(local));
            old.setSource("部署前归档（运行中镜像 docker save）");
            old.setIsCurrent(false);
            old.setDeployTime(LocalDateTime.now());
            old = versionRepo.save(old);
            stream.log("回滚点已就绪: 版本 #" + old.getId());
        } finally {
            try {
                Files.deleteIfExists(local);
            } catch (IOException ignore) {
            }
            try {
                execInDir(session, server, dir, "rm -f " + quote(tmpName), 20000, line -> {
                });
            } catch (Exception ignore) {
            }
        }
        return old;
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
            stream.log("上传回滚版本" + (app.isDocker() ? "镜像包" : " jar") + "…");
            ssh.sftpUpload(session, localJar, dir + "/" + tmpName, (d, t) -> stream.progress(d, t));
            int mvExit = ssh.execCommand(session, "cd " + quote(dir)
                    + " && mv -f " + quote(tmpName) + " " + quote(jar), 20000, stream::log);
            if (mvExit != 0) {
                throw new IOException("回滚替换文件失败，退出码 " + mvExit);
            }
            // 镜像回滚 = 把旧 tar.gz 重新 load 覆盖同名 tag，再 up -d 重建容器
            releaseRemote(session, server, app, stream);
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

    // ====== 预检（只读） ======

    /**
     * 部署前预检：SSH 通不通、docker 与 compose 有没有、目录在不在且可写、
     * 健康检查地址当前返回什么。全程只读，不推文件、不重启容器。
     *
     * <p>为什么值得单独做：镜像部署的失败点几乎都在这些前提上，而且都不便宜——
     * 推一次 70MB 才报"docker 没权限"，或者 up -d 后才发现端口被占。
     * 预检把这些提前到 5 秒内暴露。
     */
    public List<String> precheck(Long serviceId) {
        AppService app = appRepo.findById(serviceId)
                .orElseThrow(() -> new IllegalArgumentException("服务不存在: " + serviceId));
        ServerNode server = serverRepo.findById(app.getServerId())
                .orElseThrow(() -> new IllegalArgumentException("服务器不存在"));

        List<String> lines = new ArrayList<>();
        lines.add("服务: " + app.getName() + "  [" + app.deployTypeLabel() + "]");
        lines.add("服务器: " + server.getName() + " (" + server.getHost() + ":" + server.getPort() + ")");
        lines.add("目录: " + app.getDeployDir());
        lines.add("sudo 提权: " + (usesSudo(server) ? "启用" : "未启用"));

        Session session = null;
        try {
            String pwd = crypto.decrypt(server.getPasswordEnc());
            session = ssh.openSession(server.getHost(), server.getPort(), server.getUsername(), pwd);
            lines.add("SSH: ✓ 连接成功");

            // 部署目录
            StringBuilder dirOut = new StringBuilder();
            execInDir(session, server, "/",
                    "test -d " + quote(app.getDeployDir()) + " && echo DIR_OK || echo DIR_MISSING",
                    15000, dirOut::append);
            boolean dirExists = dirOut.toString().contains("DIR_OK");
            lines.add("部署目录: " + (dirExists ? "✓ 存在" : "✗ 不存在（首次部署前先 mkdir -p）"));
            if (dirExists) {
                StringBuilder w = new StringBuilder();
                execInDir(session, server, app.getDeployDir(),
                        "test -w . && echo WRITABLE || echo READONLY", 15000, w::append);
                lines.add("目录可写: " + (w.toString().contains("WRITABLE") ? "✓ 是" : "✗ 否（sudo/属主问题）"));
            }

            // docker 环境（只对镜像部署有意义）
            if (app.isDocker()) {
                StringBuilder out = new StringBuilder();
                execInDir(session, server, dirExists ? app.getDeployDir() : "/",
                        "docker info >/dev/null 2>&1 && echo DOCKER_OK || echo DOCKER_FAIL; "
                                + "docker compose version >/dev/null 2>&1 && echo COMPOSE_V2 || true; "
                                + "docker-compose version >/dev/null 2>&1 && echo COMPOSE_V1 || true",
                        30000, out::append);
                String v = out.toString();
                lines.add("docker: " + (v.contains("DOCKER_OK")
                        ? "✓ 可用" : "✗ 不可用（守护进程没起，或用户不在 docker 组）"));
                lines.add("compose: " + (v.contains("COMPOSE_V2") ? "✓ v2（docker compose）"
                        : v.contains("COMPOSE_V1") ? "✓ v1（docker-compose）" : "✗ 未安装"));
                if (app.getImageName() != null && !app.getImageName().isBlank()) {
                    StringBuilder img = new StringBuilder();
                    int c = execInDir(session, server, dirExists ? app.getDeployDir() : "/",
                            "docker image inspect " + quote(app.getImageName())
                                    + " --format '{{.Id}}' 2>/dev/null || echo NOT_FOUND",
                            20000, img::append);
                    lines.add("目标镜像: " + (c == 0 && !img.toString().contains("NOT_FOUND")
                            ? "已在服务器上 " + app.getImageName() + "（本次会覆盖同名 tag）"
                            : "服务器上还没有 " + app.getImageName()));
                    lines.addAll(reportRunningContainers(session, server, app));
                }
            }

            // 健康检查地址（当前状态）
            if (app.getHealthCheckUrl() != null && !app.getHealthCheckUrl().isBlank()) {
                StringBuilder hc = new StringBuilder();
                ssh.execCommand(session, "curl -s -o /dev/null -w '%{http_code}' --max-time 5 "
                                + quote(app.getHealthCheckUrl()) + " 2>/dev/null",
                        15000, hc::append);
                String code = hc.toString().trim();
                lines.add("健康检查: " + app.getHealthCheckUrl() + " → HTTP "
                        + (code.isEmpty() ? "000（连不上，服务可能还没起）" : code));
            } else {
                lines.add("健康检查: 未配置（部署后不会自动验证，也不会自动回滚）");
            }
        } catch (Exception e) {
            lines.add("✗ 预检中断: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            ssh.closeSession(session);
        }
        return lines;
    }

    /**
     * 找出正在用目标镜像跑的容器，并报告它的 compose 工作目录。
     *
     * <p>这条是为了「接管一个已经手工部署过的服务」：容器已经在跑，但 compose 文件
     * 在哪个目录、是不是 compose 起的，只有 inspect 的 label 知道。
     * 部署目录填错时，{@code docker compose up -d} 会在另一个目录新建一套容器，
     * 表现为"部署成功但旧容器还在跑、端口没换"——最难查的一类。
     */
    private List<String> reportRunningContainers(Session session, ServerNode server, AppService app) {
        List<String> out = new ArrayList<>();
        String image = app.getImageName();
        if (image == null || image.isBlank()) {
            return out;
        }
        try {
            StringBuilder list = new StringBuilder();
            // 注意：execCommand 的回调是「逐行」给的，不带换行符。这里要按行解析，
            // 必须自己补 '\n'，否则多行会粘成一行（表现为只认到第一个容器）。
            execInDir(session, server, "/",
                    "docker ps --format '{{.Names}}|{{.Image}}' 2>/dev/null || true",
                    20000, line -> list.append(line).append('\n'));
            List<String> names = new ArrayList<>();
            for (String line : list.toString().split("\n")) {
                String[] parts = line.trim().split("\\|", 2);
                if (parts.length == 2 && parts[1].trim().equals(image)) {
                    names.add(parts[0].trim());
                }
            }
            if (names.isEmpty()) {
                out.add("运行中容器: 没有容器在用 " + image + "（下面列出服务器上正在跑的容器，便于核对）");
                int shown = 0;
                for (String line : list.toString().split("\n")) {
                    String t = line.trim();
                    if (t.isEmpty() || !t.contains("|")) {
                        continue;
                    }
                    out.add("  · " + t.replace("|", "  ←  "));
                    if (++shown >= 10) {
                        out.add("  · …");
                        break;
                    }
                }
                return out;
            }
            for (String name : names) {
                StringBuilder info = new StringBuilder();
                execInDir(session, server, "/",
                        "docker inspect " + quote(name)
                                + " --format '{{index .Config.Labels \"com.docker.compose.project.working_dir\"}}'",
                        20000, line -> info.append(line).append('\n'));
                String workDir = info.toString().trim();
                out.add("运行中容器: " + name + " → compose 工作目录 "
                        + (workDir.isEmpty() ? "未知（不是 compose 起的，或是 docker run）" : workDir));

                // 大屏最容易踩的坑：PUBLIC_BASE_URL 写成 127.0.0.1 时，健康检查照样 200，
                // 但远程用户打开产物是白屏。这里只读这一个变量，不打印其它环境变量。
                StringBuilder pub = new StringBuilder();
                execInDir(session, server, "/",
                        "docker inspect " + quote(name)
                                + " --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null "
                                + "| grep '^PUBLIC_BASE_URL=' || true",
                        20000, line -> pub.append(line).append('\n'));
                String publicBase = pub.toString().trim();
                if (!publicBase.isEmpty()) {
                    String val = publicBase.substring(publicBase.indexOf('=') + 1);
                    boolean loopback = val.contains("127.0.0.1") || val.contains("localhost");
                    out.add("  PUBLIC_BASE_URL=" + val + (loopback
                            ? "  ⚠ 本机地址：远程浏览器打开大屏产物会白屏，改成 http://<服务器IP> 或反代域名"
                            : "  ✓"));
                }
            }
        } catch (Exception e) {
            out.add("运行中容器: 查询失败（" + e.getMessage() + "）");
        }
        return out;
    }

    // ====== 版本管理 ======

    /** 本地版本库目录：{versionDir}/{serviceId}（默认 ./data/versions/{serviceId}） */
    private Path versionsDir(Long serviceId) {
        return Paths.get(versionDir, String.valueOf(serviceId));
    }

    /** 快照文件路径：{versionDir}/{serviceId}/{时间戳}-{jarName}；目录不存在时自动创建 */
    private Path snapshotPath(AppService app, String jarName) {
        Path dir = versionsDir(app.getId());
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建本地版本目录 " + dir + ": " + e.getMessage(), e);
        }
        return dir.resolve(timestamp() + "-" + jarName);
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
