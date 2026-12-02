package com.apifox.idea.auth

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

data class JwtInspectionResult(
    val validFormat: Boolean,
    val headerJson: String = "",
    val payloadJson: String = "",
    val isExpired: Boolean = false,
    val expiresAtText: String = "未包含 exp 声明",
    val remainingText: String = "",
    val error: String? = null
)

/**
 * 纯本地离线 JWT 令牌解码与有效期巡检器。
 */
object JwtOfflineInspector {

    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    fun inspect(rawToken: String, nowEpochSeconds: Long = Instant.now().epochSecond): JwtInspectionResult {
        val cleaned = rawToken.trim().removePrefix("Bearer ").removePrefix("bearer ").trim()
        if (cleaned.isEmpty()) {
            return JwtInspectionResult(validFormat = false, error = "Token 为空")
        }
        val parts = cleaned.split('.')
        if (parts.size < 2) {
            return JwtInspectionResult(validFormat = false, error = "非标准三段式 JWT 格式")
        }

        return try {
            val headerStr = decodeBase64Url(parts[0])
            val payloadStr = decodeBase64Url(parts[1])
            val headerElem = JsonParser.parseString(headerStr)
            val payloadElem = JsonParser.parseString(payloadStr)

            var isExpired = false
            var expText = "未包含 exp 声明"
            var remainingText = "长期有效"

            if (payloadElem.isJsonObject) {
                val obj = payloadElem.asJsonObject
                if (obj.has("exp") && obj.get("exp").isJsonPrimitive) {
                    val expSec = obj.get("exp").asLong
                    expText = dateFormatter.format(Instant.ofEpochSecond(expSec))
                    val diff = expSec - nowEpochSeconds
                    if (diff <= 0) {
                        isExpired = true
                        remainingText = "已过期 ${formatDuration(-diff)}"
                    } else {
                        remainingText = "剩余 ${formatDuration(diff)}"
                    }
                }
            }

            JwtInspectionResult(
                validFormat = true,
                headerJson = gson.toJson(headerElem),
                payloadJson = gson.toJson(payloadElem),
                isExpired = isExpired,
                expiresAtText = expText,
                remainingText = remainingText
            )
        } catch (e: Exception) {
            JwtInspectionResult(validFormat = false, error = "JWT 解码失败: ${e.message}")
        }
    }

    private fun decodeBase64Url(segment: String): String {
        val padded = segment + "=".repeat((4 - segment.length % 4) % 4)
        val bytes = Base64.getUrlDecoder().decode(padded)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun formatDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return buildString {
            if (h > 0) append("${h}小时")
            if (m > 0) append("${m}分")
            append("${s}秒")
        }
    }
}
