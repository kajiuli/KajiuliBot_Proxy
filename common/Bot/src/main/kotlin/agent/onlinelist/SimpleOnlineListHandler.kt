package agent.onlinelist

import agent.provider.BotShared
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

/**
 * 通用在线列表图片渲染器。
 *
 * 给做不到"读玩家皮肤/血量"的平台（代理端、Nukkit、Allay、Fabric…）兜底：
 * 只画名字列表，但仍然是真图片（直接以图片消息发出），不再依赖外部图床接口。
 *
 * Spigot/Paper 有自己更完整的渲染器（头像、皮肤、分组），会在启动后覆盖这里的 handler。
 */
object SimpleOnlineListHandler : OnlineListHandler {

    private const val PAGE_SIZE = 24
    private const val WIDTH = 720
    private const val PADDING = 28
    private const val HEADER_H = 104
    private const val ROW_H = 44
    private const val FOOTER_H = 56

    private val busy = AtomicBoolean(false)
    @Volatile private var lastRenderAt = 0L
    private val renderer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Kajiuli-OnlineList").apply { isDaemon = true }
    }

    override fun handle(groupOpenId: String, requestedPage: Int, reply: OnlineListImageReply): Boolean {
        val plugin = BotShared.getPluginOrNull() ?: return false
        val players = runCatching { plugin.getOnlineList() }.getOrNull() ?: return false

        val total = players.size
        val totalPages = maxOf(1, (total + PAGE_SIZE - 1) / PAGE_SIZE)
        if (requestedPage > totalPages) {
            reply.outOfRange(requestedPage, totalPages)
            return true
        }

        val now = System.currentTimeMillis()
        if (now - lastRenderAt < 3000L || !busy.compareAndSet(false, true)) {
            reply.busy()
            return true
        }
        lastRenderAt = now

        val page = requestedPage.coerceAtLeast(1)
        val pagePlayers = players.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE)
        val serverName = runCatching { plugin.getServerName() }.getOrDefault("服务器")
        val platform = runCatching { plugin.getPlatform() }.getOrDefault("")

        renderer.execute {
            try {
                val png = render(serverName, platform, pagePlayers, page, totalPages, total)
                reply.image(png)
            } catch (error: Throwable) {
                plugin.log_warning("在线列表图片渲染失败: ${error.message}")
                reply.failed(error.message ?: "渲染失败")
            } finally {
                busy.set(false)
            }
        }
        return true
    }

    // ── 绘制 ─────────────────────────────────────────────────────────────

    private fun render(
        serverName: String,
        platform: String,
        players: List<String>,
        page: Int,
        totalPages: Int,
        total: Int
    ): ByteArray {
        val rows = maxOf(players.size, 1)
        val height = HEADER_H + rows * ROW_H + FOOTER_H + PADDING
        val image = BufferedImage(WIDTH, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)

            // 背景：上浅蓝下白的渐变
            g.paint = GradientPaint(0f, 0f, Color(0xEE, 0xF4, 0xFB), 0f, height.toFloat(), Color.WHITE)
            g.fillRect(0, 0, WIDTH, height)
            // 顶部色条
            g.color = Color(0x4F, 0x8C, 0xF7)
            g.fillRect(0, 0, WIDTH, 6)

            // 标题
            g.color = Color(0x1F, 0x2D, 0x3D)
            g.font = uiFont(Font.BOLD, 34f)
            drawText(g, "$serverName 在线列表", PADDING, 58, WIDTH - PADDING * 2)

            // 副标题
            g.color = Color(0x6B, 0x7A, 0x8C)
            g.font = uiFont(Font.PLAIN, 20f)
            val subtitle = buildString {
                if (platform.isNotBlank()) append(platform).append(" · ")
                append("共 ").append(total).append(" 位玩家")
                if (totalPages > 1) append(" · 第 ").append(page).append("/").append(totalPages).append(" 页")
            }
            drawText(g, subtitle, PADDING, 88, WIDTH - PADDING * 2)

            // 分割线
            g.color = Color(0xD8, 0xE2, 0xEF)
            g.fillRect(PADDING, HEADER_H - 12, WIDTH - PADDING * 2, 1)

            // 玩家行
            if (players.isEmpty()) {
                g.color = Color(0x8A, 0x99, 0xAB)
                g.font = uiFont(Font.PLAIN, 24f)
                drawText(g, "当前没有玩家在线", PADDING + 8, HEADER_H + 34, WIDTH - PADDING * 2)
            } else {
                players.forEachIndexed { index, name ->
                    val top = HEADER_H + index * ROW_H
                    if (index % 2 == 0) {
                        g.color = Color(0xF5, 0xF9, 0xFE)
                        g.fillRect(PADDING - 8, top, WIDTH - (PADDING - 8) * 2, ROW_H)
                    }
                    val centerY = top + ROW_H / 2 + 8
                    // 序号
                    g.color = Color(0x9A, 0xAA, 0xBC)
                    g.font = uiFont(Font.PLAIN, 20f)
                    drawText(g, (index + 1 + (page - 1) * PAGE_SIZE).toString(), PADDING + 4, centerY, 48)
                    // 在线圆点
                    g.color = Color(0x3C, 0xC0, 0x6B)
                    g.fillOval(PADDING + 56, top + ROW_H / 2 - 5, 10, 10)
                    // 玩家名
                    g.color = Color(0x22, 0x33, 0x44)
                    g.font = uiFont(Font.PLAIN, 24f)
                    drawText(g, name, PADDING + 78, centerY, WIDTH - PADDING * 2 - 90)
                }
            }

            // 页脚
            val footerY = height - FOOTER_H + 8
            g.color = Color(0xD8, 0xE2, 0xEF)
            g.fillRect(PADDING, footerY, WIDTH - PADDING * 2, 1)
            g.color = Color(0x8A, 0x99, 0xAB)
            g.font = uiFont(Font.PLAIN, 18f)
            drawText(g, "KajiuliBot · 查询时间 " + timestamp(), PADDING, footerY + 32, WIDTH - PADDING * 2)
        } finally {
            g.dispose()
        }

        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }

    private fun drawText(g: java.awt.Graphics2D, text: String, x: Int, y: Int, maxWidth: Int) {
        var value = text
        if (maxWidth > 0) {
            val metrics = g.fontMetrics
            while (value.length > 1 && metrics.stringWidth(value) > maxWidth) {
                value = value.substring(0, value.length - 2) + "…"
            }
        }
        g.drawString(value, x, y)
    }

    private fun uiFont(style: Int, size: Float): Font {
        val candidates = listOf("Microsoft YaHei", "微软雅黑", "PingFang SC", "Noto Sans CJK SC", "WenQuanYi Micro Hei")
        val available = runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet() }
            .getOrDefault(emptySet())
        val family = candidates.firstOrNull { it in available } ?: Font.SANS_SERIF
        return Font(family, style, size.toInt().coerceAtLeast(6)).deriveFont(size)
    }

    private fun timestamp(): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date())
}