package agent

import agent.ai.AgentConfig
import agent.ai.AgentContextConfig
import agent.ai.AgentThinkVisibility
import agent.addon.InstalledAddonStore
import agent.events.commands.CustomCommandRegistry
import agent.events.commands.SensitiveAuditResult
import agent.events.commands.SensitiveFilter
import agent.provider.*
import agent.state.CommandRepositories
import agent.update.UpdateChecker
import agent.web.QrAuthState
import agent.web.WebUiServer
import com.alibaba.fastjson.JSONObject
import io.github.kloping.qqbot.api.v2.GroupMessageEvent
import io.github.kloping.qqbot.entities.ex.Keyboard
import io.github.kloping.qqbot.utils.LoggerImpl
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

/**
 * 所有服务器端实现共享的 HuHoBot 基类接口。
 *
 * 平台端只需实现日志、配置、调度、广播和 [createCommandExecutor] 等原语；
 * 配置状态、自定义命令解析及敏感词审核由这里统一提供。
 */
interface HuHoBot : LoggerProvider, ConfigProvider, CommandProvider, SchedulerProvider, MessageProvider {

    /** QQ 开放平台 AppID；留空时公共运行时不会启动 QQ 客户端。 */
    fun getBotAppId(): String

    /** QQ 开放平台 Secret；留空时公共运行时不会启动 QQ 客户端。 */
    fun getBotSecret(): String

    /** 创建当前服务端平台的原生命令执行器。 */
    fun createCommandExecutor(): HExecution

    /** 重读当前适配器配置，并刷新公共运行时配置。 */
    fun reloadPluginConfig()

    /** 查询指定群内 OpenID 已认证的 QQ 号；未认证时返回 null。 */
    fun getAuthenticatedQq(groupOpenId: String, openId: String): String? = null

    /** 群 OpenID 不在配置中时自动收录（Spigot 侧写回 config.yml）；返回是否新增成功。 */
    fun addGroupOpenId(groupOpenId: String): Boolean = false

    // ── 多租户：服务器 / 群 / 主人 ─────────────────────────────────────────

    /** 已知子服名列表（代理端从 Redis 读；单服端为空）。 */
    fun getKnownServers(): List<String> = emptyList()

    /** 主群列表：全局控制群，收全局消息；游戏消息不进这里。 */
    fun getMainGroups(): List<String> = getGroupOpenIdList()

    /**
     * 某个子服绑定的群。
     *
     * 单服部署没有子服概念，全部群都算本服；代理端则严格按 `servers.<服>.groups` 返回，
     * 没绑定就是空列表——游戏消息一律不发，不会回落到主群。
     */
    fun getServerGroups(serverName: String?): List<String> {
        val name = serverName?.trim().orEmpty()
        return if (name.isEmpty()) getGroupOpenIdList() else emptyList()
    }

    /** 是否在跨服聊天前加 `[服名]` 标签。代理端按配置返回，单服端不需要。 */
    fun isServerTagEnabled(): Boolean = false

    /**
     * 把一条 QQ 侧发来的游戏命令解析成"发到哪个子服"。
     *
     * 单服端原样返回；代理端按 @某人 → 命令里的在线玩家名 → 发命令人的绑定玩家
     * 三级定位，定位不到或多人在不同服时返回 [GameCommandTarget.error] 让调用方直接回话。
     */
    open fun resolveGameCommand(event: io.github.kloping.qqbot.api.v2.GroupMessageEvent?, command: String): GameCommandTarget =
        GameCommandTarget(command, null, null)

    /** 命令路由结果：[serverName] 为空表示当前进程执行，[error] 非空表示不该执行。 */
    data class GameCommandTarget(
        val command: String,
        val serverName: String?,
        val error: String?
    )

    /** 某服的服主 OpenID。 */
    fun getServerOwnerOpenIds(serverName: String): Set<String> = emptySet()

    /** 某服的服主管理员 OpenID。 */
    fun getServerAdminOpenIds(serverName: String): Set<String> = emptySet()

    /** 所有子服的服主 + 服主管理员。 */
    fun getAllServerAdminOpenIds(): Set<String> =
        getKnownServers().flatMap { getServerOwnerOpenIds(it) + getServerAdminOpenIds(it) }.toSet()

    /** 总主人判定：只认 `admin.openids`。 */
    fun isGlobalAdmin(openId: String): Boolean = openId.isNotBlank() && openId in getAdminList()

