package agent.velocity

import agent.provider.*
import agent.tools.Cancelable
import agent.adapter.config.YamlConfig
import agent.proxy.HuHoBotProxy
import agent.proxy.report.ProxyDailyReport
import agent.proxy.web.ProxyWebPanel
import agent.proxy.redis.RedisManager
import agent.velocity.commands.HuHoBotCommand
import agent.velocity.commands.VelocityConsoleSender
import agent.velocity.events.GameChat
import agent.velocity.events.VelocityServerBridge
import com.google.inject.Inject
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.PluginContainer
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.ProxyServer
import org.slf4j.Logger
import java.nio.file.Path
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.collections.map

class HuHoBotVelocity @Inject constructor(
    val server: ProxyServer,
    private val logger: Logger,
    @param:DataDirectory private val dataDirectory: Path,
    private val pluginContainer: PluginContainer
) : HuHoBotProxy {
    private lateinit var config: YamlConfig
    private lateinit var bridge: VelocityServerBridge
    override var redisManager: RedisManager? = null

    @Subscribe
    fun onProxyInitialization(event: ProxyInitializeEvent) {
        StartupBanner.lines(getPluginVersion(), "Velocity", false).forEach(::log_info)
        config = YamlConfig(dataDirectory.resolve("config.yml").toFile(), 25565, ::log_warning)
        config.initialize { javaClass.classLoader.getResourceAsStream("proxy-config.yml") }
        initializeRedis()
        server.commandManager.register(
            server.commandManager.metaBuilder("huhobot").aliases("hb").build(), HuHoBotCommand(this)
        )
        server.eventManager.register(this, GameChat())
        // 跨服桥：注册 huhobot:bridge 通道并监听子服消息。
        server.channelRegistrar.register(VelocityServerBridge.IDENTIFIER)
        bridge = VelocityServerBridge(server)
        server.eventManager.register(this, bridge)
        initializeRuntime()
        ProxyDailyReport.start(this)
        log_info("KajiuliBot Velocity 已加载")
    }

    @Subscribe
    fun onProxyShutdown(event: ProxyShutdownEvent) {
        ProxyDailyReport.stop()
        redisManager?.disconnect()
        redisManager = null
        shutdownRuntime()
    }

    override fun reloadPluginConfig() {
        StartupBanner.lines(getPluginVersion(), "Velocity", true).forEach(::log_info)
        config.reload()
        reconnectRedis()
        reloadRuntimeConfig()
    }

    override fun createCommandExecutor(): HExecution = VelocityConsoleSender(this)

    override fun broadcastMessage(msg: String) {
        server.allPlayers.forEach { HostText.send(it,msg) }
        // QQ→游戏：同时下发到所有子服（原来只发到代理层，子服玩家看不到群里的话）。
        if (this::bridge.isInitialized) runCatching { bridge.broadcastText(msg) }
        redisManager?.broadcast(msg)
    }

    private fun initializeRedis() {
        if (!redisEnabled()) {
            log_info("Redis 未启用，带服务器前缀的命令将无法发送到子服务器")
            return
        }
        val manager = RedisManager(this)
        redisManager = manager
        manager.connect(redisHost(), redisPort(), redisPassword())
    }

    override fun reconnectRedis(): Boolean {
        redisManager?.disconnect()
        redisManager = null
        if (!redisEnabled()) return false

        val manager = RedisManager(this)
        redisManager = manager
        manager.connect(redisHost(), redisPort(), redisPassword())
        return manager.isConnected()
    }

    override fun submit(task: Runnable): Cancelable =
        VelocityCancelable(server.scheduler.buildTask(this, task).schedule())

    override fun submitLater(delay: Long, task: Runnable): Cancelable =
        VelocityCancelable(server.scheduler.buildTask(this, task).delay(delay * 50, TimeUnit.MILLISECONDS).schedule())

    override fun submitTimer(delay: Long, period: Long, task: Runnable): Cancelable = VelocityCancelable(
        server.scheduler.buildTask(this, task).delay(delay * 50, TimeUnit.MILLISECONDS)
            .repeat(period * 50, TimeUnit.MILLISECONDS).schedule()
    )

    override fun getOnlineList(): List<String> = server.allPlayers.map { it.username }.toMutableList()

    override fun getServerOnlineCounts(): Map<String, Int> =
        server.allServers.associate { it.serverInfo.name to it.playersConnected.size }

    override fun sendMessageToPlayer(playerName: String, message: String): Boolean {
        val player = server.getPlayer(playerName).orElse(null) ?: return false
        HostText.send(player, message)
        return true
    }

    override fun getPlayerServerName(playerName: String): String? {
        val player = server.getPlayer(playerName).orElse(null) ?: return null
        val connection = player.currentServer.orElse(null) ?: return null
        return connection.serverInfo.name
    }

    override fun addGroupOpenId(groupOpenId: String): Boolean =
        ProxyWebPanel.addGroupOpenId(this, config, groupOpenId)

    override fun isDailyReportEnabled(): Boolean = config.dailyReportEnabled()

    override fun getDailyReportTime(): String = config.dailyReportTime()
    override fun redisEnabled(): Boolean = config.redisEnabled()
    override fun redisHost(): String = config.redisHost()
    override fun redisPort(): Int = config.redisPort()
    override fun redisPassword(): String? = config.redisPassword()
    override fun redisChannel(): String = config.redisChannel()
    override fun getConfigFile(): File = config.file
    override fun getBotAppId(): String = config.botAppId()
    override fun getBotSecret(): String = config.botSecret()
    override fun getChatFormat(): ChatFormat = config.chatFormat()
    override fun getPlayerEventFormat(): PlayerEventFormat = config.playerEventFormat()
    override fun getMarkdownFiles(): Map<String, String> = config.markdownFiles()
    override fun getMotd(): Motd = config.motd()
    override fun getWhiteList(): WhiteList = config.whiteList()
    override fun getFilterRegexList(): List<String> = config.filterRegexList()
    override fun getAdminMode(): AdminMode = config.adminMode()
    override fun getAdminList(): List<String> = config.adminOpenIds()
    override fun getGroupOpenIdList(): List<String> = config.groupOpenIds()

    /**
     * 主动推送（进服/退服/开服/关服/游戏消息）用的群：
     * config 里的 bot.groups → 注册表里绑定的群 → 最近有消息往来的群。
     * 之前只认 bot.groups，群列表一空，所有推送就静默失败了。
     */
    override fun getPushGroupOpenIds(): List<String> =
        agent.adapter.config.PushGroupResolver.resolve(
            configured = getGroupOpenIdList(),
            mainGroups = { getMainGroups() },
            serverGroups = { getKnownServers().associateWith { getServerGroups(it) } },
            seenGroups = { agent.state.SeenGroups.all() }
        )

    // ── 多租户（2.1.5）──────────────────────────────────────────────────────
    override val serverRegistry by lazy { agent.proxy.store.ServerRegistry(this) }
    override fun configuredServerNames(): List<String> = config.serverNames()
    override fun notifyTenantChange() { redisManager?.publishEvent("tenant-change", "") }
    override fun handleServerEvent(message: String) =
        agent.proxy.store.TenantSupport.handleServerEvent(this, message)
    override fun getKnownServers(): List<String> = serverRegistry.servers()
    override fun getMainGroups(): List<String> = agent.proxy.store.TenantSupport.mainGroups(this)

    // 面板「子服务器」页（2.1.5）
    override fun getServerTenantValues(serverName: String): Map<String, Any?> {
        val (banCommand, kickOnBan) = serverRegistry.banSettings(serverName)
        return mapOf(
            "owner-openids" to getServerOwnerOpenIds(serverName).toList(),
            "admin-openids" to getServerAdminOpenIds(serverName).toList(),
            "groups" to getServerGroups(serverName),
            "display-name" to getServerDisplayName(serverName),
            "aliases" to getServerAliases(serverName),
            "ban-command" to banCommand,
            "kick-on-ban" to kickOnBan
        )
    }

    override fun applyServerTenantValues(serverName: String, values: com.alibaba.fastjson.JSONObject): Boolean {
        var ok = true
        fun list(key: String): List<String>? {
            val arr = values.getJSONArray(key) ?: return null
            return (0 until arr.size).mapNotNull { arr.getString(it)?.trim()?.takeIf(String::isNotEmpty) }
        }
        list("owner-openids")?.let { target ->
            val current = getServerOwnerOpenIds(serverName)
            (target - current).forEach { ok = updateServerMember(serverName, it, owner = true, add = true) && ok }
            (current - target.toSet()).forEach { ok = updateServerMember(serverName, it, owner = true, add = false) && ok }
        }
        list("admin-openids")?.let { target ->
            val current = getServerAdminOpenIds(serverName)
            (target - current).forEach { ok = updateServerMember(serverName, it, owner = false, add = true) && ok }
            (current - target.toSet()).forEach { ok = updateServerMember(serverName, it, owner = false, add = false) && ok }
        }
        list("groups")?.let { ok = setServerGroups(serverName, it) && ok }
        // 显示名 + 命令别名（别名不能带空格，否则没法当前缀用）
        val display = values.getString("display-name")?.trim()
        val aliasList = list("aliases")
        if (display != null || aliasList != null) {
            val aliases = (aliasList ?: getServerAliases(serverName))
                .map { it.replace(" ", "") }
                .filter { it.isNotEmpty() }
            ok = serverRegistry.setDisplay(serverName, display ?: getServerDisplayName(serverName), aliases) && ok
        }
        val banCommand = values.getString("ban-command")?.trim()
        val kick = values.getBoolean("kick-on-ban")
        if (!banCommand.isNullOrBlank()) {
            ok = serverRegistry.setBanSettings(serverName, banCommand, kick ?: true) && ok
        }
        return ok
    }
    override fun getServerGroups(serverName: String?): List<String> =
        agent.proxy.store.TenantSupport.groupsOf(this, serverName)
    override fun getServerOwnerOpenIds(serverName: String): Set<String> =
        agent.proxy.store.TenantSupport.ownersOf(this, serverName)
    override fun getServerAdminOpenIds(serverName: String): Set<String> =
        agent.proxy.store.TenantSupport.adminsOf(this, serverName)
    override fun getAllServerAdminOpenIds(): Set<String> =
        agent.proxy.store.TenantSupport.allServerAdmins(this)
    override fun manageableServers(openId: String): Set<String> =
        if (isGlobalAdmin(openId)) getKnownServers().toSet()
        else getKnownServers().filter { agent.proxy.store.TenantSupport.canManage(this, openId, it) }.toSet()
    override fun updateServerMember(serverName: String, openId: String, owner: Boolean, add: Boolean): Boolean {
        if (!serverRegistry.updateMember(serverName, openId, owner, add)) return false
        // 名单变化 → 同步 MC OP：加了给 op，撤了给 deop
        syncOpFor(serverName, openId, add)
        return true
    }
    override fun setServerGroups(serverName: String, groups: List<String>): Boolean =
        serverRegistry.setGroups(serverName, groups)
    override fun banOnServer(serverName: String, playerName: String): Boolean =
        agent.proxy.store.TenantSupport.banOnServer(this, serverName, playerName)
    override fun kickFromServerGroups(serverName: String, openId: String, reason: String): Boolean =
        agent.proxy.store.TenantSupport.kickFromServerGroups(this, serverName, openId, reason)

    /** 名单身份变化后，对该 OpenID 名下的游戏账号下发 op / deop。 */
    private fun syncOpFor(serverName: String, openId: String, grant: Boolean) {
        if (!config.syncOpEnabled()) return
        val entry = agent.state.CommandRepositories.bindings.getBinding(openId) ?: return
        val action = if (grant) "op" else "deop"
        for (player in entry.playerNames.filter { it.isNotBlank() }) {
            redisManager?.sendCommand(serverName, "$action $player")
        }
    }
    override fun isServerTagEnabled(): Boolean = config.serverTagEnabled()
    override fun shouldSuppressQqBotConsoleOutput(): Boolean = config.suppressQqBotConsoleOutput()
    override fun getFullAmount(): Boolean = config.fullForwardingByDefault()
    override fun getCommandList(): Map<String, Boolean> = config.commandSwitches()
    override fun getAuditBaseUrl(): String? = config.auditBaseUrl()
    override fun getAuditApiKey(): String? = config.auditApiKey()
    override fun getAuditModel(): String? = config.auditModel()
    override fun getCustomCommands(): List<CustomCommandDetail> = config.customCommands()
    override fun getBotName(): String = config.botName()
    override fun getServerName(): String = config.serverName()
    override fun getPlatform(): String = "Velocity"
    override fun getPluginVersion(): String = pluginContainer.description.version.orElse("unknown")

    // 本地面板：2.1.0 之前没有实现这几项，面板字段全空、保存必失败。
    override fun getWebUiConfigValues(): Map<String, Any?> = ProxyWebPanel.values(config)
    override fun applyWebUiConfigChanges(changes: com.alibaba.fastjson.JSONObject): Boolean =
        ProxyWebPanel.apply(this, config, changes)
    override fun getWebUiGroupConfigValues(groupId: String): Map<String, Any?> = ProxyWebPanel.groupValues(config)
    override fun applyWebUiGroupConfigChanges(groupId: String, changes: com.alibaba.fastjson.JSONObject): Boolean =
        ProxyWebPanel.apply(this, config, changes)
    override fun getWebUiPort(): Int = config.webUiPort()
    override fun getWebUiBindAddress(): String = config.webUiBindAddress()

    // 扫码授权：实现已下沉到公共模块，代理端与控制台共用同一个会话。
    override fun getQrAuthState(): agent.web.QrAuthState = agent.web.QrLoginManager.state()
    override fun startQrAuth(): Boolean = agent.web.QrLoginManager.start(this)
    override fun cancelQrAuth(): Boolean = agent.web.QrLoginManager.stop()
    override fun log_info(msg: String) = logger.info(msg)
    override fun log_warning(msg: String) = logger.warn(msg)
    override fun log_error(msg: String) = logger.error(msg)
}

private class VelocityCancelable(private val task: com.velocitypowered.api.scheduler.ScheduledTask) : Cancelable {
    override fun cancel() = task.cancel()
}
