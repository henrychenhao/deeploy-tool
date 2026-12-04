package com.deploytool.deploy;

import com.deploytool.entity.AppService;
import com.deploytool.entity.BuildConfig;
import com.deploytool.repo.BuildConfigRepo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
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
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 本地构建执行器：跑构建命令、实时推输出、校验产物新鲜度。
 *
 * <p>两种形态：
 * <ul>
 *   <li>{@link #runBuild}：Maven 打 jar。要求构建环境（mvn + JAVA_HOME）已配置，
 *       产物取 {@code target/*.jar}；</li>
 *   <li>{@link #runImageBuild}：打离线镜像包（比如 {@code ./package-image.sh --as-image}）。
 *       不要求 Maven，产物取 {@code dist/} 下本次新生成的镜像 tar.gz。</li>
 * </ul>
 * 共同点是「只认本次构建的产物」——用修改时间卡住构建开始时刻，防止把上一次的旧包推上线。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BuildService {

    private final BuildConfigRepo buildConfigRepo;

    /** 构建环境是否可用（只对 Maven 打 jar 有意义）。 */
    public boolean isConfigured() {
        BuildConfig c = buildConfigRepo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        return c != null && c.getMavenExecutable() != null && !c.getMavenExecutable().isBlank()
                && c.getJavaHome() != null && !c.getJavaHome().isBlank();
    }

    /**
     * 执行 Maven 构建并返回本次产出的 jar。
     *
     * @param app     目标服务（取 localProjectPath）
     * @param command 构建命令（如 mvn clean install -DskipTests ...）
     * @param logLine 实时日志回调（每行一推）
     */
    public Path runBuild(AppService app, String command, Consumer<String> logLine) throws Exception {
        BuildConfig cfg = buildConfigRepo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        if (cfg == null || !isConfigured()) {
            throw new IllegalStateException("构建环境未配置，请到配置管理页填写 Maven 与 JAVA_HOME");
        }
        if (!Files.isExecutable(Paths.get(cfg.getMavenExecutable()))) {
            throw new IllegalStateException("Maven 可执行文件不存在或不可执行: " + cfg.getMavenExecutable());
        }
        if (!Files.isDirectory(Paths.get(cfg.getJavaHome()))) {
            throw new IllegalStateException("JAVA_HOME 目录不存在: " + cfg.getJavaHome());
        }

        // 追加 -B 批处理模式（禁用下载进度条刷屏）；settings.xml 指定时附加 -s
        String cmd = command + " -B";
        if (cfg.getSettingsXmlPath() != null && !cfg.getSettingsXmlPath().isBlank()) {
            cmd += " -s " + "'" + cfg.getSettingsXmlPath().replace("'", "'\\''") + "'";
        }

        long buildStart = System.currentTimeMillis();
        int timeoutSec = cfg.getBuildTimeoutSec() == null ? 900 : cfg.getBuildTimeoutSec();
        Path projectDir = projectDir(app);

        logLine.accept("==== 开始构建 " + now() + " ====");
        logLine.accept("目录: " + projectDir);
        logLine.accept("命令: " + cmd);
        logLine.accept("JAVA_HOME: " + cfg.getJavaHome());

        runCommand(projectDir, cmd, timeoutSec, logLine,
                // PATH 前置 JDK 与 mvn 所在目录：包装脚本里写 `mvn` 也能命中配置的那个
                env -> {
                    String javaBin = Paths.get(cfg.getJavaHome(), "bin").toAbsolutePath().toString();
                    String mvnDir = Paths.get(cfg.getMavenExecutable()).getParent()
                            .toAbsolutePath().toString();
                    env.put("JAVA_HOME", cfg.getJavaHome());
                    env.put("PATH", javaBin + ":" + mvnDir + ":"
                            + env.getOrDefault("PATH", "/usr/bin:/bin"));
                });

        // 校验产物新鲜度：target 下最新 jar 的修改时间必须晚于构建开始，防止部署旧包
        Path jar = findFreshJar(projectDir, buildStart)
                .orElseThrow(() -> new IOException("构建成功但未在 target 下找到本次构建的 jar 产物"
                        + "（构建开始于 " + fmt(buildStart) + "）"));
        logLine.accept("构建产物: " + jar.getFileName());
        return jar;
    }

    /**
     * 执行镜像打包命令（如 {@code ./package-image.sh --as-image}），返回本次生成的镜像包。
     *
     * <p>与 {@link #runBuild} 的区别：不检查 Maven / JAVA_HOME（镜像构建只要 docker），
     * 不追加 {@code -B}，产物从 {@code dist/} 里挑镜像 tar.gz。
     * <p>为什么必须卡「本次新生成」：{@code dist/} 里通常同时躺着上一次的镜像包，
     * 挑错了就是"构建成功、部署的是旧镜像"，而 docker load 出来的 tag 一模一样，
     * 只有镜像 ID 变了——现场极难发现。
     */
    public Path runImageBuild(AppService app, String command, Consumer<String> logLine) throws Exception {
        Path projectDir = projectDir(app);
        BuildConfig cfg = buildConfigRepo.findById(BuildConfig.DEFAULT_ID).orElse(null);
        int timeoutSec = (cfg == null || cfg.getBuildTimeoutSec() == null) ? 1800 : cfg.getBuildTimeoutSec();

        long buildStart = System.currentTimeMillis();
        logLine.accept("==== 开始构建镜像包 " + now() + " ====");
        logLine.accept("目录: " + projectDir);
        logLine.accept("命令: " + command);
        logLine.accept("提示: 打包机需要 docker（buildx）。产物应落在 dist/*image*.tar.gz");

        runCommand(projectDir, command, timeoutSec, logLine, env -> {
            // 不强制 JAVA_HOME：Node/Python 项目的打包脚本与 JDK 无关。
            // 配了就把 mvn 目录挂上，方便同仓里的 java 项目顺手一起构建。
            if (cfg != null && cfg.getMavenExecutable() != null && !cfg.getMavenExecutable().isBlank()) {
                try {
                    String mvnDir = Paths.get(cfg.getMavenExecutable()).getParent()
                            .toAbsolutePath().toString();
                    env.put("PATH", mvnDir + ":" + env.getOrDefault("PATH", "/usr/bin:/bin"));
                } catch (Exception ignore) {
                }
            }
        });

        Path image = findFreshImage(projectDir, buildStart)
                .orElseThrow(() -> new IOException("构建成功但未在 " + projectDir.resolve("dist")
                        + " 下找到本次生成的镜像包（*.tar.gz；构建开始于 " + fmt(buildStart) + "）。"
                        + "确认打包命令用的是 --as-image，而不是只打构建上下文。"));
        logLine.accept("构建产物: " + image.getFileName() + " (" + readable(sizeOf(image)) + ")");
        return image;
    }

    // ====== 内部 ======

    private Path projectDir(AppService app) {
        if (app.getLocalProjectPath() == null || app.getLocalProjectPath().isBlank()) {
            throw new IllegalStateException("服务未配置本地项目路径");
        }
        Path dir = Paths.get(app.getLocalProjectPath());
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("服务配置的本地项目路径不存在: " + app.getLocalProjectPath());
        }
        return dir;
    }

    /** 执行一条 bash 命令，输出逐行回调；超时强杀；非 0 退出码抛异常。 */
    private void runCommand(Path projectDir, String cmd, int timeoutSec, Consumer<String> logLine,
                            Consumer<java.util.Map<String, String>> envCustomizer) throws Exception {
        long start = System.currentTimeMillis();
        ProcessBuilder pb = new ProcessBuilder("bash", "-lc", cmd);
        pb.directory(projectDir.toFile());
        pb.redirectErrorStream(true);
        envCustomizer.accept(pb.environment());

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
                + Duration.ofMillis(System.currentTimeMillis() - start).toSeconds() + "s ====");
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
                    .filter(p -> freshSince(p, buildStart))
                    .max(Comparator.comparingLong(this::mtime));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 找 dist 下修改时间晚于 buildStart 的最新镜像包。
     * <p>排除两类必然不是镜像的 tar.gz：基础镜像包（node-22-alpine-*.tar.gz）与
     * 构建上下文包（*-offline.tar.gz）。前者 load 进去是 node 官方镜像，
     * 后者根本没有镜像层，docker load 会直接报错。
     */
    private Optional<Path> findFreshImage(Path projectDir, long buildStart) {
        Path dist = projectDir.resolve("dist");
        if (!Files.isDirectory(dist)) {
            return Optional.empty();
        }
        try (var files = Files.list(dist)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return (n.endsWith(".tar.gz") || n.endsWith(".tgz") || n.endsWith(".tar"))
                                && !n.contains("-offline")
                                && !n.startsWith("node-");
                    })
                    .filter(p -> freshSince(p, buildStart))
                    // 优先 *image*，其次其它；同分再按时间
                    .max(Comparator
                            .comparing((Path p) -> p.getFileName().toString().contains("-image"))
                            .thenComparingLong(this::mtime));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private boolean freshSince(Path p, long buildStart) {
        return mtime(p) >= buildStart - 5000;
    }

    private long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private long sizeOf(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static String fmt(long epochMillis) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMillis),
                java.time.ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static String readable(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format("%.1fKB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1fMB", bytes / 1024.0 / 1024);
        return String.format("%.2fGB", bytes / 1024.0 / 1024 / 1024);
    }
}
