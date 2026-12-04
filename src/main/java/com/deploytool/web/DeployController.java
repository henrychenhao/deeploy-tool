package com.deploytool.web;

import com.deploytool.deploy.DeployService;
import com.deploytool.dto.Vos;
import com.deploytool.entity.AppService;
import com.deploytool.entity.AppVersion;
import com.deploytool.entity.DeployRecord;
import com.deploytool.repo.AppServiceRepo;
import com.deploytool.repo.DeployRecordRepo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/deploy")
@RequiredArgsConstructor
public class DeployController {

    private final DeployService deployService;
    private final DeployRecordRepo recordRepo;
    private final AppServiceRepo appRepo;

    /**
     * 发起部署。三种来源：
     * 1) 上传产物：multipart file（JAR 传 .jar / 镜像部署传 .tar.gz）
     * 2) 自动扫描：file 为空时，按部署类型扫 target 最新 jar 或 dist 最新镜像包
     * 3) 构建并部署：build=true，先跑构建命令再部署本次产物
     */
    @PostMapping
    public Vos.Result deploy(@RequestParam Long serviceId,
                             @RequestParam(required = false) MultipartFile file,
                             @RequestParam(required = false, defaultValue = "false") boolean build)
            throws IOException {
        if (build) {
            Long rid = deployService.startBuildDeploy(serviceId);
            return Vos.Result.ok(Map.of("recordId", rid));
        }
        AppService app = appRepo.findById(serviceId)
                .orElseThrow(() -> new IllegalArgumentException("服务不存在: " + serviceId));
        boolean docker = app.isDocker();

        Path artifactFile;
        String sourceDesc;
        boolean deleteAfter;

        if (file != null && !file.isEmpty()) {
            // 上传场景：落盘到 data/uploads
            Path uploads = Paths.get("data", "uploads");
            Files.createDirectories(uploads);
            String safeName = file.getOriginalFilename();
            String rejectMsg = docker
                    ? "镜像部署请上传离线镜像包（.tar.gz / .tgz / .tar）"
                    : "jar 部署请上传 .jar 文件";
            if (safeName == null || safeName.isBlank() || !artifactNameOk(safeName, docker)) {
                return Vos.Result.fail(rejectMsg);
            }
            artifactFile = uploads.resolve(UUID.randomUUID() + "-" + safeName);
            file.transferTo(artifactFile.toFile());
            sourceDesc = (docker ? "上传镜像包: " : "上传 jar: ") + safeName
                    + " (" + readable(file.getSize()) + ")";
            deleteAfter = true;
        } else {
            // 自动扫描场景：按部署类型找本次要推的产物
            var b = deployService.findLatestArtifact(app).orElse(null);
            if (b == null) {
                return Vos.Result.fail(docker
                        ? "未在 " + app.getLocalProjectPath() + "/dist 下找到镜像包（*.tar.gz）。"
                        + "先执行 ./package-image.sh --as-image，或直接上传镜像包"
                        : "未配置本地项目路径或未找到构建产物，请配置 localProjectPath 或上传 jar 文件");
            }
            artifactFile = Paths.get(b.absolutePath());
            if (!Files.exists(artifactFile)) {
                return Vos.Result.fail("构建文件不存在: " + artifactFile);
            }
            sourceDesc = "自动扫描: " + b.fileName() + " (" + readable(b.size()) + ", " + b.buildTime() + ")";
            deleteAfter = false;
        }

        Long recordId = deployService.startDeploy(serviceId, artifactFile, sourceDesc, deleteAfter);
        return Vos.Result.ok(Map.of("recordId", recordId));
    }

    /** 按部署类型校验上传文件名，避免把构建上下文包当镜像包传上去（docker load 会直接报错）。 */
    private static boolean artifactNameOk(String name, boolean docker) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (!docker) {
            return n.endsWith(".jar");
        }
        if (n.contains("-offline")) {
            return false;
        }
        return n.endsWith(".tar.gz") || n.endsWith(".tgz") || n.endsWith(".tar");
    }

    /** 回滚：用指定版本的本地快照重新部署 */
    @PostMapping("/rollback/{versionId}")
    public Vos.Result rollback(@PathVariable Long versionId) {
        Long recordId = deployService.startRollback(versionId);
        return Vos.Result.ok(Map.of("recordId", recordId));
    }

    /** 某服务的版本列表 */
    @GetMapping("/versions")
    public List<Vos.AppVersionVo> versions(@RequestParam Long serviceId) {
        return deployService.listVersions(serviceId).stream()
                .map(this::toVersionVo)
                .toList();
    }

    /** 删除单个版本（当前运行版本不可删） */
    @DeleteMapping("/versions/{versionId}")
    public Vos.Result deleteVersion(@PathVariable Long versionId) {
        deployService.deleteVersion(versionId);
        return Vos.Result.ok("已删除");
    }

    /** 部署实时日志（SSE）。任务未结束会持续推流；已结束则回放完整日志后关闭。 */
    @GetMapping("/{recordId}/sse")
    public SseEmitter sse(@PathVariable Long recordId) {
        return deployService.subscribe(recordId);
    }

    @GetMapping("/records")
    public Page<Vos.DeployRecordVo> records(@RequestParam(defaultValue = "0") int page,
                                             @RequestParam(defaultValue = "20") int size) {
        return recordRepo.findAllByOrderByStartTimeDesc(PageRequest.of(page, size))
                .map(this::toSummary);
    }

    @GetMapping("/records/{id}")
    public Vos.DeployRecordVo detail(@PathVariable Long id) {
        DeployRecord r = recordRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("记录不存在: " + id));
        return new Vos.DeployRecordVo(
                r.getId(), r.getVersionId(), r.getServerName(), r.getServiceName(), r.getSource(),
                r.getStatus(), Vos.fmt(r.getStartTime()), Vos.fmt(r.getEndTime()),
                r.getDurationMs(), r.getError(), r.getLog());
    }

    private Vos.DeployRecordVo toSummary(DeployRecord r) {
        return new Vos.DeployRecordVo(
                r.getId(), r.getVersionId(), r.getServerName(), r.getServiceName(), r.getSource(),
                r.getStatus(), Vos.fmt(r.getStartTime()), Vos.fmt(r.getEndTime()),
                r.getDurationMs(), r.getError(), null);
    }

    private Vos.AppVersionVo toVersionVo(AppVersion v) {
        String fileName;
        if (v.getObjectKey() != null && !v.getObjectKey().isBlank()) {
            String key = v.getObjectKey();
            fileName = key.substring(key.lastIndexOf('/') + 1);
        } else if (v.getLocalFilePath() != null) {
            fileName = Paths.get(v.getLocalFilePath()).getFileName().toString();
        } else {
            fileName = "-";
        }
        return new Vos.AppVersionVo(
                v.getId(), v.getServiceId(), v.getDeployRecordId(), v.getSource(),
                fileName, v.getSize(),
                readable(v.getSize() == null ? 0 : v.getSize()),
                v.getIsCurrent(), Vos.fmt(v.getDeployTime()));
    }

    private static String readable(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format("%.1fKB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1fMB", bytes / 1024.0 / 1024);
        return String.format("%.2fGB", bytes / 1024.0 / 1024 / 1024);
    }
}