package agent.adapter.config

import com.alibaba.fastjson.JSON
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.StringReader

/**
 * 只改动指定键、其余文本（含注释、顺序、行尾）逐字节保留的 YAML 写回工具。
 *
 * 与 Spigot 端 `ConfigUpgrade.patch` 同一套算法，抽到 AdapterCommon 后
 * 代理端（Velocity / BungeeCord）也能用相同语义保存 WebUI 配置：
 * 服主手写的注释不会被吃掉，也不会把整份文件重新序列化。
 */
object YamlTextPatch {

    private data class Field(val path: String, val key: String, val keyLine: Int, val value: Node, val indent: Int)
    private data class Document(val root: Node, val fields: Map<String, Field>, val mappings: Map<String, MappingNode>)

    private fun document(text: String): Document {
        val root = try {
            Yaml().compose(StringReader(text))
        } catch (error: org.yaml.snakeyaml.error.MarkedYAMLException) {
            val mark = error.problemMark
            throw IllegalArgumentException(
                "YAML 语法错误（第 ${mark?.line?.plus(1) ?: 1} 行，第 ${mark?.column?.plus(1) ?: 1} 列）；请检查缩进、引号和括号"
            )
        } ?: throw IllegalArgumentException("配置文件为空")

        val fields = LinkedHashMap<String, Field>()
        val mappings = LinkedHashMap<String, MappingNode>()
        var visits = 0
        val ancestors = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Node, Boolean>())

        fun visit(node: Node, prefix: String, depth: Int = 0) {
            require(++visits < 10000 && depth < 64 && ancestors.add(node)) { "配置包含循环别名或嵌套过深：$prefix" }
            if (node is MappingNode) {
                mappings[prefix] = node
                val keys = HashSet<String>()
                for (pair in node.value) {
                    val scalar = pair.keyNode as? ScalarNode ?: continue
                    val key = scalar.value
                    require(keys.add(key)) { "配置重复键 $key（第 ${scalar.startMark.line + 1} 行），请合并后再重载" }
                    val path = if (prefix.isEmpty()) key else "$prefix.$key"
                    fields[path] = Field(path, key, scalar.startMark.line, pair.valueNode, scalar.startMark.column.coerceAtLeast(0))
                    visit(pair.valueNode, path, depth + 1)
                }
            } else if (node is SequenceNode) {
                node.value.forEachIndexed { index, child -> visit(child, "$prefix[$index]", depth + 1) }
            }
            ancestors.remove(node)
        }

        require(root is MappingNode) { "配置文件顶层必须是键值映射，不能是列表或纯文本" }
        visit(root, "")
        return Document(root, fields, mappings)
    }

    /** YAML 会把不带引号的 `&` 当成锚点，而不是 Minecraft 颜色码。 */
    private fun quoteServerName(text: String): String {
        val rows = text.split('\n').toMutableList()
        val pattern = Regex("^(serverName[ \t]*:[ \t]*)(.*?)([ \t]+#.*)?$")
        for (i in rows.indices) {
            val match = pattern.matchEntire(rows[i]) ?: continue
            val value = match.groupValues[2].trim()
            if (!value.startsWith("&") || value.length < 2 || value[1].lowercaseChar() !in "0123456789abcdefklmnorx#") continue
            rows[i] = match.groupValues[1] + "'" + value.replace("'", "''") + "'" + match.groupValues[3]
        }
        return rows.joinToString("\n")
    }

    private fun indentAt(line: String): Int = line.takeWhile { it == ' ' }.length

    /** 普通键直接写原名（中文命令名也能原样写），只有特殊字符才加引号。 */
    private fun yamlKey(key: String): String {
        val plain = key.matches(Regex("^[A-Za-z0-9_.\\-\\u4e00-\\u9fa5]+$"))
        val reserved = key.lowercase() in setOf("true", "false", "null", "yes", "no", "on", "off", "~")
        return if (plain && !reserved) key else JSON.toJSONString(key)
    }

    private fun splitEol(text: String): Pair<String, String> {
        val eol = if (text.contains("\r\n")) "\r\n" else "\n"
        return text.replace("\r\n", "\n").replace('\r', '\n') to eol
    }

    private fun withEol(text: String, eol: String): String =
        if (eol == "\n") text else text.replace("\n", eol)

    /** 只替换被点名的值片段；其余文本与注释保持原样。 */
    fun patch(raw: String, changes: Map<String, Any?>): String {
        val (rawLf, eol) = splitEol(raw)
        return withEol(patchLf(rawLf, changes), eol)
    }

    private fun patchLf(raw: String, changes: Map<String, Any?>): String {
        var text = quoteServerName(raw)
        for ((path, value) in changes) {
            require(path.isNotBlank() && path.split('.').all { it.isNotBlank() }) { "配置路径无效：$path" }
            val doc = document(text)
            val field = doc.fields[path]
            val json = JSON.toJSONString(value)
            if (field != null) {
                require(field.value.startMark.line >= field.keyLine) { "不能直接覆盖 YAML 别名引用：$path" }
                // 块序列 / 块映射（含其它工具写出的零缩进列表）不能只替换首字符
                if (field.value.endMark.line > field.keyLine) {
                    val rows = text.split('\n').toMutableList()
                    val keyLine = field.keyLine.coerceIn(0, rows.lastIndex)
                    val endLine = field.value.endMark.line.coerceIn(keyLine, rows.lastIndex)
                    val indent = rows[keyLine].takeWhile { it == ' ' }.length
                    rows[keyLine] = " ".repeat(indent) + field.key + ": " + json
                    for (line in endLine downTo keyLine + 1) rows.removeAt(line)
                    text = rows.joinToString("\n")
                    document(text)
                    continue
                }
                val start = text.offsetByCodePoints(0, field.value.startMark.index)
                val end = text.offsetByCodePoints(0, field.value.endMark.index)
                val suffix = if (end > start && text.substring(start, end).endsWith("\n")) "\n" else ""
                text = text.substring(0, start) + json + suffix + text.substring(end)
            } else {
                val parts = path.split('.')
                var parentPath = parts.dropLast(1).joinToString(".")
                while (parentPath.isNotEmpty() && parentPath !in doc.mappings) {
                    require(parentPath !in doc.fields) { "配置父项不是映射：$parentPath" }
                    parentPath = parentPath.substringBeforeLast('.', "")
                }
                val consumed = if (parentPath.isEmpty()) 0 else parentPath.split('.').size
                val remainder = parts.drop(consumed)
                var nested: Any? = value
                for (key in remainder.drop(1).asReversed()) nested = linkedMapOf(key to nested)
                val parentField = doc.fields[parentPath]
                val rows = text.split('\n').toMutableList()
                require(parentPath.isEmpty() || rows[parentField!!.keyLine].substringAfter(':').trim().isEmpty()) {
                    "请先将内联配置段改为多行 YAML 后再新增子项：$parentPath"
                }
                val indent = if (parentPath.isEmpty()) 0 else parentField!!.indent + 2
                var at = if (parentPath.isEmpty()) rows.size else parentField!!.keyLine + 1
                while (at < rows.size) {
                    if (rows[at].isNotBlank() && indentAt(rows[at]) < indent) break
                    at++
                }
                // 新键前不留悬空空行，避免出现「键被空行隔开」的怪异排版
                val floor = if (parentPath.isEmpty()) 0 else parentField!!.keyLine + 1
                while (at > floor && rows[at - 1].isBlank()) at--
                rows.add(at, " ".repeat(indent) + yamlKey(remainder.first()) + ": " + JSON.toJSONString(nested))
                text = rows.joinToString("\n")
            }
            document(text)
        }
        return text
    }
}