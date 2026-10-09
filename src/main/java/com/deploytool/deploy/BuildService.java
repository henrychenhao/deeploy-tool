package com.deploytool.deploy;

import com.deploytool.entity.AppService;
import com.deploytool.entity.BuildConfig;
import com.deploytool.repo.BuildConfigRepo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 本地构建执行器：跑 mvn、实时推输出、校验产物新鲜度。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BuildService {

    private final BuildConfigRepo buildConfigRepo;

    public boolean isConfigured() {
        BuildConfig c = buildConfigRepo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        return c != null && c.getMavenExecutable() != null && !c.getMavenExecutable().isBlank()
                && c.getJavaHome() != null && !c.getJavaHome().isBlank();
    }

    /**
     * 执行构建并返回本次构建产出的 jar 路径。
     *
     * @param app        目标服务（取 localProjectPath）
     * @param command    构建命令（如 mvn clean install -DskipTests ...）
     * @param logLine    实时日志回调（每行一推）
     */
    public Path runBuild(AppService app, String command, Consumer<String> logLine) throws Exception {
        BuildConfig cfg = buildConfigRepo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        if (cfg == null || !isConfigured()) {
            throw new IllegalStateException("构建环境未配置，请到配置管理页填写 Maven 与 JAVA_HOME");
        }
        Path projectDir = Paths.get(app.getLocalProjectPath());
        if (app.getLocalProjectPath() == null || app.getLocalProjectPath().isBlank()
                || !Files.isDirectory(projectDir)) {
            throw new IllegalStateException("服务未配置有效的本地项目路径: " + app.getLocalProjectPath());
        }
        if (!Files.isExecutable(Paths.get(cfg.getMavenExecutable()))) {
            throw new IllegalStateException("Maven 可执行文件不存在或不可执行: " + cfg.getMavenExecutable());
        }
        if (!Files.isDirectory(Paths.get(cfg.getJavaHome()))) {
            throw new IllegalStateException("JAVA_HOME 目录不存在: " + cfg.getJavaHome());
        }

        long buildStart = System.currentTimeMillis();
        int timeoutSec = cfg.getBuildTimeoutSec() == null ? 900 : cfg.getBuildTimeoutSec();

        // 追加 -B 批处理模式（禁用下载进度条刷屏）；settings.xml 指定时附加 -s
        String cmd = command + " -B";
        if (cfg.getSettingsXmlPath() != null && !cfg.getSettingsXmlPath().isBlank()) {
            cmd += " -s " + "'" + cfg.getSettingsXmlPath().replace("'", "'\\''") + "'";
        }

        logLine.accept("==== 开始构建 " + LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " ====");
        logLine.accept("目录: " + projectDir);
        logLine.accept("命令: " + cmd);
        logLine.accept("JAVA_HOME: " + cfg.getJavaHome());

        ProcessBuilder pb = new ProcessBuilder("bash", "-lc", cmd);
        pb.directory(projectDir.toFile());
        pb.redirectErrorStream(true);
        String javaBin = Paths.get(cfg.getJavaHome(), "bin").toAbsolutePath().toString();
        String mvnDir = Paths.get(cfg.getMavenExecutable()).getParent().toAbsolutePath().toString();
        pb.environment().put("JAVA_HOME", cfg.getJavaHome());
        pb.environment().put("PATH", javaBin + ":" + mvnDir + ":"
                + pb.environment().getOrDefault("PATH", "/usr/bin:/bin"));

        Process p = pb.start();
        // 读输出的守护线程：进程卡死时主线程超时强杀，读线程随之退出
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    logLine.accept("[build] " + line);
                }
            } catch (IOException ignore) {
            }
        }, "build-output-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            throw new IOException("构建超时（" + timeoutSec + "s），已终止。可到配置页调大超时时间");
        }
        reader.join(3000);
        int exit = p.exitValue();
        if (exit != 0) {
            throw new IOException("构建失败，退出码 " + exit + "（详细输出见上方日志）");
        }
        logLine.accept("==== 构建成功，耗时 "
                + Duration.ofMillis(System.currentTimeMillis() - buildStart).toSeconds() + "s ====");

        // 校验产物新鲜度：target 下最新 jar 的修改时间必须晚于构建开始，防止部署旧包
        Path jar = findFreshJar(projectDir, buildStart)
                .orElseThrow(() -> new IOException("构建成功但未在 target 下找到本次构建的 jar 产物"
                        + "（构建开始于 " + LocalDateTime.ofInstant(
                        java.time.Instant.ofEpochMilli(buildStart), java.time.ZoneId.systemDefault()) + "）"));
        logLine.accept("构建产物: " + jar.getFileName());
        return jar;
    }

    /** 找 target 下修改时间晚于 buildStart 的最新 jar */
    private Optional<Path> findFreshJar(Path projectDir, long buildStart) {
        Path target = projectDir.resolve("target");
        if (!Files.isDirectory(target)) {
            return Optional.empty();
        }
        try (var files = Files.list(target)) {
            return files
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return !n.contains("-sources") && !n.contains("-javadoc") && !n.contains("-tests");
                    })
                    .filter(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis() >= buildStart - 5000;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .max(Comparator.comparingLong(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }));
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}