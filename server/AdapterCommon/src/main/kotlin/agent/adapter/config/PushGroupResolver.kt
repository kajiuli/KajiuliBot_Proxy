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
 */
object PushGroupResolver {

    fun resolve(
        configured: List<String>,
        mainGroups: List<String>,
        serverGroups: Map<String, List<String>>,
        seenGroups: List<String>
    ): List<String> {
        val groups = LinkedHashSet<String>()
        fun add(list: List<String>) {
            list.forEach { raw ->
                val id = raw.trim()
                if (id.isNotEmpty()) groups.add(id)
            }
        }
        add(configured)
        if (groups.isEmpty()) {
            add(mainGroups)
            serverGroups.values.forEach { add(it) }
        }
        if (groups.isEmpty()) add(seenGroups)
        return groups.toList()
    }
}