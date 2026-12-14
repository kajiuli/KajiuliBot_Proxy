package agent.bungee

import agent.provider.*
import agent.tools.Cancelable
import agent.adapter.config.YamlConfig
import agent.bungee.commands.BungeeConsoleSender
import agent.bungee.commands.HuHoBotCommand
import agent.bungee.events.BungeeServerBridge
import agent.bungee.events.GameChat
import agent.proxy.HuHoBotProxy
import agent.proxy.report.ProxyDailyReport
import agent.proxy.web.ProxyWebPanel
import agent.proxy.redis.RedisManager
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.plugin.Plugin
import java.io.File
import java.util.concurrent.TimeUnit

class HuHoBotBungee : Plugin(), HuHoBotProxy {
    private lateinit var config: YamlConfig
    override var redisManager: RedisManager? = null

    override fun onEnable() {
        StartupBanner.lines(getPluginVersion(), "BungeeCord", false).forEach(::log_info)
        config = YamlConfig(File(dataFolder, "config.yml"), 25565, ::log_warning)
        config.initialize { javaClass.classLoader.getResourceAsStream("proxy-config.yml") }
        initializeRedis()
        proxy.pluginManager.registerCommand(this, HuHoBotCommand(this))
        proxy.pluginManager.registerListener(this, GameChat())
        // 跨服桥：注册通道并监听子服发来的 huhobot:bridge 消息。
        proxy.registerChannel(BungeeServerBridge.CHANNEL)
        proxy.pluginManager.registerListener(this, BungeeServerBridge())
        initializeRuntime()
        ProxyDailyReport.start(this)
        log_info("KajiuliBot BungeeCord 已加载")
    }

    override fun onDisable() {
        ProxyDailyReport.stop()
        redisManager?.disconnect()
        redisManager = null
        shutdownRuntime()
    }

    override fun reloadPluginConfig() {
        StartupBanner.lines(getPluginVersion(), "BungeeCord", true).forEach(::log_info)
        config.reload()
        reconnectRedis()
        reloadRuntimeConfig()
    }

    override fun createCommandExecutor(): HExecution = BungeeConsoleSender(this)

    override fun broadcastMessage(msg: String) {
        proxy.players.forEach { it.sendMessage(TextComponent(msg)) }
        // QQ→游戏：同时下发到所有子服（原来只发给代理层，子服玩家看不到群里的话）。
        runCatching {
            BungeeServerBridge.broadcast(
                com.alibaba.fastjson.JSON.toJSONString(mapOf("type" to "broadcast", "message" to msg))
                    .toByteArray(Charsets.UTF_8)
            )
        }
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

    override fun submit(task: Runnable): Cancelable = BungeeCancelable(proxy.scheduler.runAsync(this, task))
    override fun submitLater(delay: Long, task: Runnable): Cancelable =
        BungeeCancelable(proxy.scheduler.schedule(this, task, delay * 50, TimeUnit.MILLISECONDS))

    override fun submitTimer(delay: Long, period: Long, task: Runnable): Cancelable =
        BungeeCancelable(proxy.scheduler.schedule(this, task, delay * 50, period * 50, TimeUnit.MILLISECONDS))

    override fun getOnlineList(): List<String> = proxy.players.map { it.name }.toMutableList()

    override fun getServerOnlineCounts(): Map<String, Int> =
        proxy.servers.mapValues { it.value.players.size }

    override fun sendMessageToPlayer(playerName: String, message: String): Boolean {
        val player = proxy.getPlayer(playerName) ?: return false
        player.sendMessage(TextComponent(message))
        return true
    }

    override fun getPlayerServerName(playerName: String): String? = proxy.getPlayer(playerName)?.server?.info?.name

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

    /** 主动推送用的群：config → 注册表绑定群 → 最近有消息往来的群（同 Velocity 端）。 */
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
    override fun getPlatform(): String = "BungeeCord"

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
    override fun getPluginVersion(): String = description.version
    override fun log_info(msg: String) = logger.info(msg)
    override fun log_warning(msg: String) = logger.warning(msg)
    override fun log_error(msg: String) = logger.severe(msg)
}

private class BungeeCancelable(private val task: net.md_5.bungee.api.scheduler.ScheduledTask) : Cancelable {
    override fun cancel() = task.cancel()
}
