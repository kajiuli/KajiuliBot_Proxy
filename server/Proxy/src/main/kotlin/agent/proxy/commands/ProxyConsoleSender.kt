package agent.proxy.commands

import agent.provider.HExecution
import agent.proxy.HuHoBotProxy
import agent.proxy.tools.CommandUtils
import java.util.Collections
import java.util.concurrent.CompletableFuture

/** 支持 `服务器名:命令` Redis 路由语法的 Proxy 命令执行器基类。 */
abstract class ProxyConsoleSender(protected val plugin: HuHoBotProxy) : HExecution {
    @Volatile
    protected var result: String = ""

    abstract val platformName: String

    override fun getRawString(): String = result

    override fun execute(command: String): CompletableFuture<HExecution> {
        val parsed = CommandUtils.splitCommand(command.removePrefix("/"))
        return if (parsed.serverName == null || isLocalPlatform(parsed.serverName)) {
            executeLocal(parsed.command)
        } else {
            executeOnServer(parsed.serverName, parsed.command)
        }
    }

    protected open fun isLocalPlatform(serverName: String): Boolean =
        serverName.equals(platformName, ignoreCase = true)

    protected abstract fun executeLocal(command: String): CompletableFuture<HExecution>

    fun executeOnServer(serverName: String, command: String): CompletableFuture<HExecution> {
        val future = CompletableFuture<HExecution>()
        // 回执里用服主设的显示名（没设就是 ih 这种 id）
        val label = plugin.getServerDisplayName(serverName)
        val output = Collections.synchronizedList(mutableListOf<String>())

        plugin.submit(Runnable {
            try {
                val redis = plugin.redisManager
                if (redis?.isConnected() != true) {
                    result = "Redis 未连接，无法发送命令到子服务器"
                    future.complete(this)
                    return@Runnable
                }

                val callback = redis.commandCallback
                if (serverName.equals("ALL", ignoreCase = true) || callback == null) {
                    result = if (redis.sendCommand(serverName, command)) {
                        "已把命令交给 $serverName：$command"
                    } else {
                        "发送命令到 $serverName 失败（子服可能没连上命令桥）"
                    }
                    future.complete(this)
                    return@Runnable
                }

                callback.executeWithCallback(
                    serverName = serverName,
                    command = command,
                    onOutput = { line -> output += line },
                    onComplete = {
                        result = synchronized(output) {
                            output.joinToString("\n").ifBlank {
                                "$label 执行完成（子服没有回显）：$command"
                            }
                        }
                        future.complete(this)
                    },
                    onTimeout = {
                        result = synchronized(output) {
                            (output + "$label 没有响应（Redis 通了但子服没回执，确认子服版本一致且命令桥已连接）")
                                .joinToString("\n")
                        }
                        future.complete(this)
                    }
                )
            } catch (error: Exception) {
                result = "执行命令异常: ${error.message}"
                future.completeExceptionally(error)
            }
        })
        return future
    }
}
