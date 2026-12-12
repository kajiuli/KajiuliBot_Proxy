package agent.web

import agent.provider.BotShared
import java.io.File

/**
 * 机器人自身头像地址。
 *
 * QQ 官方机器人的头像只在网关 READY 事件的 `user.avatar` 里下发一次，之后没有查询接口，
 * 所以连接成功时抓下来缓存到 `data/bot-avatar.txt`，面板重启后继续用。
 *
 * 取不到时 [current] 返回 null，前端继续用内置图标。
 */
object BotAvatar {

    private const val FILE_NAME = "bot-avatar.txt"

    @Volatile
    private var url: String? = null

    fun current(): String? = url

    fun loadFromDisk() {
        runCatching {
            val file = cacheFile() ?: return
            if (!file.isFile) return
            val text = file.readText(Charsets.UTF_8).trim()
            if (isHttpUrl(text)) url = text
        }
    }

    /** 只接受 http/https 地址，避免把异常字符串写进缓存。 */
    fun update(raw: String?) {
        val clean = raw?.trim()?.takeIf(::isHttpUrl) ?: return
        if (clean == url) return
        url = clean
        runCatching {
            val file = cacheFile() ?: return
            file.parentFile?.mkdirs()
            file.writeText(clean, Charsets.UTF_8)
        }
    }

    private fun isHttpUrl(text: String): Boolean =
        text.startsWith("http://") || text.startsWith("https://")

    private fun cacheFile(): File? =
        BotShared.getPluginOrNull()?.getDataDirectory()?.resolve(FILE_NAME)
}