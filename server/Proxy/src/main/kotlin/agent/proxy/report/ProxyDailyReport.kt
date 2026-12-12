package agent.proxy.report

import agent.HuHoBot
import agent.QClient
import agent.tools.Cancelable
import java.io.File
import java.time.LocalDate
import java.time.LocalTime

/**
 * 代理端每日群报。
 *
 * 2.1.1 之前 `DailyReportTask` 只存在于 Spigot 模块，代理端面板却照常显示
 * 「每日群报」这一组开关：打开、保存、刷新——又变回关闭（保存时被代理端
 * 白名单丢弃）。这里把功能补在代理端：
 *
 *  - 每分钟采样一次全代理在线总人数，落盘成 `online-history.csv`，只保留 24 小时；
 *  - 到 `daily-report.time` 就把过去 24 小时的峰值/均值、当前在线、分服在线推到所有配置群；
 *  - 一天只发一次，重启后当天不会重复发送（`daily-report-state.properties` 记日期）。
 *
 * 代理端没有 TPS / 内存这类服务端指标，这两行由 Spigot 端负责，代理端只报人数。
 */
object ProxyDailyReport {

    private const val SAMPLE_INTERVAL_MS = 60_000L
    private const val KEEP_MILLIS = 24 * 3600_000L
    private const val DUPLICATE_WINDOW_MINUTES = 2L

    private const val STATE_FILE = "daily-report-state.properties"
    private const val HISTORY_FILE = "online-history.csv"

    @Volatile
    private var task: Cancelable? = null

    private val samples = ArrayList<LongArray>()

    fun start(plugin: HuHoBot) {
        stop()
        loadHistory(plugin)
        task = plugin.submitTimer(SAMPLE_INTERVAL_MS, SAMPLE_INTERVAL_MS) { tick(plugin) }
        if (plugin.isDailyReportEnabled()) {
            plugin.log_info("每日群报已启用（代理端），发送时间 ${plugin.getDailyReportTime()}")
        }
    }

    fun stop() {
        task?.cancel()
        task = null
    }

    private fun tick(plugin: HuHoBot) {
        try {
            sample(plugin)
            if (!plugin.isDailyReportEnabled()) return
            val target = runCatching { LocalTime.parse(plugin.getDailyReportTime().trim()) }.getOrNull()
                ?: return
            val now = LocalTime.now().withSecond(0).withNano(0)
            if (now.isBefore(target) || now.isAfter(target.plusMinutes(DUPLICATE_WINDOW_MINUTES))) return
            val today = LocalDate.now().toString()
            val state = stateFile(plugin) ?: return
            if (state.isFile && state.readText().trim() == today) return
            val text = buildReport(plugin, today) ?: return
            QClient.sendTextToGroups(text, "发送每日群报")
            runCatching {
                state.parentFile?.mkdirs()
                state.writeText(today)
            }
            plugin.log_info("每日群报已发送（代理端）")
        } catch (error: Throwable) {
            plugin.log_warning("每日群报生成失败: ${error.message}")
        }
    }

    /** 采样当前在线人数；顺带把超过 24 小时的点丢掉。 */
    private fun sample(plugin: HuHoBot) {
        val online = runCatching { plugin.getOnlineList().size }.getOrDefault(0)
        val now = System.currentTimeMillis()
        synchronized(samples) {
            samples.add(longArrayOf(now, online.toLong()))
            samples.removeIf { now - it[0] > KEEP_MILLIS }
        }
        appendHistory(plugin, now, online)
    }

    fun buildReport(plugin: HuHoBot, today: String): String? {
        val now = System.currentTimeMillis()
        val recent = synchronized(samples) { samples.filter { now - it[0] <= KEEP_MILLIS } }
        val peak = recent.maxOfOrNull { it[1] }?.toInt() ?: -1
        val avg = if (recent.isEmpty()) 0.0 else recent.map { it[1] }.average()
        val perServer = runCatching { plugin.getServerOnlineCounts() }.getOrDefault(emptyMap())
        val current = runCatching { plugin.getOnlineList().size }.getOrDefault(0)

        return buildString {
            appendLine("**📊 每日群报 · $today**")
            if (peak >= 0) {
                appendLine("过去 24 小时在线峰值：**$peak 人**")
                appendLine("平均在线：%.1f 人".format(avg))
            }
            appendLine("当前在线：$current 人")
            if (perServer.isNotEmpty()) {
                appendLine(
                    "分服在线：" + perServer.entries
                        .sortedByDescending { it.value }
                        .joinToString("、") { "${it.key} ${it.value} 人" }
                )
            }
            append("—— Powered by HuHoBot")
        }.trim()
    }

    private fun stateFile(plugin: HuHoBot): File? =
        plugin.getDataDirectory()?.resolve(STATE_FILE)

    private fun historyFile(plugin: HuHoBot): File? =
        plugin.getDataDirectory()?.resolve(HISTORY_FILE)

    private fun loadHistory(plugin: HuHoBot) {
        val file = historyFile(plugin) ?: return
        if (!file.isFile) return
        val now = System.currentTimeMillis()
        synchronized(samples) {
            samples.clear()
            runCatching {
                file.forEachLine { line ->
                    val parts = line.split(',')
                    if (parts.size != 2) return@forEachLine
                    val time = parts[0].trim().toLongOrNull() ?: return@forEachLine
                    val value = parts[1].trim().toLongOrNull() ?: return@forEachLine
                    if (now - time <= KEEP_MILLIS) samples.add(longArrayOf(time, value))
                }
            }
        }
    }

    /** 追加一行采样，并在文件行数过多时按 24 小时窗口重写一次。 */
    private fun appendHistory(plugin: HuHoBot, time: Long, online: Int) {
        val file = historyFile(plugin) ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText("$time,$online\n")
            if (file.length() > 256 * 1024) {
                val lines = synchronized(samples) { samples.map { "${it[0]},${it[1]}" } }
                file.writeText(lines.joinToString("\n", postfix = "\n"))
            }
        }
    }
}