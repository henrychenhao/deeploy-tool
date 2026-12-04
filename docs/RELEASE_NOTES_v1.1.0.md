## Deploy Desk v1.1.0 — 商用化就绪版本

这个版本把 Deploy Desk 从"自己用的工具"升级为"可以放心交给同行用的基础版本"。核心部署能力不变，补齐了安全底线和交付体验。

### 安全（商用必需）

- **本地登录认证**：默认开启，不设弱默认密码；未配置密码时启动生成 16 位随机密码并打印一次。可用 `DEPLOY_AUTH_ENABLED=false` 关闭（仅开发调试）。
- **操作审计**：部署、回滚、配置变更、登录等写操作全部留痕，记录操作人、时间、来源 IP、状态码、耗时；只记元数据，不记请求体，密码不会进日志。
- **凭据治理**：数据库密码、面板账号全部改为环境变量，代码与配置中不留明文密码；旧版本暴露过的密码请视为已泄露并轮换。

### 版本库：MinIO 改为可选

- **默认本地文件夹**：版本快照存 `./data/versions/{服务ID}/`，开箱即用，不需要 MinIO 环境。可用 `DEPLOY_VERSION_DIR` 改目录。
- **随时切换**：配置页可清空 MinIO 配置切回本地；四项配置齐全才启用，避免半截配置。
- 已有 MinIO 的用户不受影响，回滚能力完全一致。

### 核心能力（沿用）

- 一键部署：构建 → 上传 → 重启 → 健康检查 → 失败自动回滚
- jar 与 docker 离线镜像包共用同一流水线
- SFTP 原子替换（`.uploading` → `mv`），中断不损坏旧包
- 部署前只读预检，5 秒内暴露环境问题
- SSE 实时日志，终端风格界面
- 版本快照与一键回滚

### 快速开始

```bash
git clone https://github.com/henrychenhao/deeploy-tool.git
cd deeploy-tool
mvn clean package -DskipTests
DEPLOY_DB_PASSWORD='你的数据库密码' \
DEPLOY_AUTH_PASSWORD='你的面板密码' \
java -jar target/deploy-tool-1.0.0.jar
```

浏览器打开 `http://127.0.0.1:8899`。也可以直接下载下方编译好的 `deploy-tool-1.0.0.jar`，跳过 Maven 打包步骤。

环境要求：JDK 17+、MySQL 5.7+（持久化）、本机能 SSH 到目标服务器。详见 [README](https://github.com/henrychenhao/deeploy-tool#readme)。

MIT 许可，可商用可二开。问题与建议欢迎提 issue。