    /** 某个 OpenID 能管理哪些服；总主人返回全部，其它按名单。 */
    fun manageableServers(openId: String): Set<String> =
        if (isGlobalAdmin(openId)) getKnownServers().toSet() else emptySet()

    /** 新增/移除某服名单；`owner=true` 改服主，否则改服主管理员。代理端实现。 */
    fun updateServerMember(serverName: String, openId: String, owner: Boolean, add: Boolean): Boolean = false

    /** 设置某服绑定的群。代理端实现。 */
    fun setServerGroups(serverName: String, groups: List<String>): Boolean = false

    /** 在某服执行拉黑（代理端转发给对应子服）。 */
    fun banOnServer(serverName: String, playerName: String): Boolean = false

    /** 把某个 OpenID 从某服绑定的群里踢出去。 */
    fun kickFromServerGroups(serverName: String, openId: String, reason: String): Boolean = false

    /** 面板「子服务器」页的数据：服主/服主管理员/绑定群/拉黑模板。 */
    fun getServerTenantValues(serverName: String): Map<String, Any?> = emptyMap()

    /** 面板保存「子服务器」页；只有存储成功的键才会生效。 */
    fun applyServerTenantValues(serverName: String, values: com.alibaba.fastjson.JSONObject): Boolean = false

    /**
     * 面板按服编辑配置：读取某个子服的面板覆盖项（只返回被改过的键）。
     *
     * 代理端把每服的覆盖项存在 Redis 里，保存后下发给对应子服写入它自己的 config.yml；
     * 没覆盖的键由子服自己的 config.yml 决定。
     */
    fun getServerConfigValues(serverName: String): Map<String, Any?> = emptyMap()

    /** 面板按服编辑配置：保存覆盖项并下发。 */
    fun applyServerConfigChanges(serverName: String, changes: com.alibaba.fastjson.JSONObject): Boolean = false

    /** 清空某个子服的面板覆盖项，让它回到自己 config.yml 的取值。 */
    fun resetServerConfig(serverName: String): Boolean = false

    /** 面板和消息里显示的服名；没设置时就是服名本身（ih 这类 id）。代理端实现。 */
    fun getServerDisplayName(serverName: String): String = serverName

    /** 该服在命令里可用的别名（例如 `沉浸:命令`）。代理端实现。 */
    fun getServerAliases(serverName: String): List<String> = emptyList()

    /** 把命令里的服名/别名换成真正的服名 id；认不出来返回 null。代理端实现。 */
    fun resolveServerToken(token: String): String? = null

    /**
     * 是否在本服进程内启动 WebUI 面板。
     *
     * 单服独立部署返回 true；子服挂在代理端后面时返回 false——配置面板统一由代理端提供。
     */
    fun shouldStartLocalWebUi(): Boolean = true

    /**
     * 把下载到的附属插件写入服务端插件目录。
     *
     * 只写文件不做热加载，需要重启服务器才会生效。
     *
     * @return 是否写入成功
     */
    fun installAddon(fileName: String, bytes: ByteArray): Boolean = false

    /**
     * 删除已下载的附属插件文件。
     *
     * @return 是否删除成功
     */
    fun removeAddon(fileName: String): Boolean = false

    /** 向配置中的所有 QQ 群发送普通文本。 */
    override fun sendText(text: String) {
        QClient.sendTextToGroups(text, "发送文本")
    }

    /** 向配置中的所有 QQ 群发送自定义 Markdown。 */
    override fun sendMarkdown(markdownContent: String, keyboard: Keyboard?) {
        QClient.sendMarkdown(markdownContent, keyboard)
    }

    /** 向指定 QQ 群发送自定义 Markdown。 */
    override fun sendMarkdownToGroup(
        groupOpenId: String,
        markdownContent: String,
        keyboard: Keyboard?
    ): String? = QClient.sendMarkdownToGroup(groupOpenId, markdownContent, keyboard)

    /** 回复触发消息所在的 QQ 群，发送普通文本。 */
    override fun replyText(event: GroupMessageEvent, text: String): Boolean =
        QClient.replyText(event, text)

    /** 回复触发消息所在的 QQ 群，发送自定义 Markdown。 */
    override fun replyMarkdown(
        event: GroupMessageEvent,
        markdownContent: String,
        keyboard: Keyboard?
    ): Boolean = QClient.replyMarkdown(event, markdownContent, keyboard)

