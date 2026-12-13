package agent.bungee.events

import com.alibaba.fastjson.JSON
import net.md_5.bungee.api.ProxyServer
import net.md_5.bungee.api.connection.Server
import net.md_5.bungee.api.event.PluginMessageEvent
import net.md_5.bungee.api.plugin.Listener
import net.md_5.bungee.event.EventHandler
import java.nio.charset.StandardCharsets

/**
 * 子服 ↔ 代理的跨服消息桥（BungeeCord 侧）。
 *
 * 2.1.0 之前只有 Spigot 端 [agent.spigot.manager.ProxyBridge] 在发 `huhobot:bridge`，
 * 代理端没有任何监听者，于是消息发出即丢。这里补上接收与转发：
 *  - 子服发 `chat`，代理改写成 `broadcast` 转发给其它子服（不回发给来源，避免重复）；
 *  - 代理自己的 [agent.bungee.HuHoBotBungee.broadcastMessage] 也走这条通道下发。
 */
class BungeeServerBridge : Listener {

    @EventHandler
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.tag != CHANNEL) return
        if (event.isCancelled) return
        val source = event.sender as? Server ?: return
        handle(event.data, source.info.name)
    }

    private fun handle(data: ByteArray, sourceServer: String) {
        val json = try {
            JSON.parseObject(String(data, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        } ?: return
        if ("chat" != json.getString("type")) return
        val player = json.getString("player").orEmpty()
        val message = json.getString("message").orEmpty()
        if (message.isEmpty()) return
        val text = if (player.isEmpty()) message else "$player: $message"
        // 游戏→QQ 由 GameChat 的 ChatEvent 负责（子服聊天同样经过代理事件），这里重复转发会让同一句话进群两次。
        broadcast(JSON.toJSONString(mapOf("type" to "broadcast", "message" to text)).toByteArray(StandardCharsets.UTF_8), sourceServer)
    }

    companion object {
        const val CHANNEL = "huhobot:bridge"

        /** 把一条广播发给所有子服（[except] 用于跳过来源服）。 */
        fun broadcast(payload: ByteArray, except: String? = null) {
            for (server in ProxyServer.getInstance().servers.values) {
                if (server.name == except) continue
                runCatching { server.sendData(CHANNEL, payload) }
            }
        }
    }
}