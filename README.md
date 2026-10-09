---
AIGC:
  ContentProducer: '001191110102MAD55U9H0F10002'
  ContentPropagator: '001191110102MAD55U9H0F10002'
  Label: '1'
  ProduceID: 'b25bf564-c2a7-4bfb-bc70-4ab5fd924509'
  PropagateID: 'b25bf564-c2a7-4bfb-bc70-4ab5fd924509'
  ReservedCode1: '663b29d0-ae90-4cb2-9bed-991427391379'
  ReservedCode2: '663b29d0-ae90-4cb2-9bed-991427391379'
---

# Deploy Desk · Jar 部署工作台

本地运行的 Spring Boot 部署小工具，专为 Java 开发者设计：改完代码 → 浏览器点一下 → jar 自动构建、上传、重启、健康检查、失败自动回滚，全程终端风格实时日志。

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
| **一键部署** | 自动构建 / 上传 jar / 自动扫描 target 产物，三种来源灵活切换 |
| **SSH + SFTP** | 原子替换（`.uploading` → `mv`），中断不损坏旧包；支持 `sudo -i` 提权重启 |
| **版本管理** | 每次部署自动归档到 MinIO（或本地），保留最近 N 个版本，一键回滚 |
| **健康检查** | 部署后轮询 HTTP 状态码确认服务就绪，支持自定义接受状态码（如 `200,401`） |
| **自动回滚** | 健康检查超时 → 自动推回上一个版本并重启验证，无需人工干预 |
| **构建集成** | 配置 Maven + JDK 路径后，点击一次完成 `mvn clean install` → 部署，产物新鲜度校验 |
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
2. **配置管理 → MinIO 版本库**：填 Endpoint / AccessKey / SecretKey / Bucket（可选，不配则版本快照存本地）
3. **配置管理 → 新增服务器**：Host / 端口 / 用户名 / SSH 密码；需要 sudo 的勾选并填 sudo 密码
4. **配置管理 → 新增服务**：部署目录 / jar 名 / 启动命令 / 本地项目路径 / 构建命令 / 健康检查地址

### 首次部署

1. 一键部署页 → 选服务器 → 选服务
2. jar 来源选「构建并部署」
3. 点「开始部署」→ 看终端日志实时滚动

## 部署流水线

```
构建（可选）
  mvn clean install -DskipTests ...        ← 实时输出 [build] 前缀
  产物新鲜度校验                             ← 只认本次构建的 jar
    ↓
归档旧版本
  SFTP 下载服务器当前 jar → MinIO 归档
    ↓
上传替换
  SFTP 上传到 .uploading 临时文件
  mv -f 原子替换（中断不损坏旧包）
    ↓
重启
  cd 目录 && sh start.sh
  或 echo 密码 | sudo -S -p '' -i bash -c 'cd 目录 && sh start.sh'
    ↓
健康检查
  curl HTTP 状态码轮询（每 5s，最长 300s）
  命中接受状态码（200/401/...）→ ✓ 就绪
    ↓ 通过                  ↓ 超时
登记新版本 → 部署成功      自动回滚旧版本 → 再验证
  归档到 MinIO             标记为 ROLLED_BACK
  清理超出保留数的旧版本
```

## 技术栈

- **后端**：Spring Boot 3.5 + JPA + MySQL
- **SSH**：JSch（mwiede 维护版，兼容新版 OpenSSH 算法）
- **对象存储**：MinIO SDK 8.5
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
    url: jdbc:mysql://localhost:3306/deploy_tool?createDatabaseIfNotExist=true
    username: root
    password: 你的密码
  servlet:
    multipart:
      max-file-size: 500MB      # jar 包上传限制

deploy-tool:
  data-dir: ./data              # AES 密钥 + 临时文件目录
  ssh:
    connect-timeout: 15000      # SSH 连接超时
    command-timeout: 180000     # 远程命令超时
```

## License

MIT