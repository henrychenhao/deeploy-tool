package com.deploytool.web;

import com.deploytool.dto.Vos;
import com.deploytool.entity.BuildConfig;
import com.deploytool.repo.BuildConfigRepo;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/build-config")
@RequiredArgsConstructor
public class BuildConfigController {

    private final BuildConfigRepo repo;

    @GetMapping
    public Vos.BuildConfigVo get() {
        BuildConfig c = repo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        if (c == null) {
            return new Vos.BuildConfigVo(false, null, null, null, null,
                    "尚未配置构建环境；配置后部署页可使用「构建并部署」");
        }
        return new Vos.BuildConfigVo(true, c.getMavenExecutable(), c.getJavaHome(),
                c.getSettingsXmlPath(), c.getBuildTimeoutSec(), "已配置");
    }

    @PostMapping
    public Vos.BuildConfigVo save(@RequestBody Vos.BuildConfigRequest req) {
        BuildConfig c = repo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        if (c == null) {
            c = new BuildConfig();
        }
        c.setMavenExecutable(req.mavenExecutable());
        c.setJavaHome(req.javaHome());
        c.setSettingsXmlPath(req.settingsXmlPath());
        if (req.buildTimeoutSec() != null && req.buildTimeoutSec() >= 60) {
            c.setBuildTimeoutSec(req.buildTimeoutSec());
        }
        repo.save(c);
        return get();
    }
}