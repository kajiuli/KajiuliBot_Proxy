package agent.proxy

import agent.HuHoBot
import agent.proxy.redis.RedisManager

/** Proxy 平台共享的 Redis 能力。 */
interface HuHoBotProxy : HuHoBot {
    var redisManager: RedisManager?

    /** 多租户数据（子服、每服名单与群），存 Redis。 */
    val serverRegistry: agent.proxy.store.ServerRegistry

    /** 配置文件 `servers:` 段里的服名，Redis 为空时兜底。 */
    fun configuredServerNames(): List<String>

    /** 多租户数据变更后广播通知。 */
    fun notifyTenantChange()

    /** 处理子服通过 `_event` 频道上报的事件（`type|data`）。 */
    fun handleServerEvent(message: String) = Unit

    fun redisEnabled(): Boolean
    fun redisHost(): String
    fun redisPort(): Int
    fun redisPassword(): String?
    fun redisChannel(): String

    /** 按当前配置销毁旧连接并重新初始化 Redis。 */
    fun reconnectRedis(): Boolean

    /** 按服读面板覆盖项（Redis 里只存被改过的键）。 */
    override fun getServerConfigValues(serverName: String): Map<String, Any?> =
        agent.proxy.store.ProxyServerConfig.read(this, serverName)

    /** 按服保存面板覆盖项，并立刻下发给该子服。 */
    override fun applyServerConfigChanges(serverName: String, changes: com.alibaba.fastjson.JSONObject): Boolean =
        agent.proxy.store.ProxyServerConfig.write(this, serverName, changes)

    /** 清空该服的覆盖项。 */
    override fun resetServerConfig(serverName: String): Boolean =
        agent.proxy.store.ProxyServerConfig.clear(this, serverName)

    /** 面板/消息里显示的服名（没设置就是 id）。 */
    override fun getServerDisplayName(serverName: String): String = serverRegistry.displayName(serverName)

    /** 命令里可用的别名。 */
    override fun getServerAliases(serverName: String): List<String> = serverRegistry.aliasesOf(serverName)

    /** 服名 id 或别名 → 服名 id。 */
    override fun resolveServerToken(token: String): String? = serverRegistry.resolveAlias(token)

    /**
     * 命令路由：@某人 → 命令里的在线玩家名 → 发命令人的绑定玩家，定位到具体子服。
     *
     * 定位不到或多人在不同服时返回错误文本，调用方直接回话，不再丢给代理控制台。
     */
    override fun resolveGameCommand(
        event: io.github.kloping.qqbot.api.v2.GroupMessageEvent?,
        command: String
    ): HuHoBot.GameCommandTarget = agent.proxy.commands.CommandRouter.resolve(this, event, command)
}
