package agent.proxy.store

import agent.state.CommandRepositories
import agent.ai.GroupManagementApi
import agent.proxy.HuHoBotProxy
import agent.QClient

/**
 * 代理端的租户操作：按服发命令、按服踢人、拉黑联动。
 *
 * Velocity 与 Bungee 两个入口都委托到这里，避免两份逻辑走偏。
 */
object TenantSupport {

    /**
     * 一条消息该发到哪些群。
     *
     * 玩家本来就在一个服里，不该因为"这个服没绑群"就什么都收不到，所以：
     * 该服显式声明了群 → 只发这些群（分服隔离的人用）；没声明 → 发给所有已知群
     * （配置里的 bot.groups + 主群 + 其它服声明的群），消息带 `[服名]` 标签区分来源。
     */
    fun groupsOf(plugin: HuHoBotProxy, serverName: String?): List<String> {
        val name = serverName?.trim().orEmpty()
        if (name.isEmpty()) return plugin.getGroupOpenIdList()
        val explicit = plugin.serverRegistry.groupsOf(name)
        if (explicit.isNotEmpty()) return explicit
        return allGroups(plugin)
    }

    /**
     * 所有会收消息的群：bot.groups + 主群 + 各服显式绑定的群。
     *
     * 注意这里是「原始集合」，不能再调 plugin.getPushGroupOpenIds()：
     * 那条路是 groupsOf → allGroups → PushGroupResolver → getServerGroups → groupsOf，
     * 一旦在中间再接回推送列表就成环，上线只要有玩家连服就 StackOverflowError。
     */
    fun allGroups(plugin: HuHoBotProxy): List<String> {
        val groups = LinkedHashSet<String>()
        groups += plugin.getGroupOpenIdList()
        groups += plugin.serverRegistry.mainGroups()
        plugin.serverRegistry.servers().forEach { groups += plugin.serverRegistry.groupsOf(it) }
        return groups.filter { it.isNotBlank() }
    }

    fun mainGroups(plugin: HuHoBotProxy): List<String> = plugin.serverRegistry.mainGroups()

    fun ownersOf(plugin: HuHoBotProxy, serverName: String): Set<String> =
        plugin.serverRegistry.ownersOf(serverName)

    fun adminsOf(plugin: HuHoBotProxy, serverName: String): Set<String> =
        plugin.serverRegistry.adminsOf(serverName)

    fun allServerAdmins(plugin: HuHoBotProxy): Set<String> = plugin.serverRegistry.allAdmins()

    /**
     * 该 OpenID 能否管理某服：总主人无条件；否则必须是该服服主或服主管理员。
     */
    fun canManage(plugin: HuHoBotProxy, openId: String, serverName: String): Boolean =
        plugin.isGlobalAdmin(openId) || plugin.serverRegistry.canManage(openId, serverName)

    /**
     * 在某服控制台执行拉黑。
     *
     * 命令模板从 Redis 读（默认 `ban {player}`），经 Redis 命令频道发给对应子服执行。
     */
    fun banOnServer(plugin: HuHoBotProxy, serverName: String, playerName: String): Boolean {
        val name = serverName.trim()
        val player = playerName.trim()
        if (name.isEmpty() || player.isEmpty()) return false
        if (plugin.serverRegistry.servers().none { it == name }) {
            plugin.log_warning("拉黑失败：未知子服 $name")
            return false
        }
        val (template, _) = plugin.serverRegistry.banSettings(name)
        val command = template.replace("{player}", player)
        return plugin.redisManager?.sendCommand(name, command) ?: false
    }

    /**
     * 把某个 OpenID 从某服绑定的群里移除。
     *
     * 只动该服自己的群，主群和其它服不受影响；未绑定该群时直接跳过。
     */
    fun kickFromServerGroups(plugin: HuHoBotProxy, serverName: String, openId: String, reason: String): Boolean {
        val starter = QClient.getStarter() ?: return false
        // 只踢该服自己声明的群：没声明就说明这个服和群没有专属关系，
        // 全踢会把主群和其它服的人一起踢掉。
        val groups = plugin.serverRegistry.groupsOf(serverName)
        if (groups.isEmpty()) {
            plugin.log_info("子服 $serverName 没有专属群，跳过踢群（$reason）")
            return false
        }
        var kicked = false
        for (group in groups) {
            val error = GroupManagementApi.removeMember(starter, group, openId, rejectAddRequest = false)
            if (error == null) {
                kicked = true
                plugin.log_info("已把 $openId 从群 $group 移出（$reason）")
            } else {
                plugin.log_warning("从群 $group 移除 $openId 失败: $error")
            }
        }
        return kicked
    }

    /**
     * 处理子服上报的事件，当前支持：
     *
     * - `ban|<服名>|<玩家名>`：该玩家在子服被拉黑 → 查绑定 → 踢出该服绑定的群
     * - `notify|<服名>|<文本>`：子服的开机/关服/重启/崩溃通知 → 由代理端 QQ 发到群里
     *   （子服模式下子服自己不登录 QQ，不转给代理就永远发不出去）
     */
    fun handleServerEvent(plugin: HuHoBotProxy, message: String) {
        val parts = message.split('|', limit = 3)
        if (parts.size < 2) return
        val type = parts[0].trim()
        // 注册只有服名，没有负载：`register|<服名>`
        if (type == "register") {
            val name = parts[1].trim()
            if (name.isEmpty()) return
            if (plugin.serverRegistry.upsertServer(name)) {
                plugin.log_info("子服 $name 已注册，可在面板「子服务器」里给它绑定专属群")
            }
            return
        }
        if (parts.size < 3) return
        val serverName = parts[1].trim()
        val payload = parts[2]
        if (serverName.isEmpty() || payload.isEmpty()) return
        when (type) {
            "ban" -> {
                val playerName = payload.trim()
                if (playerName.isEmpty()) return
                val entry = CommandRepositories.bindings.findByPlayerName(playerName)
                if (entry == null) {
                    plugin.log_info("玩家 $playerName 在 $serverName 被拉黑，但未绑定 QQ，跳过踢群")
                    return
                }
                kickFromServerGroups(plugin, serverName, entry.key, "玩家 $playerName 在 $serverName 被拉黑")
            }

            "notify" -> {
                val text = payload.replace("\\n", "\n").trim()
                if (text.isEmpty()) return
                val groups = groupsOf(plugin, serverName)
                if (groups.isEmpty()) {
                    plugin.log_info("子服 $serverName 上报服务器状态，但没有可发送的群，已跳过")
                    return
                }
                var sent = 0
                groups.forEach { group ->
                    if (runCatching { QClient.sendMarkdownToGroup(group, text) }.getOrNull() != null) sent++
                }
                if (sent == 0) plugin.log_warning("服务器状态通知发送失败（子服 $serverName）：$text")
            }
        }
    }
}