    /** 回复带按钮的帮助消息：不自动撤回，保证按钮长期可点。 */
    fun replyMarkdownPersistent(
        event: GroupMessageEvent,
        markdownContent: String,
        keyboard: Keyboard
    ): Boolean = QClient.replyMarkdownPersistent(event, markdownContent, keyboard)

    /** 回复触发消息所在的 QQ 群，同时发送文本和网络图片。 */
    override fun replyWithImg(
        event: GroupMessageEvent,
        text: String,
        imgUrl: String
    ): Boolean = QClient.replyWithImg(event, text, imgUrl)

    /**
     * QQ SDK 的按日日志文件格式。
     * 默认放到当前客户端配置目录的 logs 下，仍允许平台覆盖或返回 null 禁用文件日志。
     */
    fun getQqBotLogFilePattern(): String? =
        getDataDirectory()?.resolve("logs/Bot-%s.log")?.path

    /**
     * 平台启动时调用：注册平台实例、初始化公共状态并异步启动 QQ 客户端。
     */
    fun initializeRuntime() {
        BotShared.setInstance(this)
        val logger = this
        LoggerImpl.setLogSink(object : LoggerImpl.LogSink {
            override fun log(message: String, level: Int) {
                // SDK 的连接日志会带机器人昵称/AppID，公开日志中一律不落。
                if (message.contains("connected!") || message.contains("Bot(")) return
                when (level) {
                    LoggerImpl.LogSink.ERROR_LEVEL -> logger.log_error("QQ SDK: ${LogSafety.clean(message)}")
                    LoggerImpl.LogSink.DEBUG_LEVEL -> logger.log_debug("QQ SDK: ${LogSafety.clean(message)}")
                    // Normal SDK traffic, including message bodies, stays in data/logs/Bot-*.log;
                    // it is intentionally not copied into the Minecraft server console/log.
                    else -> Unit
                }
            }
        })
        agent.state.DataLayout.migrate(getConfigFile()?.parentFile) { log_info(it) }
        agent.messages.Messages.initialize(getLanguage())
        CommandRepositories.initialize(getDataDirectory()) { log_info(it) }
        InstalledAddonStore.load()
        reloadRuntimeConfig()
        // 通用在线列表图片兜底：任何平台都能直接发图，不再依赖外部图床接口。
        // Spigot/Paper 启动后会用自己带皮肤头像的渲染器覆盖这里。
        agent.onlinelist.OnlineListBridge.handler = agent.onlinelist.SimpleOnlineListHandler
        // WebUI 先启动：未配置机器人凭据时也要能打开管理页面完成扫码授权。
        // 子服模式（redis-bridge 已启用）不启动，统一走代理端面板。
        agent.web.BotAvatar.loadFromDisk()
        if (shouldStartLocalWebUi()) {
            WebUiServer.start()
        } else {
            log_info("子服模式：WebUI 由代理端面板统一托管，本服不单独启动配置面板")
        }
        launchQqClient()
        UpdateChecker.checkOnStartup(this)
    }

    /** 平台停止时调用，释放 SDK 日志桥接和公共运行时资源。 */
    fun shutdownRuntime() {
        try {
            UpdateChecker.shutdown()
            agent.ai.AgentManager.cancelAllSessions()
            cancelQrAuth()
            QClient.shutdown()
        } finally {
            WebUiServer.stop()
            LoggerImpl.clearLogSink()
        }
    }

    /** 配置重载后调用，使公共自定义命令表立即更新。 */
    fun reloadRuntimeConfig() {
        initializeMarkdownTemplates()
        CustomCommandRegistry.replace(getCustomCommands())
        QClient.syncGroupPanels()
    }

    /** 创建 Markdown 目录，并补充不存在的内置模板；不会覆盖用户已经编辑的文件。 */
    fun initializeMarkdownTemplates() {
        val configDirectory = getDataDirectory()?.absoluteFile
        if (configDirectory == null) {
            log_warning("无法确定插件配置目录，未初始化 Markdown 模板")
            return
        }

        val markdownDirectory = configDirectory.resolve("Markdown")
        if (!markdownDirectory.isDirectory && !markdownDirectory.mkdirs()) {
            log_warning("无法创建 Markdown 目录: ${markdownDirectory.path}")
            return
        }

        DEFAULT_MARKDOWN_TEMPLATES.forEach { (fileName, resourcePath) ->
            val target = markdownDirectory.resolve(fileName)
            if (target.exists()) return@forEach

            val resource = HuHoBot::class.java.classLoader.getResourceAsStream(resourcePath)
            if (resource == null) {
                log_warning("找不到内置 Markdown 模板资源: $resourcePath")
                return@forEach
            }

            try {
                resource.use { Files.copy(it, target.toPath()) }
                log_info("已初始化 Markdown 模板: ${target.path}")
            } catch (_: FileAlreadyExistsException) {
                // 另一个初始化流程已经创建了文件，保留现有内容。
            } catch (error: Exception) {
                log_warning("初始化 Markdown 模板 ${target.path} 失败: ${error.message}")
            }
        }
    }

