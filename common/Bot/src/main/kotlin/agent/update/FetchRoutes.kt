package agent.update

import java.net.URI

/** 固定 GitHub 加速路由：主站始终排首位，不把任意第三方 URL 转发给代理。 */
object FetchRoutes {
    fun candidates(address:String):List<String> {
        val uri=runCatching { URI(address) }.getOrNull()?:return listOf(address)
        if(uri.scheme!="https"||uri.userInfo!=null)return listOf(address)
        return when(uri.host){
            "raw.githubusercontent.com" -> {
                val parts=uri.path.trim('/').split('/')
                if(parts.size<4)return listOf(address)
                val cdn="https://cdn.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts.drop(3).joinToString("/")}"
                listOf(address,cdn,"https://gh-proxy.org/$address","https://ghfast.top/$address")
            }
            "github.com","api.github.com" -> listOf(address,"https://gh-proxy.org/$address","https://ghfast.top/$address")
            else -> listOf(address)
        }.distinct()
    }

    fun releaseAsset(address:String):Boolean = runCatching {
        val u=URI(address)
        val path=u.path
        // 0.1.7 起仓库按平台拆分（KajiuliBot-Bukkit-Server / -Nukkit-Server / … / KajiuliBot_Proxy），
        // 这些都算本插件自己的发行；其它仓库 / fork 的地址一律不认。
        val owned=path.startsWith("/kajiuli/KajiuliBot-") || path.startsWith("/kajiuli/KajiuliBot_")
        u.scheme=="https" && u.userInfo==null && u.host=="github.com" &&
            owned && path.contains("/releases/download/") && !path.contains("..")
    }.getOrDefault(false)
}
