package com.apifox.idea.auth

import com.apifox.idea.model.*
import groovy.lang.Binding
import groovy.lang.GroovyShell
import java.net.URI
import java.util.UUID

/**
 * 可变请求上下文：供鉴权管线与 Groovy 前置脚本安全读写参数与请求头。
 */
data class MutableRequestContext(
    var method: String,
    var url: String,
    val queryParams: MutableMap<String, String> = linkedMapOf(),
    val headers: MutableMap<String, String> = linkedMapOf(),
    var body: String = "",
    val env: MutableMap<String, String> = linkedMapOf()
) {
    val path: String
        get() = runCatching { URI(url).rawPath ?: "/" }.getOrDefault("/")
}

data class SignaturePreviewResult(
    val canonicalString: String,
    val injectedField: String,
    val signatureValue: String,
    val timestampValue: String,
    val nonceValue: String
)

/**
 * 自定义接口签名处理器：支持免代码可视化规则模板 + Groovy 前置加签脚本沙箱。
 */
object SignatureAuthProcessor {

    private val crypto = CryptoToolkit()

    fun apply(authConfig: AuthConfig, ctx: MutableRequestContext) {
        when (authConfig.signatureSubMode) {
            SignatureSubMode.TEMPLATE -> applyTemplate(authConfig.signatureTemplate, ctx)
            SignatureSubMode.GROOVY -> runGroovyScript(authConfig.groovyScript, ctx)
        }
    }

    fun previewTemplate(cfg: SignatureTemplateConfig, ctx: MutableRequestContext): SignaturePreviewResult {
        val resolvedSecret = VariableInterpolator.interpolate(cfg.appSecret, ctx.env)
        val ts = if (cfg.timestampUnit == TimestampUnit.SECONDS) {
            (System.currentTimeMillis() / 1000L).toString()
        } else {
            System.currentTimeMillis().toString()
        }
        val nonce = UUID.randomUUID().toString().replace("-", "").take(12)

        val pairs = sortedMapOf<String, String>()
        pairs["appKey"] = cfg.appKey
        pairs["timestamp"] = ts
        pairs["nonce"] = nonce
        if (cfg.includeQuerySorted) {
            ctx.queryParams.forEach { (k, v) -> pairs[k] = v }
        }
        if (cfg.includeHeaders) {
            ctx.headers.forEach { (k, v) -> pairs[k] = v }
        }

        val sb = StringBuilder()
        pairs.forEach { (k, v) ->
            if (sb.isNotEmpty()) sb.append('&')
            sb.append(k).append('=').append(v)
        }
        if (cfg.includeBody && ctx.body.isNotBlank()) {
            if (sb.isNotEmpty()) sb.append('&')
            sb.append("body=").append(ctx.body)
        }

        val canonical = sb.toString()
        val sign = when (cfg.digestAlgo) {
            DigestAlgo.HMAC_SHA256 -> crypto.hmacSha256(canonical, resolvedSecret)
            DigestAlgo.MD5_UPPER -> crypto.md5Upper("$canonical&secret=$resolvedSecret")
            DigestAlgo.MD5_LOWER -> crypto.md5("$canonical&secret=$resolvedSecret")
            DigestAlgo.SHA256 -> crypto.sha256("$canonical&secret=$resolvedSecret")
        }

        return SignaturePreviewResult(
            canonicalString = canonical,
            injectedField = cfg.signField,
            signatureValue = sign,
            timestampValue = ts,
            nonceValue = nonce
        )
    }

    private fun applyTemplate(cfg: SignatureTemplateConfig, ctx: MutableRequestContext) {
        val res = previewTemplate(cfg, ctx)
        val targetMap = if (cfg.targetLocation == SignatureTargetLocation.HEADER) ctx.headers else ctx.queryParams
        if (cfg.appKeyField.isNotBlank()) targetMap[cfg.appKeyField] = cfg.appKey
        if (cfg.timestampField.isNotBlank()) targetMap[cfg.timestampField] = res.timestampValue
        if (cfg.nonceField.isNotBlank()) targetMap[cfg.nonceField] = res.nonceValue
        if (cfg.signField.isNotBlank()) targetMap[cfg.signField] = res.signatureValue
    }

    fun runGroovyScript(scriptText: String, ctx: MutableRequestContext) {
        if (scriptText.isBlank()) return
        val binding = Binding().apply {
            setVariable("pm", ctx)
            setVariable("crypto", crypto)
        }
        // 使用当前类的类加载器以加载插件内置 Groovy 与 CryptoToolkit
        val shell = GroovyShell(SignatureAuthProcessor::class.java.classLoader, binding)
        shell.evaluate(scriptText)
    }
}
