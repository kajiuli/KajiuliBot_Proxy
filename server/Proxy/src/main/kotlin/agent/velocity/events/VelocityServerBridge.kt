package agent.velocity.events

import com.alibaba.fastjson.JSON
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.ChannelIdentifier
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import java.nio.charset.StandardCharsets

/**
 * 子服 ↔ 代理的跨服消息桥（Velocity 侧）。
 *
 * 2.1.0 之前只有 Spigot 端 [agent.spigot.manager.ProxyBridge] 在发 `huhobot:bridge`，
 * Velocity 端没有监听者，跨服聊天到代理就断了。这里补上接收、改写与转发：
 *  - 子服发 `chat` → 改写成 `broadcast` 发给其它子服（不回发来源服，避免重复）；
 *  - QQ→游戏广播通过 [broadcast] 直接下发到所有子服。
 */
class VelocityServerBridge(private val server: ProxyServer) {

    @Subscribe
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != IDENTIFIER) return
        val source = event.source as? ServerConnection ?: return
        val sourceName = source.server.serverInfo.name
        val json = try {
            JSON.parseObject(String(event.data, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        } ?: return
        if ("chat" != json.getString("type")) return
        val player = json.getString("player").orEmpty()
        val message = json.getString("message").orEmpty()
        if (message.isEmpty()) return
        val text = if (player.isEmpty()) message else "$player: $message"
        broadcast(JSON.toJSONString(mapOf("type" to "broadcast", "message" to text)).toByteArray(StandardCharsets.UTF_8), sourceName)
    }

    /** 把一条广播发给所有子服；[except] 用于跳过来源服。 */
    fun broadcast(payload: ByteArray, except: String? = null) {
        for (registered in server.allServers) {
            if (except != null && registered.serverInfo.name == except) continue
            runCatching { registered.sendPluginMessage(IDENTIFIER, payload) }
        }
    }

    /** 供外部（例如 QQ→游戏广播）构造一条 broadcast 负载。 */
    fun broadcastText(text: String) {
        if (text.isBlank()) return
        broadcast(JSON.toJSONString(mapOf("type" to "broadcast", "message" to text)).toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        const val CHANNEL = "huhobot:bridge"
        val IDENTIFIER: ChannelIdentifier = MinecraftChannelIdentifier.create("huhobot", "bridge")
    }
}