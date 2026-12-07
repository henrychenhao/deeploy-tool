# Deploy Desk · Jar 部署工作台

![Java](https://img.shields.io/badge/Java-17%2B-orange?logo=openjdk)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-green)
![License](https://img.shields.io/badge/license-MIT-blue)
![部署方式](https://img.shields.io/badge/部署-本地单机%20·%20离线可用-lightgrey)

专为没有 CI 环境的外包 / 二开项目设计的本地部署工作台：改完代码 → 浏览器点一下 → jar 自动构建、上传、重启、健康检查、失败自动回滚，全程终端风格实时日志。支持 jar 与 docker 离线镜像包，版本快照默认存本地文件夹，不依赖 MinIO。

## 为什么需要它

每次更新代码后的繁琐流程：

```
切终端 → mvn package → scp 传 jar → ssh 登录 → sudo -i → 替换文件 → sh start.sh → 手动 curl 验证
```

现在只需要：

```
浏览器 → 选服务 → 构建并部署 → 看日志 → 完事
```

## 功能一览

| 模块 | 能力 |
|------|------|
| **一键部署** | 自动构建 / 上传产物 / 自动扫描，三种来源灵活切换；支持 **jar 包** 与 **docker 离线镜像包** 两种部署类型 |
| **SSH + SFTP** | 原子替换（`.uploading` → `mv`），中断不损坏旧包；支持 `sudo -i` 提权重启 |
| **版本管理** | 默认归档到本地文件夹，保留最近 N 个版本，一键回滚（镜像包同样可回滚）；可选接 MinIO 集中存放 |
| **健康检查** | 部署后轮询 HTTP 状态码确认服务就绪，支持自定义接受状态码（如 `200,401`） |
| **自动回滚** | 健康检查超时 → 自动推回上一个版本并重启验证，无需人工干预 |
| **部署预检** | 只读检查 SSH / docker / compose / 目录可写 / 健康检查现状，把失败提前到 5 秒内 |
| **构建集成** | 配置 Maven + JDK 路径后，点击一次完成 `mvn clean install` → 部署；镜像项目则跑打包脚本 |
| **持久化** | MySQL 存储配置和历史记录，密码 AES-GCM 加密，永不回传 |
| **实时日志** | SSE 推流，终端风格 UI，部署/构建/回滚全程可见 |

## 快速开始

### 环境要求

- JDK 17+（运行工具本身）
- Maven 3.6+（打包工具 + 构建你的项目）
- MySQL 5.7+（持久化）
- 本机能 SSH 到目标服务器

### 打包运行

```bash
git clone https://github.com/henrychenhao/deeploy-tool.git
cd deeploy-tool
mvn clean package -DskipTests
java -jar target/deploy-tool-1.0.0.jar
```

浏览器打开 `http://127.0.0.1:8899`

### 配置流程

1. **配置管理 → 构建环境**：填 Maven 路径和 JAVA_HOME（构建用 JDK 8，工具运行用 JDK 17+）
2. **配置管理 → MinIO 版本库（可选）**：默认不用管，版本快照存 `./data/versions/服务ID`；需要集中存放时才填 Endpoint / AccessKey / SecretKey / Bucket。点「清空配置」可随时切回本地文件夹。
3. **配置管理 → 新增服务器**：Host / 端口 / 用户名 / SSH 密码；需要 sudo 的勾选并填 sudo 密码
4. **配置管理 → 新增服务**：选部署类型（JAR / DOCKER）、部署目录、产物名、启动命令、本地项目路径、构建命令、健康检查地址

### 首次部署

1. 一键部署页 → 选服务器 → 选服务
2. jar 来源选「构建并部署」
3. 点「开始部署」→ 看终端日志实时滚动

### 版本库：本地文件夹 vs MinIO

| | 本地文件夹（默认） | MinIO（可选） |
|---|---|---|
| 前置环境 | 无，开箱即用 | 需要可用的 MinIO 服务和 bucket |
| 存放位置 | `./data/versions/服务ID/时间戳-产物` | `versions/服务ID/时间戳-产物` |
| 改目录 | 设 `DEPLOY_VERSION_DIR` | — |
| 回滚能力 | 完整支持 | 完整支持 |
| 适用场景 | 外包、二开、单机多项目 | 多机共享版本、历史包很多 |

切换不会删除已有快照：从 MinIO 切回本地后，旧的 MinIO 版本仍在 MinIO 上，但无法直接回滚，需要重新配置后才能拉回。

## 部署流水线

```
构建（可选）
  jar: mvn clean install -DskipTests ...        ← 实时输出 [build] 前缀
  镜像: ./package-image.sh --as-image            ← 产物在 dist/*image*.tar.gz
  产物新鲜度校验                                  ← 只认本次构建的产物
    ↓
环境预检（仅镜像部署）
  docker info / docker compose version / 目录可写 / 现有容器与工作目录
    ↓
归档旧版本
  SFTP 下载服务器当前产物 → 版本库归档（默认本地文件夹，可选 MinIO）
    ↓
上传替换
  SFTP 上传到 .uploading 临时文件
  mv -f 原子替换（中断不损坏旧包）
    ↓
发布
  jar : cd 目录 && sh start.sh（可选 sudo -i）
  镜像: docker load -i 包 → 校验镜像标签 → docker compose up -d → compose ps
    ↓
健康检查
  curl HTTP 状态码轮询（每 5s，最长 300s）
  命中接受状态码（200/401/...）→ ✓ 就绪
    ↓ 通过                  ↓ 超时
登记新版本 → 部署成功      自动回滚旧版本 → 再验证
  归档到版本库             标记为 ROLLED_BACK
  清理超出保留数的旧版本
```

jar 与镜像共用同一条流水线：归档、原子替换、健康检查、自动回滚、版本登记完全一致。
差别只有「产物从哪来」和「怎么让它生效」两步，所以镜像包和 jar 一样能回滚——
把上一版的 tar.gz 重新 `docker load` 覆盖同名 tag，再 `up -d` 即可。

## 镜像（docker）部署

用于大屏、边车这类「打包成镜像」的服务。现场推荐离线镜像包路线，服务器只 `docker load`，
不 build、不联网。

### 服务配置怎么填（以大屏服务为例）

| 字段 | 示例值 | 说明 |
|------|--------|------|
| 部署类型 | `DOCKER` | 切换后表单出现镜像相关字段 |
| 部署目录 | `/data/dashboard-mcp-service` | compose 文件与镜像包所在目录 |
| 镜像包文件名 | `dashboard-mcp-1.0.0-image-amd64.tar.gz` | 服务器上保留的名字，必须与本地产物同名 |
| 启动命令 | `docker compose up -d` | 不要写 `--build`（会被自动忽略） |
| 本地项目路径 | `.../dashboard-mcp-service` | 自动扫描 `dist/`、跑打包命令都基于它 |
| 打包命令 | `./package-image.sh --as-image` | 产物必须落在 `dist/*image*.tar.gz` |
| 镜像全名 | `sctel/dashboard-mcp:1.0.0` | load 之后校验标签，标签不对时 compose 会静默复用旧镜像 |
| compose 文件 | `docker-compose.yml` | 存在就随包上传，保证与仓库一致 |
| 环境变量文件 | `.env` | 存在就随包上传（`PUBLIC_BASE_URL` / `ARTIFACT_SECRET` 在这里） |
| 健康检查 | `http://127.0.0.1:3000/health` | 容器启动后轮询 |

### 三个必须知道的坑

1. **不要 `--build`**。离线包场景下 `docker compose up -d --build` 会卡在 `load metadata`
   （现场 registry-mirrors 常是坏的，拉不到 `node:22-alpine`）。工具会主动剥掉这个参数并提示。
2. **部署目录必须与现有容器的 compose 工作目录一致**。填错时 `up -d` 会在另一个目录
   起一套新容器，旧容器照样占着端口，表现为"部署成功但服务没变"。
   点「预检」会打印运行中容器的 compose 工作目录，照着填即可。
3. **`PUBLIC_BASE_URL` 必须是浏览器能打开的地址**。默认 `127.0.0.1:3000` 只对服务器本机有效，
   远程用户打开大屏产物会白屏。放在 `.env` 里随包上传最稳。

### 服务器前置条件

- `docker` 可用（守护进程在跑；非 root 用户需在 `docker` 组，或给服务器勾选 sudo 提权）
- `docker compose`（v2 插件）或 `docker-compose`（v1，老服务器常见）—— 工具会自动探测并用能用的那个
- 部署目录已 `mkdir -p`，且当前用户可写

## 技术栈

- **后端**：Spring Boot 3.5 + JPA + MySQL
- **SSH**：JSch（mwiede 维护版，兼容新版 OpenSSH 算法）
- **对象存储**：MinIO SDK 8.5（可选，默认本地文件夹）
- **前端**：原生 HTML/CSS/JS 单页，无构建依赖
- **实时通信**：SSE（Server-Sent Events）

## 项目结构

```
src/main/java/com/deploytool/
├── DeployToolApplication.java       # 启动类
├── crypto/CryptoService.java        # AES-GCM 密码加解密
├── ssh/SshService.java              # SSH 连接/SFTP 上传下载/远程命令
├── minio/MinioService.java          # MinIO 上传/下载/删除
├── deploy/
│   ├── DeployService.java           # 部署编排核心（归档→上传→重启→健康检查→回滚）
│   └── BuildService.java            # Maven 构建执行器
├── entity/                          # JPA 实体
├── repo/                            # JPA 仓库
├── dto/Vos.java                     # 对外 VO
└── web/                             # REST 控制器
```

## 配置说明

`application.yml` 关键配置：

```yaml
server:
  port: 8899                    # 服务端口
  address: 127.0.0.1            # 默认只监听本机（改 0.0.0.0 可局域网访问）

spring:
  datasource:
    url: ${DEPLOY_DB_URL:jdbc:mysql://localhost:3306/deploy_tool?...}
    username: ${DEPLOY_DB_USER:root}
    password: ${DEPLOY_DB_PASSWORD:}
  servlet:
    multipart:
      max-file-size: 500MB      # jar 包上传限制

deploy-tool:
  data-dir: ./data              # AES 密钥 + 临时文件目录
  version-dir: ./data/versions  # 不启用 MinIO 时的版本快照目录，可用 DEPLOY_VERSION_DIR 覆盖
  ssh:
    connect-timeout: 15000      # SSH 连接超时
    command-timeout: 180000     # 远程命令超时
```

## 安全配置

面板默认启用本地登录，数据库密码不再写在配置文件里。用环境变量启动：

```bash
DEPLOY_DB_PASSWORD='你的数据库密码' \
DEPLOY_AUTH_USER=admin \
DEPLOY_AUTH_PASSWORD='你的面板密码' \
java -jar target/deploy-tool-1.0.0.jar
```

- `DEPLOY_AUTH_PASSWORD` 留空时，启动日志会打印一次随机密码；重启后仍留空会再次随机生成。
- 变量名与说明见 [.env.example](.env.example)（该文件只是样例，不会被 Spring Boot 自动读取）。
- 仅开发调试可用 `DEPLOY_AUTH_ENABLED=false` 关闭登录，生产/交付场景请勿关闭。
- 面板默认只监听 `127.0.0.1`。改成 `0.0.0.0` 前请确认已设置强密码。
- 所有写操作（部署、回滚、配置变更、登录）会记录到「操作审计」，只留元数据，不记录密码。
- 旧版本配置里曾出现过明文数据库密码，若该密码仍在使用请尽快轮换。

## 商用与付费边界

**核心功能永久免费**：MIT 许可证，允许商用、修改与二次分发，下载 jar 或 fork 走自己维护都不需要授权、不用付钱。

付费的只有三样**服务**（不卖软件使用权）：

| 服务 | 价格 | 说明 |
|---|---|---|
| 外包部署模板包 | ¥99 一次买断 | systemd 自启、离线 Docker、内网 HTTPS、部署前检查清单、甲方交接模板 |
| 陪跑答疑 | ¥299/次 或 ¥699/季度 | 卡住的环境远程看、问题排查 |
| 定制适配 | ¥3000 起 | 信创 / 国密 / 通知接入 / OEM 白标 |

全部一次性或按次，无订阅、无自动续费、不锁任何功能。详见 [SUPPORT.md](SUPPORT.md)。

只想随缘支持一下也可以去[爱发电](https://afdian.com/a/henry_chen)请作者喝杯咖啡，¥9 起，不解锁任何东西。模板包和答疑也走这个入口，单次赞助对应档位后私信我即可。

## License

[MIT](LICENSE) © 2026 chenhao