    /** 使用当前平台的命令执行器执行原生命令。 */
    override fun dispatchCommand(command: String): CompletableFuture<HExecution> =
        createCommandExecutor().execute(command.removePrefix("/"))

    /** 组装 AI Agent 配置；未启用或缺少接口地址/密钥时返回 null。 */
    fun getAgentConfig(): AgentConfig? {
        val baseUrl = getAgentBaseUrl()
        val apiKey = getAgentApiKey()
        if (baseUrl.isNullOrBlank() || apiKey.isNullOrBlank()) return null
        return AgentConfig(
            enabled = getAgentEnabled(),
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = getAgentModel()?.takeIf(String::isNotBlank) ?: "gpt-4o-mini",
            commandMode = getAgentCommandMode(),
            think = getAgentThink(),
            thinkLevel = getAgentThinkLevel(),
            thinkParam = getAgentThinkParam(),
            thinkVisibility = AgentThinkVisibility.from(getAgentThinkVisibility()) ?: AgentThinkVisibility.LOG,
            thinkGuide = getAgentThinkGuide(),
            thinkGuidePrompt = getAgentThinkGuidePrompt(),
            context = AgentContextConfig(
                compressTarget = getAgentCompressTarget(),
                compressKeep = getAgentCompressKeep(),
                compressPrompt = getAgentCompressPrompt(),
                truncateDrop = getAgentTruncateDrop()
            ),
            maxTokens = getAgentMaxTokens().takeIf { it > 0 },
            timeoutSeconds = getAgentTimeoutSeconds().coerceIn(30, 600),
            maxSteps = getAgentMaxSteps().coerceIn(1, 100),
            maxWaitSeconds = getAgentMaxWaitSeconds().coerceIn(1, 86_400),
            systemPrompt = getAgentSystemPrompt(),
            allowedTools = getAgentTools(),
            searchProvider = getAgentSearchProvider(),
            searchApiUrl = getAgentSearchApiUrl(),
            searchApiKey = getAgentSearchApiKey(),
            searchFetchPages = getSearchFetchPages(),
            searchJsCode = getSearchJsCode(),
            extraHeaders = getAgentExtraHeaders()
        )
    }

    // ---------------------------------------------------------------- WebUI 配置桥接

    /**
     * WebUI 读取当前配置（嵌套 Map，键与 config.yml 的层级一致）。
     * 由各平台实现；未实现时返回空 Map。
     */
    fun getWebUiConfigValues(): Map<String, Any?> = emptyMap()

    /** WebUI 读取指定群的可覆盖配置（与全局结构一致，返回生效值）。未实现时返回空 Map。 */
    fun getWebUiGroupConfigValues(groupId: String): Map<String, Any?> = emptyMap()

    /**
     * WebUI 保存配置：应用扁平 dotted-path 变更并持久化 + 重载。
     * 由各平台实现；未实现时返回 false。
     */
    fun applyWebUiConfigChanges(changes: JSONObject): Boolean = false

    /** WebUI 保存指定群的覆盖配置。未实现时返回 false。 */
    fun applyWebUiGroupConfigChanges(groupId: String, changes: JSONObject): Boolean = false

    /** 删除指定群的覆盖配置，恢复使用全局设置。 */
    fun resetWebUiGroupConfig(groupId: String): Boolean = false

    // ---------------------------------------------------------------- WebUI 扫码授权

    /**
     * WebUI 扫码授权：读取当前授权任务状态快照。
     * 由各平台实现；未实现时返回 [QrAuthState.UNSUPPORTED]。
     */
    fun getQrAuthState(): QrAuthState = QrAuthState.UNSUPPORTED

