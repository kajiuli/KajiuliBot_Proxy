package agent.proxy.commands

import agent.HuHoBot
import agent.proxy.HuHoBotProxy
import agent.state.CommandRepositories
import io.github.kloping.qqbot.api.v2.GroupMessageEvent

/**
 * 代理端的命令路由：决定一条 QQ 命令该落到哪个子服。
 *
 * 玩家同一时刻只可能在一个子服，所以优先按"人"定位，而不是让服主手写服名：
 *
 * 1. 显式前缀 `ih:` / `ALL:` / `velocity:` —— 服主明确指定时优先；
 * 2. 命令里 @ 了已绑定玩家 —— 取这些玩家所在服；
 * 3. 命令文本里直接写了在线玩家名 —— 同样取所在服；
 * 4. 都没有 —— 用发命令人自己的绑定玩家所在服。
 *
 * 命中多个服时直接报错，不猜：`/tp A B` 只有同服才能执行。
 */
object CommandRouter {

    private val LOCAL_ALIASES = setOf("velocity", "bungee", "bungeecord", "proxy")

    fun resolve(plugin: HuHoBotProxy, event: GroupMessageEvent?, command: String): HuHoBot.GameCommandTarget {
        val known = plugin.getKnownServers()
        val raw = command.removePrefix("/")

        // 1. 显式前缀：只在冒号前没有空格、且确实是服名（或别名）时才算前缀，
        //    否则 `give @p minecraft:diamond` 会被误判成服名。
        parseExplicitPrefix(plugin, raw, known)?.let { (name, rest, bad) ->
            if (bad != null) return HuHoBot.GameCommandTarget(raw, null, bad)
            return HuHoBot.GameCommandTarget(rest, name, null)
        }

        // 2/3/4. 按人定位
        val resolved = mutableMapOf<String, String>() // 玩家名 -> 服名
        val unknownMentions = mutableListOf<String>()

        mentionOpenIds(event).forEach { openId ->
            val players = CommandRepositories.bindings.playerNames(openId)
            if (players.isEmpty()) {
                unknownMentions += openId
                return@forEach
            }
            players.forEach { player ->
                val server = plugin.getPlayerServerName(player)
                if (server != null) resolved[player] = server
            }
        }

        val tokens = raw.split(' ', '\t').filter { it.isNotBlank() && !it.startsWith("@") }
        for (token in tokens) {
            val name = token.trim().removePrefix("/")
            if (name.isEmpty() || ':' in name) continue
            if (resolved.containsKey(name)) continue
            val server = plugin.getPlayerServerName(name) ?: continue
            resolved[name] = server
        }

        if (resolved.isEmpty()) {
            // 4. 退回发命令人自己的绑定玩家
            senderPlayerServer(plugin, event)?.let { return HuHoBot.GameCommandTarget(raw, it, null) }
            val hint = if (unknownMentions.isNotEmpty()) {
                "被 @ 的成员还没绑定 MC 账号，"
            } else {
                ""
            }
            return HuHoBot.GameCommandTarget(
                raw, null,
                "${hint}没定位到目标服务器。请让相关玩家在线，或写成 `ih:命令`、`ALL:命令`"
            )
        }

        val servers = resolved.values.distinct()
        if (servers.size > 1) {
            val detail = resolved.entries.joinToString("，") {
                "${it.key} 在 ${plugin.getServerDisplayName(it.value)}"
            }
            return HuHoBot.GameCommandTarget(raw, null, "玩家在不同服务器（$detail），无法执行")
        }
        return HuHoBot.GameCommandTarget(raw, servers.first(), null)
    }

    /**
     * 解析 `服名:命令`；返回 (服名, 剩余命令, 错误)。
     * 不是显式前缀（冒号前有空格、或服名不存在）时返回 null，交给按人定位。
     */
    private fun parseExplicitPrefix(
        plugin: HuHoBotProxy,
        raw: String,
        known: List<String>
    ): Triple<String, String, String?>? {
        val index = raw.indexOf(':')
        if (index <= 0) return null
        val candidate = raw.substring(0, index).trim()
        if (candidate.isEmpty() || candidate.any { it.isWhitespace() }) return null
        val rest = raw.substring(index + 1).trimStart()
        if (rest.isEmpty()) return null

        val server = known.firstOrNull { it.equals(candidate, ignoreCase = true) }
            // 别名（例如服名 ih 设了别名「沉浸」）也能当前缀用
            ?: plugin.resolveServerToken(candidate)
        if (server != null) return Triple(server, rest, null)
        if (candidate.equals("ALL", ignoreCase = true)) return Triple("ALL", rest, null)
        if (candidate.lowercase() in LOCAL_ALIASES) {
            return Triple(candidate.lowercase(), rest, null)
        }
        // 看着像服名但不存在：给明确提示，别让它变成"目标服务器未响应"的超时
        if (candidate.length <= 32 && candidate.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
            val list = known.joinToString("、") { plugin.getServerDisplayName(it) }
                .ifBlank { "（尚未注册任何子服）" }
            return Triple(candidate, rest, "没有叫 $candidate 的子服，现有：$list")
        }
        return null
    }

    private fun mentionOpenIds(event: GroupMessageEvent?): List<String> {
        val metadata = event?.metadata ?: return emptyList()
        val array = runCatching { metadata.getJSONArray("mentions") }.getOrNull() ?: return emptyList()
        val ids = mutableListOf<String>()
        for (i in 0 until array.size) {
            val item = runCatching { array.getJSONObject(i) }.getOrNull() ?: continue
            val bot = runCatching { item.getBooleanValue("bot") }.getOrDefault(false)
            if (bot) continue
            val openId = item.getString("member_openid") ?: item.getString("id") ?: continue
            if (openId.isNotBlank() && openId !in ids) ids += openId
        }
        return ids
    }

    private fun senderPlayerServer(plugin: HuHoBotProxy, event: GroupMessageEvent?): String? {
        val openId = event?.sender?.openid ?: event?.sender?.id ?: return null
        val players = CommandRepositories.bindings.playerNames(openId)
        for (player in players) {
            plugin.getPlayerServerName(player)?.let { return it }
        }
        return null
    }
}
