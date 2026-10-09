package com.deploytool.web;

import com.deploytool.deploy.DeployService;
import com.deploytool.dto.Vos;
import com.deploytool.entity.AppService;
import com.deploytool.repo.AppServiceRepo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/apps")
@RequiredArgsConstructor
public class AppServiceController {

    private final AppServiceRepo appRepo;
    private final DeployService deployService;

    @GetMapping
    public List<Vos.AppServiceVo> list(@RequestParam(required = false) Long serverId) {
        List<AppService> list = (serverId == null)
                ? appRepo.findAll()
                : appRepo.findByServerIdOrderByName(serverId);
        return list.stream().map(this::toVo).toList();
    }

    @PostMapping
    public Vos.AppServiceVo create(@RequestBody Vos.AppServiceVo req) {
        AppService s = new AppService();
        apply(req, s);
        s = appRepo.save(s);
        return toVo(s);
    }

    @PutMapping("/{id}")
    public Vos.AppServiceVo update(@PathVariable Long id, @RequestBody Vos.AppServiceVo req) {
        AppService s = appRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("服务不存在: " + id));
        apply(req, s);
        s = appRepo.save(s);
        return toVo(s);
    }

    @DeleteMapping("/{id}")
    public Vos.Result delete(@PathVariable Long id) {
        if (!appRepo.existsById(id)) {
            return Vos.Result.fail("服务不存在");
        }
        appRepo.deleteById(id);
        return Vos.Result.ok("已删除");
    }

    /** 扫描该服务本地项目 target 下的最新 jar，供前端确认 */
    @GetMapping("/{id}/latest-build")
    public Vos.LatestBuildVo latestBuild(@PathVariable Long id) {
        AppService s = appRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("服务不存在: " + id));
        if (s.getLocalProjectPath() == null || s.getLocalProjectPath().isBlank()) {
            return new Vos.LatestBuildVo(false, null, 0, null, null, "未配置本地项目路径");
        }
        return deployService.findLatestBuild(s.getLocalProjectPath())
                .map(b -> new Vos.LatestBuildVo(true, b.fileName(), b.size(),
                        readable(b.size()), b.buildTime(), "找到最新构建"))
                .orElseGet(() -> new Vos.LatestBuildVo(false, null, 0, null, null,
                        "未在 " + s.getLocalProjectPath() + "/target 下找到 jar"));
    }

private void apply(Vos.AppServiceVo req, AppService s) {
        s.setServerId(req.serverId());
        s.setName(req.name());
        s.setJarName(req.jarName());
        s.setDeployDir(req.deployDir());
        if (req.startCommand() != null && !req.startCommand().isBlank()) {
            s.setStartCommand(req.startCommand());
        }
        if (req.keepVersions() != null && req.keepVersions() > 0) {
            s.setKeepVersions(req.keepVersions());
        }
        s.setLocalProjectPath(req.localProjectPath());
        s.setBuildCommand(req.buildCommand());
        s.setHealthCheckUrl(req.healthCheckUrl());
        s.setHealthCheckCodes(req.healthCheckCodes());
        if (req.healthTimeoutSec() != null && req.healthTimeoutSec() >= 10) {
            s.setHealthTimeoutSec(req.healthTimeoutSec());
        }
        if (req.autoRollback() != null) {
            s.setAutoRollback(req.autoRollback());
        }
        s.setRemark(req.remark());
    }

    private Vos.AppServiceVo toVo(AppService s) {
        return new Vos.AppServiceVo(
                s.getId(), s.getServerId(), s.getName(), s.getJarName(), s.getDeployDir(),
                s.getStartCommand(), s.getBackupEnabled(), s.getKeepVersions(),
                s.getLocalProjectPath(), s.getBuildCommand(),
                s.getHealthCheckUrl(), s.getHealthCheckCodes(),
                s.getHealthTimeoutSec(), s.getAutoRollback(), s.getRemark(),
                Vos.fmt(s.getCreateTime()), Vos.fmt(s.getUpdateTime()));
    }

    private static String readable(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format("%.1fKB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1fMB", bytes / 1024.0 / 1024);
        return String.format("%.2fGB", bytes / 1024.0 / 1024 / 1024);
    }
}
