package com.apifox.idea.auth

/**
 * 环境变量插值渲染器：支持 {{varName}} 多层替换与缺省变量提示。
 */
object VariableInterpolator {

    private val VAR_PATTERN = Regex("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*}}")

    fun interpolate(template: String, variables: Map<String, String>): String {
        if (template.isEmpty() || !template.contains("{{")) return template
        var current = template
        // 最多迭代 3 轮，支持变量引用另一个变量
        repeat(3) {
            val next = VAR_PATTERN.replace(current) { match ->
                val key = match.groupValues[1]
                variables[key] ?: match.value
            }
            if (next == current) return current
            current = next
        }
        return current
    }
}
