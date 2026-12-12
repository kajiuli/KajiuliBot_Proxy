package agent.proxy.store

import agent.proxy.HuHoBotProxy
import com.alibaba.fastjson.JSON
import redis.clients.jedis.Jedis

/**
 * 多租户数据：子服、每服的服主/服主管理员/绑定群、主群列表。
 *
 * 全部存在 Redis 里（面板是唯一入口，不写本地 yml）：
 *
 * - `huhobot:servers`        Set  已注册的子服名
 * - `huhobot:server:<服名>`  Hash owner-openids / admin-openids / groups（JSON 数组）/ ban-command / kick-on-ban
 * - `huhobot:groups:main`    Set  主群（全局控制群）
 *
 * 读操作走 3 秒内存缓存，写操作立刻失效缓存并广播 `huhobot:server-change` 通知子服刷新。
 */
class ServerRegistry(private val plugin: HuHoBotProxy) {

    private data class Snapshot(
        val servers: List<String>,
        val owners: Map<String, List<String>>,
        val admins: Map<String, List<String>>,
        val groups: Map<String, List<String>>,
        val mainGroups: List<String>,
        val displays: Map<String, String>,
        val aliases: Map<String, List<String>>,
        val loadedAt: Long
    )

    @Volatile
    private var cache: Snapshot? = null

    private val ttlMillis = 3_000L

    private fun <T> withJedis(block: (Jedis) -> T): T? {
        val jedis = plugin.redisManager?.getJedis() ?: return null
        return try {
            block(jedis)
        } catch (error: Exception) {
            plugin.log_warning("读取 Redis 多租户数据失败: ${error.message}")
            null
        } finally {
            runCatching { jedis.close() }
        }
    }

    private fun snapshot(): Snapshot {
        cache?.let { if (System.currentTimeMillis() - it.loadedAt < ttlMillis) return it }
        val fresh = withJedis { jedis -> load(jedis) } ?: cache ?: Snapshot(
            emptyList(), emptyMap(), emptyMap(), emptyMap(), emptyList(),
            emptyMap(), emptyMap(), System.currentTimeMillis()
        )
        cache = fresh
        return fresh
    }

    private fun load(jedis: Jedis): Snapshot {
        val servers = jedis.smembers("huhobot:servers").sorted()
        val owners = mutableMapOf<String, List<String>>()
        val admins = mutableMapOf<String, List<String>>()
        val groups = mutableMapOf<String, List<String>>()
        val displays = mutableMapOf<String, String>()
        val aliases = mutableMapOf<String, List<String>>()
        for (name in servers) {
            val hash = jedis.hgetAll("huhobot:server:$name")
            owners[name] = decodeList(hash["owner-openids"])
            admins[name] = decodeList(hash["admin-openids"])
            groups[name] = decodeList(hash["groups"])
            hash["display-name"]?.takeIf { it.isNotBlank() }?.let { displays[name] = it }
            aliases[name] = decodeList(hash["aliases"])
        }
        return Snapshot(
            servers = servers,
            owners = owners,
            admins = admins,
            groups = groups,
            mainGroups = jedis.smembers("huhobot:groups:main").sorted(),
            displays = displays,
            aliases = aliases,
            loadedAt = System.currentTimeMillis()
        )
    }

    private fun decodeList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            JSON.parseArray(raw, String::class.java).filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun invalidate() {
        cache = null
    }

    /** 子服列表；Redis 里还没有任何数据时，回退到配置里的 servers 段键名，避免首次启动空白。 */
    fun servers(): List<String> {
        val fromRedis = snapshot().servers
        return fromRedis.ifEmpty { plugin.configuredServerNames() }
    }

    fun mainGroups(): List<String> = snapshot().mainGroups

    /** 面板里显示的名字：没设置就用服名本身（ih 这种 id）。 */
    fun displayName(serverName: String): String {
        val name = serverName.trim()
        if (name.isEmpty()) return name
        return snapshot().displays[name]?.takeIf { it.isNotBlank() } ?: name
    }

    /** 该服的命令别名（命令里 `别名:命令` 用）。id 本身永远可用，别名只是方便。 */
    fun aliasesOf(serverName: String): List<String> =
        snapshot().aliases[serverName.trim()].orEmpty()

    /** 别名 → 服名 id；找不到返回 null。 */
    fun resolveAlias(token: String): String? {
        val key = token.trim()
        if (key.isEmpty()) return null
        val snap = snapshot()
        snap.servers.firstOrNull { it.equals(key, ignoreCase = true) }?.let { return it }
        for ((name, list) in snap.aliases) {
            if (list.any { it.equals(key, ignoreCase = true) }) return name
        }
        return null
    }

