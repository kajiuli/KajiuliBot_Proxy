package agent.adapter.config

/**
 * 主动推送（进服/退服/开服/关服/游戏消息转发）该发到哪些群。
 *
 * 历史问题：推送只认 `bot.groups`。多子服改造后群被搬进注册表，配置里那段空着，
 * 于是「机器人在群里能答话，但进服提示、开服提示一条都发不出去」。这里的顺序是：
 *
 * 1. 配置里显式写的群（服主说了算，不再混发到别的群）；
 * 2. 注册表里绑定的主群 + 各子服群；
 * 3. 最近确实跟机器人说过话的群（兜底，保证不会因为漏配而全部静默）。
 *
 * `mainGroups` / `serverGroups` / `seenGroups` 传的是**取值函数**而不是值：
 * 取子服群要经过「按服路由」（getServerGroups → groupsOf → allGroups），
 * 0.1.7 就是这条链绕回了本方法，导致无限递归 StackOverflow。
 * 现在整个取值过程都在重入保护里，一旦中途又绕回来，直接退化成「只用配置」，
 * 绝不继续往下递归——宁可为空，也不能把服务器的事件回调拖死。
 */
object PushGroupResolver {

    /** 当前线程正在解析的层数；>0 表示有人在解析途中又回来取群列表。 */
    private val depth = ThreadLocal.withInitial { 0 }

    /** 值版本：调用方已经把三份列表取好了（此时已经出了保护范围，慎用）。 */
    fun resolve(
        configured: List<String>,
        mainGroups: List<String>,
        serverGroups: Map<String, List<String>>,
        seenGroups: List<String>
    ): List<String> = resolve(
        configured = configured,
        mainGroups = { mainGroups },
        serverGroups = { serverGroups },
        seenGroups = { seenGroups }
    )

    /** 函数版本：取值过程也在保护范围内，推荐调用方用这个。 */
    fun resolve(
        configured: List<String>,
        mainGroups: () -> List<String>,
        serverGroups: () -> Map<String, List<String>>,
        seenGroups: () -> List<String>
    ): List<String> {
        if (depth.get() > 0) return sanitize(configured)
        depth.set(1)
        return try {
            val groups = LinkedHashSet<String>()
            fun add(list: List<String>) {
                list.forEach { raw ->
                    val id = raw.trim()
                    if (id.isNotEmpty()) groups.add(id)
                }
            }
            add(configured)
            if (groups.isEmpty()) {
                add(mainGroups())
                serverGroups().values.forEach { add(it) }
            }
            if (groups.isEmpty()) add(seenGroups())
            groups.toList()
        } finally {
            depth.set(0)
        }
    }

    private fun sanitize(source: List<String>): List<String> =
        source.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}
