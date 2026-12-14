package agent.state

import agent.provider.BotShared
import java.io.File

/**
 * 最近跟机器人说过话的群（OpenID），落盘保存。
 *
 * 代理端 `bot.groups` 与 Redis 注册表都为空时，主动推送（进服提示、开服通知等）
 * 就找不到任何群、只能静默失败。这里记录群里实际来过消息的 OpenID 作为最后兜底，
 * 让「机器人明明在群里回话，却推不出提示」这种状态自愈。
 */
object SeenGroups {

    private const val FILE_NAME = "seen-groups.dat"

    /** 只记最近这么多个群，够用且不会无限增长。 */
    private const val MAX_ENTRIES = 32

    private val openIds = LinkedHashSet<String>()

    private fun dataFile(): File? = runCatching {
        BotShared.getPlugin().getDataDirectory()?.resolve(FILE_NAME)
    }.getOrNull()

    @Synchronized
    fun load() {
        val file = dataFile() ?: return
        if (!file.isFile) return
        runCatching {
            file.readLines(Charsets.UTF_8).forEach { line ->
                val id = line.trim()
                if (id.isNotEmpty() && id.length <= 128) openIds.add(id)
            }
        }
    }

    @Synchronized
    fun remember(openId: String) {
        val id = openId.trim()
        if (id.isEmpty() || id.length > 128) return
        // 已在最前面就不重写文件，避免每条群消息都刷盘。
        if (openIds.contains(id)) return
        openIds.add(id)
        while (openIds.size > MAX_ENTRIES) {
            val first = openIds.firstOrNull() ?: break
            openIds.remove(first)
        }
        save()
    }

    @Synchronized
    fun all(): List<String> = openIds.toList()

    private fun save() {
        val file = dataFile() ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(openIds.joinToString("\n"), Charsets.UTF_8)
        }
    }
}