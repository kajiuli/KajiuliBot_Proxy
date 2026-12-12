package agent.adapter.config

import com.alibaba.fastjson.JSONArray
import com.alibaba.fastjson.JSONObject

/**
 * WebUI（本地面板）与平台配置之间的格式转换。
 *
 * 面板的 schema 用 dotted path（如 `bot.app-id`）标识每个字段，
 * 平台侧则是一棵嵌套 Map。这里负责两件事：
 *  - 读：把嵌套配置展平成 dotted key 的 Map（列表整体作为一个值，保持数组形态）；
 *  - 写：把面板提交的 JSON 值还原成普通 Java 结构，交给 [YamlTextPatch] 写回。
 */
object WebConfigBridge {

    /** 展开成 `a.b.c` 形式的键值表；Map 递归展开，List 原样保留（元素递归还原）。 */
    fun flatten(source: Map<*, *>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        fun walk(prefix: String, map: Map<*, *>) {
            for ((rawKey, rawValue) in map) {
                val key = rawKey?.toString() ?: continue
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                when (rawValue) {
                    is Map<*, *> -> walk(path, rawValue)
                    is Iterable<*> -> out[path] = rawValue.map { toPlain(it) }
                    else -> out[path] = rawValue
                }
            }
        }
        walk("", source)
        return out
    }

    /** fastjson 的 JSONObject / JSONArray 还原成 LinkedHashMap / ArrayList。 */
    fun toPlain(value: Any?): Any? = when (value) {
        null -> null
        is JSONObject -> LinkedHashMap<String, Any?>().also { map -> value.forEach { (k, v) -> map[k] = toPlain(v) } }
        is JSONArray -> value.map { toPlain(it) }
        is Map<*, *> -> LinkedHashMap<String, Any?>().also { map ->
            for ((k, v) in value) {
                val key = k?.toString() ?: continue
                map[key] = toPlain(v)
            }
        }
        is Iterable<*> -> value.map { toPlain(it) }
        else -> value
    }

    /** 面板提交的 changes 整体转换；键保持 dotted path 不变。 */
    fun changes(source: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        source.forEach { (key, value) -> out[key] = toPlain(value) }
        return out
    }
}