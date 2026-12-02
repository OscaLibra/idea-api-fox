package com.apifox.idea.auth

import com.apifox.idea.model.ExtractRule
import com.apifox.idea.model.ExtractSource
import com.google.gson.JsonElement
import com.google.gson.JsonParser

/**
 * 后置响应提取器：支持轻量 JSONPath ($.a.b[0].c) 与 Response Header 提取写入环境变量。
 */
object ResponseExtractor {

    fun extractAndApply(
        rules: List<ExtractRule>,
        bodyText: String,
        headers: List<Pair<String, String>>,
        envVariables: MutableMap<String, String>
    ): Map<String, String> {
        val updated = linkedMapOf<String, String>()
        for (rule in rules) {
            if (!rule.enabled || rule.targetVar.isBlank() || rule.expression.isBlank()) continue
            val extracted: String? = when (rule.source) {
                ExtractSource.JSON_BODY -> evaluateSimpleJsonPath(bodyText, rule.expression)
                ExtractSource.HEADER -> headers.firstOrNull {
                    it.first.equals(rule.expression.trim(), ignoreCase = true)
                }?.second
            }
            if (extracted != null) {
                envVariables[rule.targetVar.trim()] = extracted
                updated[rule.targetVar.trim()] = extracted
            }
        }
        return updated
    }

    fun evaluateSimpleJsonPath(jsonText: String, pathExpr: String): String? {
        if (jsonText.isBlank()) return null
        val root = runCatching { JsonParser.parseString(jsonText) }.getOrNull() ?: return null
        val cleanPath = pathExpr.trim().removePrefix("$").removePrefix(".")
        if (cleanPath.isEmpty()) return elementToString(root)

        val tokens = cleanPath.split('.')
        var current: JsonElement? = root
        for (token in tokens) {
            if (current == null || current.isJsonNull) return null
            val arrayMatch = Regex("^([^\\[]+)\\[(\\d+)]$").matchEntire(token)
            if (arrayMatch != null) {
                val field = arrayMatch.groupValues[1]
                val index = arrayMatch.groupValues[2].toInt()
                if (!current.isJsonObject) return null
                val arrElem = current.asJsonObject.get(field) ?: return null
                if (!arrElem.isJsonArray || index >= arrElem.asJsonArray.size()) return null
                current = arrElem.asJsonArray.get(index)
            } else if (token.startsWith("[") && token.endsWith("]")) {
                val index = token.substring(1, token.length - 1).toIntOrNull() ?: return null
                if (!current.isJsonArray || index >= current.asJsonArray.size()) return null
                current = current.asJsonArray.get(index)
            } else {
                if (!current.isJsonObject) return null
                current = current.asJsonObject.get(token)
            }
        }
        return current?.let { elementToString(it) }
    }

    private fun elementToString(elem: JsonElement): String? {
        if (elem.isJsonNull) return null
        return if (elem.isJsonPrimitive) elem.asString else elem.toString()
    }
}
