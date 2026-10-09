package com.deploytool.ssh;

import com.jcraft.jsch.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * SSH/SFTP 底层封装，基于 JSch（mwiede 维护版，兼容新版 OpenSSH 算法）。
 * 一次部署内复用同一个 Session。
 */
@Slf4j
@Service
public class SshService {

    @Value("${deploy-tool.ssh.connect-timeout:15000}")
    private int connectTimeout;

    /**
     * 建立SSH会话。StrictHostKeyChecking=no：内网工具，免首次交互确认。
     */
    public Session openSession(String host, int port, String user, String password) throws Exception {
        JSch jsch = new JSch();
        Session session = jsch.getSession(user, host, port);
        session.setPassword(password);
        java.util.Properties cfg = new java.util.Properties();
        cfg.put("StrictHostKeyChecking", "no");
        cfg.put("PreferredAuthentications", "password");
        session.setConfig(cfg);
        session.setTimeout(0); // socket read 不设总超时，命令级自己控制
        session.connect(connectTimeout);
        return session;
    }

    /** 连接测试：能连上并执行 echo 即认为通 */
    public void testConnection(String host, int port, String user, String password,
                               StringBuilder output) throws Exception {
        Session session = null;
        try {
            session = openSession(host, port, user, password);
            execCommand(session, "echo __connect_ok__", Duration.ofSeconds(10).toMillis(), line -> {
                if (output != null && !line.contains("__connect_ok__")) {
                    output.append(line).append('\n');
                }
            });
        } finally {
            closeSession(session);
        }
    }

    /**
     * SFTP 上传本地文件到远程路径（覆盖写）。
     * progress: (已传输字节, 总字节)
     */
    public void sftpUpload(Session session, Path localFile, String remotePath,
                           BiConsumer<Long, Long> progress) throws Exception {
        ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
        try {
            sftp.connect(connectTimeout);
            long size = java.nio.file.Files.size(localFile);
            sftp.put(localFile.toString(), remotePath, new SftpProgressMonitor() {
                private long lastReport = 0;

                @Override
                public void init(int op, String src, String dest, long max) {
                }

                @Override
                public boolean count(long transferredBytes) {
                    // 限流：进度回调每次至少间隔 1MB 或达到 99%+ 才回报，避免拖慢传输
                    if (transferredBytes - lastReport >= 1024 * 1024 || transferredBytes >= size) {
                        lastReport = transferredBytes;
                        if (progress != null) {
                            progress.accept(transferredBytes, size);
                        }
                    }
                    return true; // false 会取消上传
                }

                @Override
                public void end() {
                }
            }, ChannelSftp.OVERWRITE);
        } finally {
            sftp.disconnect();
        }
    }

    /**
     * 执行远程命令，stdout/stderr 逐行实时回调（stderr 行加前缀）。
     * 返回退出码。
     */
    public int execCommand(Session session, String command, long timeoutMs,
                           Consumer<String> lineConsumer) throws Exception {
        ChannelExec channel = (ChannelExec) session.openChannel("exec");
        try {
            channel.setCommand(command);
            channel.setInputStream(null);
            InputStream stdout = channel.getInputStream();
            InputStream stderr = channel.getErrStream();
            channel.connect(connectTimeout);

            LineBuffer outBuf = new LineBuffer(lineConsumer);
            LineBuffer errBuf = new LineBuffer(l -> lineConsumer.accept("[stderr] " + l));
            byte[] buf = new byte[8192];
            long deadline = System.currentTimeMillis() + timeoutMs;

            while (true) {
                drain(stdout, buf, outBuf);
                drain(stderr, buf, errBuf);
                if (channel.isClosed() && stdout.available() == 0 && stderr.available() == 0) {
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    channel.disconnect();
                    outBuf.flushRemaining();
                    errBuf.flushRemaining();
                    throw new IOException("远程命令超时(" + (timeoutMs / 1000) + "s): " + command);
                }
                Thread.sleep(30);
            }
            outBuf.flushRemaining();
            errBuf.flushRemaining();
            int exit = channel.getExitStatus();
            return exit == -1 ? 0 : exit;
        } finally {
            channel.disconnect();
        }
    }

    /**
     * SFTP 下载远程文件到本地。
     * progress: (已传输字节, 总字节)
     */
    public void sftpDownload(Session session, String remotePath, Path localFile,
                             BiConsumer<Long, Long> progress) throws Exception {
        ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
        try {
            sftp.connect(connectTimeout);
            long size = remoteFileSize(sftp, remotePath);
            java.nio.file.Files.createDirectories(localFile.getParent());
            try (var out = java.nio.file.Files.newOutputStream(localFile)) {
                sftp.get(remotePath, out, new SftpProgressMonitor() {
                    private long lastReport = 0;

                    @Override
                    public void init(int op, String src, String dest, long max) {
                    }

                    @Override
                    public boolean count(long transferredBytes) {
                        if (transferredBytes - lastReport >= 1024 * 1024 || transferredBytes >= size) {
                            lastReport = transferredBytes;
                            if (progress != null) {
                                progress.accept(transferredBytes, size);
                            }
                        }
                        return true;
                    }

                    @Override
                    public void end() {
                    }
                });
            }
        } finally {
            sftp.disconnect();
        }
    }

    /** 远程文件是否存在 */
    public boolean remoteFileExists(Session session, String remotePath) {
        ChannelSftp sftp = null;
        try {
            sftp = (ChannelSftp) session.openChannel("sftp");
            sftp.connect(connectTimeout);
            try {
                sftp.stat(remotePath);
                return true;
            } catch (SftpException e) {
                return false;
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (sftp != null) {
                sftp.disconnect();
            }
        }
    }

    private long remoteFileSize(ChannelSftp sftp, String remotePath) throws Exception {
        try {
            return sftp.stat(remotePath).getSize();
        } catch (SftpException e) {
            return 0L;
        }
    }

    /** 读取远程文件内容（小文件，如版本信息） */
    public String readRemoteFile(Session session, String path) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        execCommand(session, "cat " + quote(path), Duration.ofSeconds(10).toMillis(), line -> {
            bos.writeBytes(line.getBytes(StandardCharsets.UTF_8));
            bos.write('\n');
        });
        return bos.toString(StandardCharsets.UTF_8).trim();
    }

    public void closeSession(Session session) {
        if (session != null && session.isConnected()) {
            try {
                session.disconnect();
            } catch (Exception ignore) {
            }
        }
    }

    private void drain(InputStream is, byte[] buf, LineBuffer lb) throws IOException {
        while (is.available() > 0) {
            int n = is.read(buf);
            if (n < 0) {
                lb.flushRemaining();
                return;
            }
            lb.feed(buf, n);
        }
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** 按行切分的缓冲 */
    private static class LineBuffer {
        private final StringBuilder sb = new StringBuilder(256);
        private final Consumer<String> consumer;

        LineBuffer(Consumer<String> consumer) {
            this.consumer = consumer;
        }

        void feed(byte[] buf, int len) {
            for (int i = 0; i < len; i++) {
                char c = (char) (buf[i] & 0xFF);
                if (c == '\n') {
                    emit();
                } else if (c != '\r') {
                    sb.append(c);
                }
            }
        }

        void flushRemaining() {
            if (!sb.isEmpty()) {
                emit();
            }
        }

        private void emit() {
            String line = sb.toString();
            sb.setLength(0);
            if (!line.isBlank()) {
                consumer.accept(line);
            }
        }
    }
}
