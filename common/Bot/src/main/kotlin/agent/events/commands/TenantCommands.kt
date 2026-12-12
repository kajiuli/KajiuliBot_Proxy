package agent.events.commands

import agent.HuHoBot
import io.github.kloping.qqbot.api.v2.GroupMessageEvent

/**
 * 多租户管理命令：服主 / 服主管理员 / 按服拉黑。
 *
 * 身份分层：
 * - 总主人（`admin.openids`）：所有服，都能改
 * - 服主（`servers.<服>.owner-openids`）：只能管自己那个服，能加/撤该服服主管理员
 * - 服主管理员（`servers.<服>.admin-openids`）：能查状态、能按服拉黑，不能改名单
 *
 * 总主人名单本身只允许在面板里改，这里不提供命令入口。
 */
class TenantCommands : CommandSupport() {

    @Commands(command = "服主", describe = "添加/查看某服服主", onlyAdmin = true)
    fun addOwner(plugin: HuHoBot, event: GroupMessageEvent, params: String) {
        if (!requireAdmin(plugin, event)) return
        val args = params.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (args.isEmpty()) {
            sendHelp(event)
            return
        }
        val server = args[0]
        if (plugin.getKnownServers().none { it == server }) {
            reply(plugin, event, "未知子服：$server。现有：${plugin.getKnownServers().joinToString("、").ifEmpty { "无" }}")
            return
        }
        val target = targetOpenId(plugin, event, args.drop(1))
        if (target.isNullOrBlank()) {
            reply(plugin, event, "用法：/服主 $server @某人")
            return
        }
        val me = userId(event)
        if (!plugin.isGlobalAdmin(me)) {
            reply(plugin, event, "只有总主人可以指定服主")
            return
        }
        reply(
            plugin, event,
            if (plugin.updateServerMember(server, target, owner = true, add = true)) "已把 $target 设为 $server 的服主"
            else "设置失败，请检查 Redis 连接"
        )
    }

    @Commands(command = "撤服主", describe = "撤销某服服主", onlyAdmin = true)
    fun removeOwner(plugin: HuHoBot, event: GroupMessageEvent, params: String) {
        if (!requireAdmin(plugin, event)) return
        val args = params.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (args.isEmpty()) {
            reply(plugin, event, "用法：/撤服主 <服名> @某人")
            return
        }
        val server = args[0]
        val target = targetOpenId(plugin, event, args.drop(1)) ?: return reply(plugin, event, "用法：/撤服主 $server @某人")
        if (!plugin.isGlobalAdmin(userId(event))) {
            reply(plugin, event, "只有总主人可以撤销服主")
            return
        }
        reply(
            plugin, event,
            if (plugin.updateServerMember(server, target, owner = true, add = false)) "已撤销 $target 在 $server 的服主"
            else "操作失败，请检查 Redis 连接"
        )
    }

    @Commands(command = "服管", describe = "添加某服服主管理员", onlyAdmin = true)
    fun addServerAdmin(plugin: HuHoBot, event: GroupMessageEvent, params: String) {
        if (!requireAdmin(plugin, event)) return
        val args = params.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (args.isEmpty()) {
            reply(plugin, event, "用法：/服管 <服名> @某人")
            return
        }
        val server = args[0]
        val target = targetOpenId(plugin, event, args.drop(1)) ?: return reply(plugin, event, "用法：/服管 $server @某人")
        val me = userId(event)
        if (!plugin.isGlobalAdmin(me) && !plugin.getServerOwnerOpenIds(server).contains(me)) {
            reply(plugin, event, "只有总主人或该服服主可以设置服主管理员")
            return
        }
        reply(
            plugin, event,
            if (plugin.updateServerMember(server, target, owner = false, add = true)) "已把 $target 设为 $server 的服主管理员"
            else "设置失败，请检查 Redis 连接"
        )
    }

