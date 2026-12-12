package agent.proxy.web

import agent.adapter.config.WebConfigBridge
import agent.adapter.config.YamlConfig
import agent.proxy.HuHoBotProxy
import agent.web.WebUiServer
import com.alibaba.fastjson.JSONObject

/**
 * 代理端（Velocity / BungeeCord）本地面板的配置读写实现。
 *
 * 2.1.0 之前的代理端没有重写 [agent.HuHoBot.getWebUiConfigValues] /
 * [agent.HuHoBot.applyWebUiConfigChanges]，基类默认返回空 Map 和 false，
 * 于是面板字段永远空白、点保存固定报「配置保存失败」。这里补上：
 *  - 读：把 config.yml 展平成 dotted key（与 Spigot 端返回结构一致）；
 *  - 写：逐项写回并保留注释，随后按需重连 Redis、重启面板端口。
 */
internal object ProxyWebPanel {

    /**
     * 只接受代理端真正使用的配置段。面板 schema 与 Spigot 共用，
     * 若不设白名单，保存时会把 Spigot 专属项（如查在线图片）也写进代理配置。
     */
    private val ALLOWED_ROOTS = setOf(
        "bot", "redis", "serverName", "webui-port", "webui-bind-address",
        "chat-format", "player-events", "markdown", "motd", "whitelist",
        "filter-regex", "admin", "features", "commands", "custom-commands",
        "audit", "webpanel", "language", "debug", "proxy-bridge",
        "command-panel", "update-check", "placeholder-api",
        // 2.1.2：这两段在代理端同样有实现（每日群报按子服在线人数汇总，
        // 绑定相关键由代理端绑定命令读写），之前被白名单丢掉，面板开关保存后回弹。
        "daily-report", "binding"
    )

    /**
     * 陌生群自动收录：把群 OpenID 追加进 `bot.groups`。
     *
     * 2.1.1 之前基类的 [agent.HuHoBot.addGroupOpenId] 默认返回 false，只有
     * Spigot 端实现了，QQ 机器人跑在代理端时这个开关等于摆设。
     */
    fun addGroupOpenId(plugin: HuHoBotProxy, config: YamlConfig, groupOpenId: String): Boolean {
        val openId = groupOpenId.trim()
        if (openId.isEmpty()) return false
        if (!config.autoAddGroups()) return false
        val groups = config.groupOpenIds()
        if (openId in groups) return false
        return try {
            config.applyChanges(mapOf("bot.groups" to (groups + openId)))
            plugin.log_info("已自动把群 $openId 添加到 bot.groups")
            true
        } catch (error: Exception) {
            plugin.log_warning("自动添加群 $openId 失败: ${error.message}")
            false
        }
    }

    /** 把子服专属的配置项通过 Redis 广播给所有子服。 */
    private fun forwardToServers(plugin: HuHoBotProxy, changes: Map<String, Any?>) {
        val json = com.alibaba.fastjson.JSON.toJSONString(changes)
        val sent = plugin.redisManager?.publishConfig("ALL|$json") == true
        if (sent) {
            plugin.log_info("WebUI 已把 ${changes.size} 项子服配置下发到 Redis：${changes.keys.joinToString(",")}")
        } else {
            plugin.log_warning(
                "WebUI 收到 ${changes.size} 项子服配置，但 Redis 未连接，无法下发：" +
                    changes.keys.joinToString(",")
            )
        }
    }

    fun values(config: YamlConfig): Map<String, Any?> = WebConfigBridge.flatten(config.snapshot())

    /**
     * 代理端没有「按群独立命令/面板」这套存储，群视图直接展示全局值，
     * 保存也写回全局，避免面板按群打开时又是空白 + 保存失败。
     */
    fun groupValues(config: YamlConfig): Map<String, Any?> =
        values(config) + mapOf("__groupHasOverrides" to false)

    fun apply(plugin: HuHoBotProxy, config: YamlConfig, changes: JSONObject): Boolean {
        // 代理配置里实际存在的顶层键一律放行：白名单只用来挡掉 Spigot 专属段，
        // 不该把本端已有、但没列全的段（如 daily-report）静默丢弃。
        val presentRoots = config.snapshot().keys
        val all = WebConfigBridge.changes(changes)
        val plain = all.filterKeys { path ->
            val root = path.substringBefore('.')
            root in ALLOWED_ROOTS || root in presentRoots
        }
        // 面板 schema 与 Spigot 共用：不属于代理端的键（查在线图片、背包、TTS 等）
        // 不再丢弃，而是下发给子服写进它们自己的 config.yml —— 一份面板同时管两端。
        val forwarded = all.filterKeys { it !in plain.keys }
        if (forwarded.isNotEmpty()) forwardToServers(plugin, forwarded)
        if (plain.isEmpty()) {
            if (forwarded.isEmpty()) {
                plugin.log_warning("WebUI 提交的配置项为空，已忽略")
            }
            return true
        }

        val oldPort = plugin.getWebUiPort()
        val oldBind = plugin.getWebUiBindAddress()
        return try {
            config.applyChanges(plain)
            if (plain.keys.any { it.startsWith("redis.") }) plugin.reconnectRedis()
            if (plain.containsKey("webui-port") || plain.containsKey("webui-bind-address")) {
                if (plugin.getWebUiPort() != oldPort || plugin.getWebUiBindAddress() != oldBind) {
                    // 不在 HTTP 处理线程里 stop/start（可能等待自身响应），交给调度器下一 tick 执行。
                    plugin.submit {
                        WebUiServer.stop()
                        WebUiServer.start()
                    }
                    plugin.log_info("WebUI 端口/绑定地址已修改，面板正在按新配置重启")
                }
            }
            plugin.log_info("WebUI 已保存 ${plain.size} 项配置并重载")
            true
        } catch (error: Exception) {
            plugin.log_warning("WebUI 保存配置失败，原配置保留：${error.message}")
            false
        }
    }
}