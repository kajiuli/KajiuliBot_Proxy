package agent.adapter.config

import agent.provider.AdminMode
import agent.provider.ChatFormat
import agent.provider.CustomCommandDetail
import agent.provider.Motd
import agent.provider.PlayerEventFormat
import agent.provider.WhiteList
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.io.InputStream

/**
 * Allay、Nukkit 与代理端共享的轻量 YAML 配置读取器。
 *
 * 平台适配器保持同一套配置键；首次启动直接复制带注释的默认配置，重载时只读取文件，
 * 不会为了补全默认值而重写用户文件。缺失的新配置项由强类型 getter 的默认值兜底。
 */
class YamlConfig(
    val file: File,
    private val defaultPort: Int,
    private val logger: (String) -> Unit
) {
    @Volatile
    private var values: Map<String, Any?> = emptyMap()

    fun initialize(defaultConfig: () -> InputStream?) {
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            val input = defaultConfig()
                ?: throw IllegalStateException("找不到默认配置资源 config.yml")
            input.use { source -> file.outputStream().use(source::copyTo) }
        }
        reload()
    }

    @Synchronized
    fun reload() {
        val yaml = Yaml(DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        })
        val loaded = file.inputStream().buffered().use { input -> yaml.load<Any?>(input) }
        values = normalizeMap(loaded as? Map<*, *> ?: emptyMap<Any?, Any?>())
    }

    /** 当前已加载配置的只读快照，供 WebUI 展平后回填表单。 */
    fun snapshot(): Map<String, Any?> = values

    /**
     * 把 WebUI 提交的 dotted path 逐项写回 config.yml 并重载。
     *
     * 写入走 [YamlTextPatch]，只替换被改动的那几行，服主注释与文件结构保持不变；
     * 任何一步失败都会抛异常，调用方保留原文件并提示失败。
     */
    @Synchronized
    fun applyChanges(changes: Map<String, Any?>): Boolean {
        if (changes.isEmpty()) return true
        val raw = file.readText(Charsets.UTF_8)
        val next = YamlTextPatch.patch(raw, changes)
        if (next != raw) {
            val temp = java.io.File.createTempFile("config-", ".tmp", file.absoluteFile.parentFile)
            try {
                temp.writeText(next, Charsets.UTF_8)
                try {
                    java.nio.file.Files.move(
                        temp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(
                        temp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } finally {
                temp.delete()
            }
        }
        reload()
        return true
    }

    fun botAppId(): String = string("bot.app-id")
    fun botSecret(): String = string("bot.secret")
    fun botName(): String = string("bot.name", "HuHoBot")
    fun serverName(): String = string("serverName", botName())

    /** 本地面板端口；与 Spigot 端同名同义，避免同机部署时两个端抢 5678。 */
    fun webUiPort(): Int = integer("webui-port", 5678).let { if (it in 1..65535) it else 5678 }

    /** 本地面板绑定地址；默认仅本机。 */
    fun webUiBindAddress(): String =
        string("webui-bind-address", "127.0.0.1").trim().ifEmpty { "127.0.0.1" }
    fun groupOpenIds(): List<String> = stringList("bot.groups")

    /** 陌生群发来消息时是否自动把群 OpenID 写进 bot.groups。 */
    fun autoAddGroups(): Boolean = boolean("bot.auto-add-groups", false)
    fun suppressQqBotConsoleOutput(): Boolean = boolean("bot.suppress-console-output", true)

    fun redisEnabled(): Boolean = boolean("redis.enabled", false)
    fun redisHost(): String = string("redis.host", "localhost")
    fun redisPort(): Int = integer("redis.port", 6379)
    fun redisPassword(): String? = string("redis.password").takeIf(String::isNotBlank)
    fun redisChannel(): String = string("redis.channel", "HuHoBotChannel")

    /** 每日群报开关；仅代理端实现，配置键与 Spigot 端保持一致。 */
    fun dailyReportEnabled(): Boolean = boolean("daily-report.enabled", false)

    /** 每日群报发送时间（HH:mm）。 */
    fun dailyReportTime(): String = string("daily-report.time", "08:00")

    fun chatFormat(): ChatFormat = ChatFormat(
        fromGame = string("chat-format.from-game", "[游戏] {message}"),
        fromGroup = string("chat-format.from-group", "[QQ] {name}: {message}"),
        postChat = boolean("chat-format.post-chat", true),
        startWith = string("chat-format.start-with")
    )

    /** 跨服聊天是否带 `[服名]` 标签，默认开。 */
    fun serverTagEnabled(): Boolean = boolean("chat-format.server-tag", true)

    fun playerEventFormat(): PlayerEventFormat = PlayerEventFormat(
        joinEnabled = boolean("player-events.join.enabled", true),
        joinFormat = string("player-events.join.format", "[游戏] {name} 加入了服务器"),
        quitEnabled = boolean("player-events.quit.enabled", true),
        quitFormat = string("player-events.quit.format", "[游戏] {name} 离开了服务器")
    )

    fun markdownFiles(): Map<String, String> {
        val configured = (node("markdown") as? Map<*, *>)?.entries
            ?.mapNotNull { (key, value) ->
                val name = key?.toString()?.trim().orEmpty()
                if (name.isEmpty() || value == null) null else name to value.toString()
            }
            ?.toMap()
            .orEmpty()
        return mapOf("queryOnline" to "online.md") + configured
    }

    fun motd(): Motd = Motd(
        serverIP = string("motd.server-ip", "127.0.0.1"),
        serverPort = integer("motd.server-port", defaultPort),
        api = string("motd.api"),
        text = string("motd.text"),
        postImg = boolean("motd.post-img", false),
        useMarkdown = boolean("motd.use-markdown", false)
    )

    fun whiteList(): WhiteList = WhiteList(
        addCommand = string("whitelist.add-command", "whitelist add {name}"),
        delCommand = string("whitelist.del-command", "whitelist remove {name}")
    )

    fun filterRegexList(): List<String> = stringList("filter-regex")
    fun adminMode(): AdminMode = AdminMode.from(string("admin.mode", "both")) ?: AdminMode.BOTH
    fun adminOpenIds(): List<String> = stringList("admin.openids")

    /** 名单身份是否联动 MC OP（默认开）。 */
    fun syncOpEnabled(): Boolean = boolean("admin.sync-op", true)

    /** 配置里已声明的子服名（`servers:` 段的键），仅作首次启动的兜底列表。 */
    fun serverNames(): List<String> {
        val section = node("servers") as? Map<*, *> ?: return emptyList()
        return section.keys.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }.sorted()
    }
    fun fullForwardingByDefault(): Boolean = boolean("features.full-amount", false)

    fun commandSwitches(): Map<String, Boolean> {
        val commands = node("commands") as? Map<*, *> ?: return emptyMap()
        return commands.entries.associate { (key, value) ->
            key.toString() to (value as? Boolean ?: value.toString().toBooleanStrictOrNull() ?: true)
        }
    }

    fun auditBaseUrl(): String? = string("audit.base-url").takeIf(String::isNotBlank)
    fun auditApiKey(): String? = string("audit.api-key").takeIf(String::isNotBlank)
    fun auditModel(): String? = string("audit.model").takeIf(String::isNotBlank)

    fun customCommands(): List<CustomCommandDetail> {
        val entries = node("custom-commands") as? List<*> ?: return emptyList()
        return entries.mapNotNull { raw ->
            val map = raw as? Map<*, *> ?: return@mapNotNull null
            val key = map["key"]?.toString()?.trim().orEmpty()
            val command = map["command"]?.toString()?.trim().orEmpty()
            val permission = map["permission"]?.toString()?.toIntOrNull() ?: 0
            if (key.isBlank() || command.isBlank()) {
                logger("忽略缺少 key 或 command 的自定义命令配置: $map")
                null
            } else {
                CustomCommandDetail(key, command, permission)
            }
        }
    }

    private fun string(path: String, default: String = ""): String = node(path)?.toString() ?: default

    private fun boolean(path: String, default: Boolean): Boolean = when (val value = node(path)) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.toBooleanStrictOrNull() ?: default
        else -> default
    }

    private fun integer(path: String, default: Int): Int = when (val value = node(path)) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: default
        else -> default
    }

    private fun stringList(path: String): List<String> =
        (node(path) as? Iterable<*>)?.mapNotNull { it?.toString() } ?: emptyList()

    private fun node(path: String): Any? {
        var current: Any? = values
        for (part in path.split('.')) {
            current = (current as? Map<*, *>)?.get(part) ?: return null
        }
        return current
    }

    private fun normalizeMap(source: Map<*, *>): Map<String, Any?> = source.entries.associate { (key, value) ->
        key.toString() to when (value) {
            is Map<*, *> -> normalizeMap(value)
            is List<*> -> value.map { item -> if (item is Map<*, *>) normalizeMap(item) else item }
            else -> value
        }
    }
}