    /**
     * WebUI 扫码授权：开启一次授权任务；已有进行中的任务时复用同一个任务
     * （控制台与网页共用）。由各平台实现；未实现时返回 false。
     */
    fun startQrAuth(): Boolean = false

    /** WebUI 扫码授权：取消进行中的授权任务。由各平台实现。 */
    fun cancelQrAuth(): Boolean = false

    /** 异步启动 QQ 客户端，避免阻塞各服务端平台的主线程。 */
    fun launchQqClient() {
        val appId = getBotAppId()
        val secret = getBotSecret()
        if (appId.isBlank() || secret.isBlank()) {
            log_warning("未配置 bot.app-id 或 bot.secret，QQ 机器人未启动")
            return
        }

        submitAsync {
            try {
                QClient.launchClient(appId, secret, getQqBotLogFilePattern())
            } catch (error: Exception) {
                log_error("QQ 机器人启动失败: ${error.message}")
            }
        }
    }

    /**
     * 统一命令入口。
     *
     * 普通服务器命令直接交给平台；`huhobot run/adminrun` 会先解析
     * `custom-commands`，完成权限和占位符替换后再交给平台执行。
     */
    fun sendCommand(command: String): CompletableFuture<HExecution> {
        val resolved = CustomCommandRegistry.resolve(command)
        if (resolved.error != null) {
            return CompletableFuture.completedFuture(TextExecution(resolved.error, this))
        }
        return dispatchCommand(applyPlaceholders(null, resolved.command!!))
    }

    /** 统一执行正则过滤、本地敏感词首检和可选 AI 二审。 */
    fun audit(text: String): SensitiveAuditResult = SensitiveFilter.inspect(
        value = filterText(text),
        allowNone = isModerationAllowNone(),
        baseUrl = getAuditBaseUrl(),
        apiKey = getAuditApiKey(),
        model = getAuditModel(),
        words = getSensitiveWords(),
        aiReview = isModerationAiReviewEnabled()
    )

    fun auditText(text: String): String = audit(text).sanitized

    /** WebUI 服务端口；默认 5678。 */
    fun getWebUiPort(): Int = 5678

    /** WebUI 绑定地址；默认 127.0.0.1，需要局域网访问时显式改为 0.0.0.0。 */
    fun getWebUiBindAddress(): String = "127.0.0.1"

    override fun getSearchFetchPages(): Boolean = false
    override fun getSearchJsCode(): String = ""

    fun getOnlineList(): List<String>

    /** 各子服在线人数（服务器名 → 人数）；单服端返回空 Map。 */
    fun getServerOnlineCounts(): Map<String, Int> = emptyMap()

    /** 给指定在线玩家发一条私聊消息；不支持或玩家不在线时返回 false。 */
    fun sendMessageToPlayer(playerName: String, message: String): Boolean = false

    /** 指定在线玩家当前所在子服名；离线或未知返回 null。 */
    fun getPlayerServerName(playerName: String): String? = null

    /** 获取指定在线玩家的背包内容（文本格式）；玩家离线返回 null。 */
    fun getPlayerInventory(playerName: String): String? = null

    /** 「我的绑定」个人卡片图；未启用或无绑定返回 null。 */
    fun getBindingCardImage(qqUserId: String): ByteArray? = null

    /** 获取指定在线玩家的背包 PNG 图片字节数组；玩家离线或渲染失败返回 null。 */
    fun getPlayerInventoryImage(playerName: String): ByteArray? = null

    /** 获取指定在线玩家的末影箱 PNG 图片字节数组；玩家离线或渲染失败返回 null。 */
    fun getPlayerEnderChestImage(playerName: String): ByteArray? = null

    /** Render one original inventory slot (0-40) or ender slot (0-26). */
    fun getPlayerInventoryItemImage(playerName: String, slot: Int, enderChest: Boolean = false, innerSlot: Int = -1): ByteArray? = null
    fun getPlayerInventoryItemInfo(playerName: String, slot: Int, enderChest: Boolean = false, innerSlot: Int = -1): String? = null
}

private val DEFAULT_MARKDOWN_TEMPLATES = mapOf(
    "online.md" to "Markdown/online.md",
    "motd.md" to "Markdown/motd.md"
)

private class TextExecution(
    private val text: String,
    private val bot: HuHoBot
) : HExecution {
    override fun getRawString(): String = text
    override fun execute(command: String): CompletableFuture<HExecution> = bot.sendCommand(command)
}
