package agent.web

import com.alibaba.fastjson.JSON
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 拉取机器人自己的 QQ 头像。
 *
 * QQ 的 READY 事件里没有头像字段（只有 id / username / bot / status），所以只能主动问一次：
 * 先用 AppID + Secret 换 `app_access_token`，再 `GET /users/@me` 拿 `avatar`。
 * 全程静默，失败就当没有头像，面板继续用内置图标。
 */
object QqAvatarFetcher {

    private const val TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken"
    private const val ME_URL = "https://api.sgroup.qq.com/users/@me"

    fun fetch(appId: String, secret: String): String? {
        if (appId.isBlank() || secret.isBlank()) return null
        val token = runCatching { accessToken(appId, secret) }.getOrNull() ?: return null
        return runCatching { avatar(token) }.getOrNull()
    }

    private fun accessToken(appId: String, secret: String): String? {
        val body = JSON.toJSONString(mapOf("appId" to appId, "clientSecret" to secret))
        val response = post(TOKEN_URL, body) ?: return null
        val token = JSON.parseObject(response).getString("access_token")
        return token?.takeIf { it.isNotBlank() }
    }

    private fun avatar(token: String): String? {
        val response = get(ME_URL, token) ?: return null
        val json = runCatching { JSON.parseObject(response) }.getOrNull() ?: return null
        val avatar = json.getString("avatar")?.takeIf { it.isNotBlank() } ?: return null
        val url = if (avatar.startsWith("http")) avatar else avatar
        return if (url.startsWith("http://") || url.startsWith("https://")) url else null
    }

    private fun post(url: String, body: String): String? = request(url, "POST", null, body)

    private fun get(url: String, token: String): String? =
        request(url, "GET", mapOf("Authorization" to "QQBot $token"), null)

    private fun request(url: String, method: String, headers: Map<String, String>?, body: String?): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection)
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("Content-Type", "application/json")
            headers?.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream ?: return null
            val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code in 200..299) text else null
        } finally {
            connection.disconnect()
        }
    }
}
