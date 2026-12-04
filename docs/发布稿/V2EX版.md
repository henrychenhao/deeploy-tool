# V2EX 版（标题：自己写了个本地部署小工具，适合没 CI 的外包 / 二开场景）

> 适用平台：V2EX · 节点：Java / DevOps / 分享创造
> V2EX 风格：短句、少营销词、直接说人话，CTA 压到最后一行。

---

做了个小工具，自己用了挺久，发出来给可能用得上的人看看。

解决的事很简单：外包 / 二开项目经常没有 CI，甲方内网装不了 Jenkins，每次发版就是 mvn package → scp → ssh → 替换 jar → 重启 → curl 验证。同时维护十几个环境的话，纯体力活。

工具跑在自己电脑上，浏览器打开，选服务器和服务，点一下完成整条链：构建 → 归档 → 上传 → 重启 → 健康检查 → 失败自动回滚。

几个自己觉得有用的点：

- 上传走 `.uploading` + `mv`，传一半断了不会弄坏旧包。
- 部署前存档当前产物到本地文件夹，页面一键回滚，不用 MinIO。
- 健康检查按状态码判断，可以配成 `200,401` 兼容带鉴权的接口。超时自动回滚并再验证一次。
- jar 和 docker 离线镜像包都能发。镜像走 docker load，不联网不 build。
- 部署前有个只读预检，能从运行中的容器里读出 compose 工作目录，避免目录填错导致"部署成功但服务没变"这种灵异问题。
- 面板带本地登录和操作审计，审计不记请求体，密码不会落日志。

跑起来：

```bash
git clone https://github.com/henrychenhao/deeploy-tool.git
cd deeploy-tool
mvn clean package -DskipTests
DEPLOY_DB_PASSWORD='你的数据库密码' DEPLOY_AUTH_PASSWORD='你的面板密码' java -jar target/deploy-tool-1.0.0.jar
```

然后开 `http://127.0.0.1:8899`，JDK 17+、MySQL 5.7+。

限制也说下：不适合已经有成熟流水线的团队，它就是给"一个人维护一堆环境、没平台可用"的情况用的。默认只监听 127.0.0.1，要改 0.0.0.0 记得先设强密码。

MIT，代码在 https://github.com/henrychenhao/deeploy-tool ，有坑欢迎提 issue。