    fun setDisplay(serverName: String, display: String, aliases: List<String>): Boolean = mutate { jedis ->
        val key = "huhobot:server:$serverName"
        jedis.sadd("huhobot:servers", serverName)
        if (display.isBlank()) jedis.hdel(key, "display-name")
        else jedis.hset(key, "display-name", display.trim())
        if (aliases.isEmpty()) jedis.hdel(key, "aliases")
        else jedis.hset(key, "aliases", JSON.toJSONString(aliases.distinct()))
    }

    fun groupsOf(serverName: String?): List<String> {
        val name = serverName?.trim().orEmpty()
        if (name.isEmpty()) return emptyList()
        return snapshot().groups[name].orEmpty()
    }

    fun ownersOf(serverName: String): Set<String> = snapshot().owners[serverName].orEmpty().toSet()

    fun adminsOf(serverName: String): Set<String> = snapshot().admins[serverName].orEmpty().toSet()

    fun allAdmins(): Set<String> =
        snapshot().let { snap -> snap.servers.flatMap { snap.owners[it].orEmpty() + snap.admins[it].orEmpty() }.toSet() }

    /** 该 OpenID 是否能管理某服：总主人在 [agent.HuHoBot.isGlobalAdmin] 里单独判断。 */
    fun canManage(openId: String, serverName: String): Boolean {
        if (openId.isBlank()) return false
        val snap = snapshot()
        return openId in snap.owners[serverName].orEmpty() || openId in snap.admins[serverName].orEmpty()
    }

    fun isOwner(openId: String, serverName: String): Boolean =
        openId.isNotBlank() && openId in snapshot().owners[serverName].orEmpty()

    /** 注册/删除子服。 */
    fun upsertServer(serverName: String): Boolean = mutate { jedis ->
        jedis.sadd("huhobot:servers", serverName)
    }

    fun removeServer(serverName: String): Boolean = mutate { jedis ->
        jedis.srem("huhobot:servers", serverName)
        jedis.del("huhobot:server:$serverName")
    }

    fun updateMember(serverName: String, openId: String, owner: Boolean, add: Boolean): Boolean = mutate { jedis ->
        val key = "huhobot:server:$serverName"
        val field = if (owner) "owner-openids" else "admin-openids"
        val current = decodeList(jedis.hget(key, field)).toMutableList()
        if (add) {
            if (openId in current) return@mutate
            current += openId
        } else {
            if (openId !in current) return@mutate
            current -= openId
        }
        jedis.sadd("huhobot:servers", serverName)
        jedis.hset(key, field, JSON.toJSONString(current))
    }

    fun setGroups(serverName: String, groups: List<String>): Boolean = mutate { jedis ->
        jedis.sadd("huhobot:servers", serverName)
        jedis.hset("huhobot:server:$serverName", "groups", JSON.toJSONString(groups.distinct()))
    }

    fun setMainGroups(groups: List<String>): Boolean = mutate { jedis ->
        jedis.del("huhobot:groups:main")
        if (groups.isNotEmpty()) jedis.sadd("huhobot:groups:main", *groups.distinct().toTypedArray())
    }

    /** 子服侧的拉黑命令模板与"拉黑即踢"开关。 */
    fun banSettings(serverName: String): Pair<String, Boolean> {
        val hash = withJedis { jedis -> jedis.hgetAll("huhobot:server:$serverName") } ?: emptyMap()
        val command = hash["ban-command"]?.takeIf { it.isNotBlank() } ?: "ban {player}"
        val kick = hash["kick-on-ban"]?.toBooleanStrictOrNull() ?: true
        return command to kick
    }

    fun setBanSettings(serverName: String, command: String, kickOnBan: Boolean): Boolean = mutate { jedis ->
        jedis.sadd("huhobot:servers", serverName)
        jedis.hset("huhobot:server:$serverName", mapOf(
            "ban-command" to command,
            "kick-on-ban" to kickOnBan.toString()
        ))
    }

    private fun mutate(block: (Jedis) -> Unit): Boolean {
        val jedis = plugin.redisManager?.getJedis() ?: run {
            plugin.log_warning("Redis 未连接，多租户数据修改未生效")
            return false
        }
        return try {
            block(jedis)
            invalidate()
            plugin.notifyTenantChange()
            true
        } catch (error: Exception) {
            plugin.log_warning("写入多租户数据失败: ${error.message}")
            false
        } finally {
            runCatching { jedis.close() }
        }
    }
}