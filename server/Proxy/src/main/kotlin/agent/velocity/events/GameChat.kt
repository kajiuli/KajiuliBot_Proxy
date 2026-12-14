package agent.velocity.events

import agent.QClient
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PostLoginEvent
import com.velocitypowered.api.event.player.PlayerChatEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent

class GameChat {
    @Subscribe
    fun onPlayerChat(event: PlayerChatEvent) {
        val server = event.player.currentServer.orElse(null)?.serverInfo?.name
        QClient.broadcastGameMessage(event.player.username, event.message, server)
    }

    /**
     * 进服提示不在这里发：PostLogin 时玩家还没连上子服，拿不到服名，
     * 就不知道该发到哪个子服的群。真正的播报在 [onServerConnected]。
     */
    @Subscribe
    fun onPlayerJoin(event: PostLoginEvent) = Unit

    /**
     * 玩家第一次连上子服时播报「XX 加入了服务器」，带上服名 → 只进该子服绑定的群。
     * 代理内部切服（previousServer 非空）不重复播报。
     */
    @Subscribe
    fun onServerConnected(event: ServerPostConnectEvent) {
        if (event.previousServer != null) return
        val server = event.player.currentServer.orElse(null)?.serverInfo?.name
        QClient.broadcastPlayerJoin(event.player.username, server)
    }

    @Subscribe
    fun onPlayerQuit(event: DisconnectEvent) {
        if (event.loginStatus == DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN) {
            val server = event.player.currentServer.orElse(null)?.serverInfo?.name
            QClient.broadcastPlayerQuit(event.player.username, server)
        }
    }
}