    @Commands(command = "撤服管", describe = "撤销某服服主管理员", onlyAdmin = true)
    fun removeServerAdmin(plugin: HuHoBot, event: GroupMessageEvent, params: String) {
        if (!requireAdmin(plugin, event)) return
        val args = params.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (args.isEmpty()) {
            reply(plugin, event, "用法：/撤服管 <服名> @某人")
            return
        }
        val server = args[0]
        val target = targetOpenId(plugin, event, args.drop(1)) ?: return reply(plugin, event, "用法：/撤服管 $server @某人")
        val me = userId(event)
        if (!plugin.isGlobalAdmin(me) && !plugin.getServerOwnerOpenIds(server).contains(me)) {
            reply(plugin, event, "只有总主人或该服服主可以撤销服主管理员")
            return
        }
        reply(
            plugin, event,
            if (plugin.updateServerMember(server, target, owner = false, add = false)) "已撤销 $target 在 $server 的服主管理员"
            else "操作失败，请检查 Redis 连接"
        )
    }

    @Commands(command = "拉黑", describe = "按服拉黑玩家", onlyAdmin = true)
    fun banPlayer(plugin: HuHoBot, event: GroupMessageEvent, params: String) {
        if (!requireAdmin(plugin, event)) return
        val args = params.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (args.size < 2) {
            reply(plugin, event, "用法：/拉黑 <服名> <玩家名>")
            return
        }
        val server = args[0]
        val player = args[1]
        val me = userId(event)
        val allowed = plugin.isGlobalAdmin(me) ||
            plugin.getServerOwnerOpenIds(server).contains(me) ||
            plugin.getServerAdminOpenIds(server).contains(me)
        if (!allowed) {
            reply(plugin, event, "你没有 $server 的管理权限")
            return
        }
        reply(
            plugin, event,
            if (plugin.banOnServer(server, player)) "已向 $server 下发拉黑：$player"
            else "拉黑失败：$server 不在线或 Redis 未连接"
        )
    }

    @Commands(command = "查看服", describe = "查看某服绑定的信息", onlyAdmin = true)
    fun inspectServer(plugin: HuHoBot, event: GroupMessageEvent, params: String) {
        if (!requireAdmin(plugin, event)) return
        val server = params.trim()
        if (server.isEmpty()) {
            reply(plugin, event, "现有子服：" + plugin.getKnownServers().joinToString("、").ifEmpty { "无" })
            return
        }
        val groups = plugin.getServerGroups(server)
        reply(
            plugin, event,
            "服务器：$server\n" +
                "服主：${plugin.getServerOwnerOpenIds(server).size} 人\n" +
                "服主管理员：${plugin.getServerAdminOpenIds(server).size} 人\n" +
                "绑定群：${groups.size} 个" + if (groups.isEmpty()) "（未绑定，游戏消息不会转发到任何群）" else ""
        )
    }

    private fun sendHelp(event: GroupMessageEvent) {
        sendMessage(
            event,
            """
            多租户命令：
            /服主 <服名> @某人        指定服主（总主人）
            /撤服主 <服名> @某人      撤销服主（总主人）
            /服管 <服名> @某人        指定服主管理员（总主人或该服服主）
            /撤服管 <服名> @某人      撤销服主管理员
            /拉黑 <服名> <玩家名>     在指定服拉黑
            /查看服 [服名]            查看服与绑定群
            """.trimIndent()
        )
    }

    /** 取 @ 的成员 openid；没有 @ 就用第一段纯文本（支持直接填 openid）。 */
    private fun targetOpenId(plugin: HuHoBot, event: GroupMessageEvent, rest: List<String>): String? {
        val mentioned = runCatching {
            val list = event.metadata?.getJSONArray("mentions") ?: return@runCatching null
            (0 until list.size).mapNotNull { i ->
                val m = list.getJSONObject(i) ?: return@mapNotNull null
                if (m.getBoolean("is_you") == true) null else m.getString("member_openid")
            }.firstOrNull { !it.isNullOrBlank() }
        }.getOrNull()
        return mentioned?.takeIf(String::isNotBlank) ?: rest.firstOrNull()?.takeIf { it.isNotBlank() }
    }
}