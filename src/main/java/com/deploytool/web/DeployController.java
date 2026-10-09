package com.deploytool.web;

import com.deploytool.deploy.DeployService;
import com.deploytool.dto.Vos;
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
     * 1) 上传 jar：multipart file
     * 2) 自动构建：file 为空时，扫描服务配置的本地项目 target 最新 jar
     * 3) 构建并部署：build=true，先跑 mvn 再部署本次产物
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
        Path jarFile;
        String sourceDesc;
        boolean deleteAfter;

        if (file != null && !file.isEmpty()) {
            // 上传场景：落盘到 data/uploads
            Path uploads = Paths.get("data", "uploads");
            Files.createDirectories(uploads);
            String safeName = file.getOriginalFilename();
            if (safeName == null || safeName.isBlank() || !safeName.endsWith(".jar")) {
                return Vos.Result.fail("请上传 .jar 文件");
            }
            jarFile = uploads.resolve(UUID.randomUUID() + "-" + safeName);
            file.transferTo(jarFile.toFile());
            sourceDesc = "上传 jar: " + safeName + " (" + readable(file.getSize()) + ")";
            deleteAfter = true;
        } else {
            // 自动构建场景：根据服务配置的本地项目路径扫描 target 最新 jar
            var b = appRepo.findById(serviceId)
                    .map(s -> deployService.findLatestBuild(s.getLocalProjectPath()).orElse(null))
                    .orElse(null);
            if (b == null) {
                return Vos.Result.fail("未配置本地项目路径或未找到构建产物，请配置 localProjectPath 或上传 jar 文件");
            }
            jarFile = Paths.get(b.absolutePath());
            if (!Files.exists(jarFile)) {
                return Vos.Result.fail("构建文件不存在: " + jarFile);
            }
            sourceDesc = "自动构建: " + b.fileName() + " (" + readable(b.size()) + ", " + b.buildTime() + ")";
            deleteAfter = false;
        }

        Long recordId = deployService.startDeploy(serviceId, jarFile, sourceDesc, deleteAfter);
        return Vos.Result.ok(Map.of("recordId", recordId));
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