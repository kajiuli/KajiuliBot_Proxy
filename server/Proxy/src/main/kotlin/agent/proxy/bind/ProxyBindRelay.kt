package agent.proxy.bind

import agent.events.commands.BindingCommands
import agent.proxy.HuHoBotProxy
import agent.state.BindResult
import agent.state.PendingBindingStore

/**
 * 子服 `/qqbind` 的代理端校验入口。
 *
 * QQ 机器人跑在代理端，`/绑定` 生成的验证码只写进代理进程的
 * [PendingBindingStore]；玩家在子服输入 `/qqbind 12345` 时命中的是子服那份
 * 空表，于是永远提示「验证码无效或已过期」。2.1.2 起子服在本地查不到码时
 * 把 `玩家名|验证码` 发到 `<channel>_qqbind`，由这里在代理端消费验证码、
 * 写代理端绑定库，并把结果直接私聊给玩家。
 *
 * 白名单通过 Redis 命令桥下发到玩家当前所在子服执行，和代理端 `/执行` 走同一条路。
 */
object ProxyBindRelay {

    fun handle(plugin: HuHoBotProxy, message: String) {
        val parts = message.split("|", limit = 2)
        if (parts.size != 2) {
            plugin.log_warning("收到格式错误的 /qqbind 转发消息: $message")
            return
        }
        val playerName = parts[0].trim()
        val code = parts[1].trim()
        if (playerName.isEmpty() || code.isEmpty()) return

        val pending = PendingBindingStore.consume(code)
        if (pending == null) {
            plugin.sendMessageToPlayer(playerName, "§c验证码无效或已过期，请在 QQ 群中重新使用 /绑定 命令")
            plugin.log_info("子服转发 /qqbind：验证码 $code 无效或已过期（玩家 $playerName）")
            return
        }
        if (!pending.playerName.equals(playerName, ignoreCase = true)) {
            plugin.sendMessageToPlayer(
                playerName,
                "§c此验证码绑定的游戏ID为「${pending.playerName}」，与你当前账号不匹配"
            )
            return
        }

        val result = BindingCommands.completeBind(
            groupId = pending.groupId,
            openId = pending.openId,
            playerName = playerName,
            qqUsername = pending.qqUsername,
            maxBindings = plugin.getMaxBindings()
        )

        when (result) {
            BindResult.SUCCESS -> {
                plugin.sendMessageToPlayer(playerName, "§a已绑定QQ账号：§f${pending.qqUsername}")
                syncWhitelist(plugin, playerName)
                plugin.log_info("子服转发 /qqbind 完成绑定：$playerName（openid=${pending.openId}）")
            }

            BindResult.PLAYER_TAKEN ->
                plugin.sendMessageToPlayer(playerName, "§c游戏ID「$playerName」已被其他账号绑定")

            BindResult.ALREADY_BOUND ->
                plugin.sendMessageToPlayer(playerName, "§e你的 QQ 已经绑定过角色「$playerName」")

            BindResult.LIMIT_REACHED ->
                plugin.sendMessageToPlayer(
                    playerName,
                    "§c你的 QQ 已达到绑定上限（${plugin.getMaxBindings()} 个角色）"
                )

            BindResult.INVALID_NAME ->
                plugin.sendMessageToPlayer(playerName, "§c游戏ID格式不正确")
        }
    }

    /** 在玩家当前所在子服执行 `whitelist add`（代理层没有 Bukkit 命令）。 */
    private fun syncWhitelist(plugin: HuHoBotProxy, playerName: String) {
        val command = plugin.getWhiteList().addCommand
        if (command.isBlank()) return
        val actual = command.replace("{name}", playerName)
        val server = plugin.getPlayerServerName(playerName) ?: "ALL"
        val sent = plugin.redisManager?.sendCommand(server, actual) == true
        if (!sent) {
            plugin.log_warning("绑定成功后下发白名单失败（Redis 未连接）：/$actual → $server")
        } else {
            plugin.log_info("绑定成功后下发白名单：/$actual → $server")
        }
    }
}