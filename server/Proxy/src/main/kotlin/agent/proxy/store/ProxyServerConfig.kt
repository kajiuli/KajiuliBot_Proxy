package agent.proxy.store

import agent.proxy.HuHoBotProxy
import com.alibaba.fastjson.JSON
import com.alibaba.fastjson.JSONObject

/**
 * 面板「按子服编辑配置」的存储。
 *
 * 每个子服在 Redis `huhobot:server:<服名>` 的 `config` 字段里存一份覆盖项
 * （dotted path → 值 的 JSON）。面板读的是这份覆盖项，保存时：
 *
 * 1. 合并进 Redis（不覆盖没传的键）；
 * 2. 通过 `<服名>|<json>` 下发到配置频道，子服收到后只写它 config.yml 里存在的键。
 *
 * 所以面板里空着的字段 = 不覆盖，仍然由子服自己的 config.yml 决定。
 */
object ProxyServerConfig {

    private const val FIELD = "config"

    fun read(plugin: HuHoBotProxy, serverName: String): Map<String, Any?> {
        val name = serverName.trim()
        if (name.isEmpty()) return emptyMap()
        val jedis = plugin.redisManager?.getJedis() ?: return emptyMap()
        return try {
            val raw = jedis.hget("huhobot:server:$name", FIELD)
            if (raw.isNullOrBlank()) emptyMap()
            else JSON.parseObject(raw)?.let { obj -> obj.keys.associateWith { obj[it] } } ?: emptyMap()
        } catch (error: Exception) {
            plugin.log_warning("读取子服 $name 的面板配置失败: ${error.message}")
            emptyMap()
        } finally {
            runCatching { jedis.close() }
        }
    }

    fun write(plugin: HuHoBotProxy, serverName: String, changes: JSONObject): Boolean {
        val name = serverName.trim()
        if (name.isEmpty()) return false
        val jedis = plugin.redisManager?.getJedis() ?: run {
            plugin.log_warning("Redis 未连接，子服配置未保存")
            return false
        }
        val merged = try {
            val current = jedis.hget("huhobot:server:$name", FIELD)
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { JSON.parseObject(it) }.getOrNull() }
                ?: JSONObject()
            for (key in changes.keys) current[key] = changes[key]
            jedis.sadd("huhobot:servers", name)
            jedis.hset("huhobot:server:$name", FIELD, current.toJSONString())
            current
        } catch (error: Exception) {
            plugin.log_warning("写入子服 $name 的面板配置失败: ${error.message}")
            return false
        } finally {
            runCatching { jedis.close() }
        }
        plugin.notifyTenantChange()
        // 只把这次改动的键下发给该子服，避免把整份覆盖项重复灌一遍
        val payload = JSONObject()
        for (key in changes.keys) payload[key] = merged[key]
        val sent = plugin.redisManager?.publishConfig("$name|${payload.toJSONString()}") == true
        if (!sent) plugin.log_warning("子服 $name 的配置已存进 Redis，但下发失败（子服可能没连上 Redis）")
        return true
    }

    fun clear(plugin: HuHoBotProxy, serverName: String): Boolean {
        val name = serverName.trim()
        if (name.isEmpty()) return false
        val jedis = plugin.redisManager?.getJedis() ?: return false
        return try {
            jedis.hdel("huhobot:server:$name", FIELD)
            true
        } catch (error: Exception) {
            plugin.log_warning("清空子服 $name 的面板配置失败: ${error.message}")
            false
        } finally {
            runCatching { jedis.close() }
        }
    }
}