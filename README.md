# KajiuliBot_Proxy

KajiuliBot 的 **代理端**仓库（v0.1.7）—— 一个机器人实例管多个子服。

装在一台代理（Velocity / BungeeCord）上，负责登录 QQ、收群消息、把指令路由到目标子服、维护多服配置与 WebUI 面板。
子服侧在 [KajiuliBot-Bukkit-Server](https://github.com/kajiuli/KajiuliBot-Bukkit-Server) 等系列仓库。

## 覆盖平台

| 平台 | 状态 | 产物 |
| --- | --- | --- |
| Velocity 3.x（含 Travertine） | ✅ 已适配 | `KajiuliBot-Proxy-0.1.7.jar` |
| BungeeCord（含 Lightfall / Waterfall） | ✅ 已适配 | 同一个 jar |

一个 jar 两端通用：`velocity-plugin.json` 与 `bungee.yml` 同时打在里面，各自的入口类互不加载。

## 构建

JDK 17 跑 Gradle，JDK 8 做模块 toolchain。

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew :server-Proxy:shadowJar \
  -Dorg.gradle.java.installations.paths=/path/to/jdk-17,/path/to/jdk-8
```

产物：`server/Proxy/build/libs/KajiuliBot-Proxy-0.1.7.jar`

## 安装

1. jar 放进代理的 `plugins/`。
2. 启动后打开 WebUI（默认 `http://127.0.0.1:15678`），填 QQ 机器人 `appid` / `secret`，扫码授权。
3. 「子服务器」里逐个添加子服（服名、显示名、命令别名），「绑定群」里勾选允许工作的 QQ 群。
4. 子服装对应系列的服务端 jar，填同一套 Redis，重启。

## 配置存放

只走 Redis：

| Key | 内容 |
| --- | --- |
| `huhobot:config` | 全局配置 |
| `huhobot:servers` | 服务器列表（含 `display-name`、`aliases`） |
| `huhobot:server:<服名>` | 单服覆盖配置 |
| `huhobot:groups:main` | 群与服的绑定 |

面板里每个子服单独一页，改动只提交差异项、按服下发；服名支持显示名与命令别名（例如服 ID `ih`，可再加别名 `imm`）。

## 指令路由

- 群消息默认全服广播（带 `[服名]` 标签）；写了 `th:` / `ih:` 这类前缀（支持别名）就只投给对应服。
- `/执行命令 <命令>`：`@` 按绑定关系换成真实玩家名；执行结果由子服回传真实日志（成功 / 失败 + 原因）。
- 发命令的人与目标玩家不在同一子服时直接拒绝，并说明双方各在哪个服。

## 更新检查

`https://github.com/kajiuli/KajiuliBot_Proxy/releases`

## 许可

AGPL-3.0，见 `LICENSE`。
