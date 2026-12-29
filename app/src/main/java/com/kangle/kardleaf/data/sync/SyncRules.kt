// Port of Sync Engine utils/glob-match.ts. MIT notice in assets/sync-engine-LICENSE.txt.
package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.FolderLock
import java.security.MessageDigest

internal object SyncPaths {
    fun validate(path: String): String {
        require(path.isNotEmpty() && '\\' !in path && path.none { it.code < 32 || it.code == 127 }) { "文件路径无效" }
        require(path.removeSuffix("/").split('/').all { it.isNotBlank() && it != "." && it != ".." }) { "文件路径越界" }
        return path
    }

    fun vaultName(name: String): String {
        require(name == name.trim() && '/' !in name) { "笔记库名称无效" }
        return validate(name)
    }

    fun prefix(value: String): String = if (value.isEmpty()) "" else validate(value).trimEnd('/') + "/"

    fun included(path: String, underscore: Boolean): Boolean {
        validate(path)
        if (path == ".KardLeaf/records.json") return false
        return path.removeSuffix("/").split('/').none {
            it.endsWith(".kardleaf-sync-tmp") || it.endsWith(".kardleaf-record-bak") ||
                it.endsWith(".kardleaf-s3-tmp") || it.startsWith(".kardleaf-rename-") ||
                it.startsWith(".kl-") && it.endsWith(".tmp") || !underscore && it.startsWith('_')
        }
    }

    // A failed folder conversion can leave plaintext under the final encrypted folder name.
    // Stop before planning so neither the note nor its companion records look deleted.
    fun checkConversion(path: String) {
        if (path.endsWith(".md", true) || path.endsWith(".txt", true)) {
            check(!FolderLock.encrypted(path.substringBeforeLast('/', ""))) { "分类加解密尚未完成，请完成转换后再同步" }
        }
    }

    fun key(prefix: String, path: String): String = (prefix(prefix) + validate(path)).also {
        require(it.toByteArray().size <= 1024) { "对象路径过长" }
    }
}

internal fun ByteArray.s3Hex(): String = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@s3Hex) {
        append(digits[(byte.toInt() ushr 4) and 15])
        append(digits[byte.toInt() and 15])
    }
}
internal fun s3Hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).s3Hex()

internal class SyncRules(private val default: Strategy = Strategy.BOTH, expressions: String = "", private val importing: Boolean = false) {
    private val rules = buildList {
        for (line in expressions.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            val mode = Strategy.entries.firstOrNull { it.name.equals(line.substringBefore(' '), true) }
            val expr = line.substringAfter(' ', "").trim().replace('\\', '/')
            require(mode != null && expr.trim('/').isNotEmpty()) { "请检查路径规则" }
            add(Rule(expr, mode))
        }
    }

    fun strategy(key: String, directory: Boolean): Strategy {
        val parts = key.split('/')
        val mode = rules.lastOrNull { it.matches(parts, directory) }?.strategy ?: fallback(parts)
        return if (importing && mode != Strategy.NONE) Strategy.BOTH else mode
    }

    private fun fallback(parts: List<String>) = if (parts.any { name ->
        name.endsWith(".tmp", true) || name.endsWith(".part", true) ||
            name.startsWith("~$") && office.matches(name)
    }) Strategy.NONE else default

    // A later include may still match a descendant of an excluded directory.
    fun descend(key: String): Boolean {
        val path = key.split('/')
        val winner = rules.indexOfLast { it.matches(path, true) }
        if ((rules.getOrNull(winner)?.strategy ?: fallback(path)) != Strategy.NONE) return true
        return (winner + 1 until rules.size).any {
            val rule = rules[it]
            rule.strategy != Strategy.NONE && rule.mayIncludeChild(path)
        }
    }

    private class Rule(expr: String, val strategy: Strategy) {
        val parts = expr.split('/').filter { it.isNotEmpty() }.map { if (it == "**") null else compile(it) }
        val anchored = expr.startsWith('/') || parts.size > 1
        val folders = expr.endsWith('/')

        fun mayIncludeChild(path: List<String>): Boolean {
            if (!anchored) return true
            for ((i, part) in path.withIndex()) {
                val pattern = parts.getOrNull(i) ?: return true
                if (!pattern.matches(part)) return false
            }
            return true
        }

        fun matches(path: List<String>, directory: Boolean): Boolean {
            val limit = if (folders && !directory) path.size - 1 else path.size
            if (!anchored) return (0 until limit).any { parts[0]?.matches(path[it]) != false }
            fun visit(i: Int, j: Int): Boolean {
                if (i == parts.size) return true // an ancestor matched
                val pattern = parts[i]
                if (pattern == null) {
                    if (i == parts.lastIndex) return j < limit
                    return (j..limit).any { visit(i + 1, it) }
                }
                return j < limit && pattern.matches(path[j]) && visit(i + 1, j + 1)
            }
            return visit(0, 0)
        }
    }

    private companion object {
        val office = compile("~$*.{doc,docx,ppt,pptx,xls,xlsx}")

        fun expand(pattern: String): List<String> {
            val open = pattern.indexOf('{')
            if (open < 0) return listOf(pattern)
            var depth = 0
            var start = open + 1
            val choices = mutableListOf<String>()
            for (i in open..pattern.lastIndex) {
                when (pattern[i]) {
                    '{' -> depth++
                    ',' -> if (depth == 1) { choices += pattern.substring(start, i); start = i + 1 }
                    '}' -> if (--depth == 0) {
                        if (choices.isEmpty()) break
                        choices += pattern.substring(start, i)
                        return choices.flatMap { expand(pattern.take(open) + it + pattern.substring(i + 1)) }
                    }
                }
            }
            return expand(pattern.substring(open + 1)).map { pattern.take(open + 1) + it }
        }

        fun compile(pattern: String) = Regex(expand(pattern).joinToString("|") { part ->
            buildString {
                var i = 0
                while (i < part.length) {
                    when (val c = part[i++]) {
                        '*' -> append(".*")
                        '?' -> append('.')
                        '[' -> {
                            val end = part.indexOf(']', i)
                            require(end > i) { "路径规则中的方括号无效" }
                            val set = part.substring(i, end)
                            append('[').append(if (set.startsWith('!')) "^" + set.drop(1) else set).append(']')
                            i = end + 1
                        }
                        else -> append(Regex.escape(c.toString()))
                    }
                }
            }
        })
    }
}
