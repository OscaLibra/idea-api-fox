package com.apifox.idea.parser.type

import com.google.gson.JsonParser
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class NacosConnectionMeta(
    val serverAddr: String,
    val namespace: String = "",
    val group: String = "DEFAULT_GROUP",
    val username: String = "",
    val password: String = "",
    val prefix: String = "",
    val fileExtension: String = "properties",
    val activeProfiles: List<String> = emptyList(),
    val extraDataIds: List<String> = emptyList(),
    val extraConfigs: List<Pair<String, String>> = emptyList()
)

data class NacosResolvedConfig(
    val port: Int? = null,
    val contextPath: String? = null,
    val matchedDataId: String = "",
    val serverAddr: String = "",
    val namespace: String = "",
    val group: String = "DEFAULT_GROUP"
)

/**
 * 免启动按需直读内网 Nacos 配置客户端：
 * 1. 按服务模块长缓存 60 分钟，避免产生大量 Nacos 请求；
 * 2. 登录 accessToken 跨模块复用；
 * 3. 单次短超时 (1.5s) + 不可达地址 5 分钟熔断冷却；
 * 4. 支持 yml/yaml/properties/无后缀 多格式嗅探与独立 group 配置。
 */
object NacosConfigClient {

    private const val CONFIG_CACHE_TTL_MS = 60 * 60 * 1000L
    private const val CIRCUIT_COOLDOWN_MS = 5 * 60 * 1000L
    private const val DEFAULT_TOKEN_TTL_MS = 4 * 60 * 60 * 1000L

    private data class CachedNacosToken(
        val token: String,
        val expiresAtMs: Long
    )

    private data class CachedNacosResult(
        val cachedAtMs: Long,
        val config: NacosResolvedConfig?
    )

    private val tokenCache = ConcurrentHashMap<String, CachedNacosToken>()
    private val configCache = ConcurrentHashMap<String, CachedNacosResult>()
    private val circuitOpenUntil = ConcurrentHashMap<String, Long>()

    private val httpClient: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .sslSocketFactory(sslCtx.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(1200, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .callTimeout(2000, TimeUnit.MILLISECONDS)
            .build()
    }

    fun clearCache() {
        configCache.clear()
        tokenCache.clear()
        circuitOpenUntil.clear()
    }

    fun fetchConfig(
        meta: NacosConnectionMeta,
        forceRefresh: Boolean = false,
        traceLog: MutableList<String>? = null
    ): NacosResolvedConfig? {
        val baseUrl = normalizeBaseServerUrl(meta.serverAddr)
        if (baseUrl == null) {
            traceLog?.add("[Nacos] 地址无效或包含未解析占位符: ${meta.serverAddr}")
            return null
        }

        val defaultGroup = meta.group.ifBlank { "DEFAULT_GROUP" }
        val cacheKey = buildString {
            append(baseUrl).append('|')
            append(meta.namespace).append('|')
            append(defaultGroup).append('|')
            append(meta.prefix).append('|')
            append(meta.fileExtension).append('|')
            append(meta.activeProfiles.joinToString(",")).append('|')
            append(meta.extraDataIds.joinToString(",")).append('|')
            append(meta.extraConfigs.joinToString(",") { "${it.first}@${it.second}" })
        }

        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            configCache[cacheKey]?.let { cached ->
                if (now - cached.cachedAtMs < CONFIG_CACHE_TTL_MS) {
                    traceLog?.add("[Nacos] 命中模块长缓存 ($baseUrl): ${cached.config?.matchedDataId ?: "无端口/上下文配置"}")
                    return cached.config
                }
            }
            val openUntil = circuitOpenUntil[baseUrl]
            if (openUntil != null && now < openUntil) {
                traceLog?.add("[Nacos] 处于不可达熔断冷却期，跳过请求 ($baseUrl)")
                return null
            }
        } else {
            circuitOpenUntil.remove(baseUrl)
        }

        val candidates = buildCandidatePairs(meta)
        if (candidates.isEmpty()) {
            traceLog?.add("[Nacos] 未能构造任何候选 dataId (prefix='${meta.prefix}')")
            return null
        }

        val accessToken = if (meta.username.isNotBlank() && meta.password.isNotBlank()) {
            obtainAccessToken(baseUrl, meta.username, meta.password, forceRefresh, traceLog)
        } else {
            traceLog?.add("[Nacos] 未配置账号密码，尝试免鉴权直连 ($baseUrl)")
            null
        }

        val openAfterLogin = circuitOpenUntil[baseUrl]
        if (openAfterLogin != null && System.currentTimeMillis() < openAfterLogin) {
            return null
        }

        var mergedPort: Int? = null
        var mergedCtx: String? = null
        val matchedIds = mutableListOf<String>()
        val matchedGroups = linkedSetOf<String>()

        for ((dataId, group) in candidates) {
            val content = getSingleConfigText(baseUrl, dataId, group, meta.namespace, accessToken, traceLog)
            if (content == null) {
                val openNow = circuitOpenUntil[baseUrl]
                if (openNow != null && System.currentTimeMillis() < openNow) {
                    return null
                }
                continue
            }

            // 内容格式自动嗅探：同时尝试 YAML 与 Properties 解析并互补合并（兼容无后缀 dataId 存储 YAML）
            val yamlParsed = ProjectPortDetector.parseYamlContent(content, meta.activeProfiles)
            val propParsed = ProjectPortDetector.parsePropertiesContent(content)
            val port = yamlParsed.first ?: propParsed.first
            val ctx = yamlParsed.second?.takeIf { it.isNotBlank() } ?: propParsed.second

            if (port != null || !ctx.isNullOrBlank()) {
                if (mergedPort == null && port != null) mergedPort = port
                if (mergedCtx.isNullOrBlank() && !ctx.isNullOrBlank()) mergedCtx = ctx
                matchedIds.add(dataId)
                matchedGroups.add(group)
                traceLog?.add("[Nacos] 命中有效配置 $dataId (group=$group) -> port=$port, ctx=${ctx ?: ""}")
                if (mergedPort != null && !mergedCtx.isNullOrBlank()) break
            } else {
                traceLog?.add("[Nacos] 拉取到 $dataId 但未包含 server.port 或 context-path")
            }
        }

        val resolved = if (mergedPort != null || !mergedCtx.isNullOrBlank()) {
            NacosResolvedConfig(
                port = mergedPort,
                contextPath = mergedCtx,
                matchedDataId = matchedIds.joinToString(", "),
                serverAddr = meta.serverAddr,
                namespace = meta.namespace,
                group = matchedGroups.firstOrNull() ?: defaultGroup
            )
        } else null

        configCache[cacheKey] = CachedNacosResult(System.currentTimeMillis(), resolved)
        return resolved
    }

    internal fun buildCandidateDataIds(meta: NacosConnectionMeta): List<String> {
        return buildCandidatePairs(meta).map { it.first }.distinct()
    }

    internal fun buildCandidatePairs(meta: NacosConnectionMeta): List<Pair<String, String>> {
        val result = linkedSetOf<Pair<String, String>>()
        val defaultGroup = meta.group.ifBlank { "DEFAULT_GROUP" }
        val ext = meta.fileExtension.trim().trimStart('.').ifBlank { "properties" }.lowercase()
        val prefix = meta.prefix.trim()
        val cleanProfiles = meta.activeProfiles.map { it.trim() }.filter { it.isNotEmpty() }

        // 1. 第一梯队：应用主配置精确后缀优先（适配命名空间隔离环境时直接使用 ${prefix}.${ext} 的规范）
        if (prefix.isNotEmpty()) {
            for (p in cleanProfiles) {
                result.add("$prefix-$p.$ext" to defaultGroup)
            }
            result.add("$prefix.$ext" to defaultGroup)

            val altExts = linkedSetOf("yaml", "yml", "properties").apply { remove(ext) }
            for (altExt in altExts) {
                for (p in cleanProfiles) {
                    result.add("$prefix-$p.$altExt" to defaultGroup)
                }
                result.add("$prefix.$altExt" to defaultGroup)
            }

            for (p in cleanProfiles) {
                result.add("$prefix-$p" to defaultGroup)
            }
            result.add(prefix to defaultGroup)
        }

        // 2. 第二梯队：显式声明的 shared-configs / extension-configs 以及 discovery.group 兜底分组
        for (extra in meta.extraDataIds) {
            val clean = extra.trim()
            if (clean.isNotEmpty()) result.add(clean to defaultGroup)
        }
        for ((dId, grp) in meta.extraConfigs) {
            val cleanId = dId.trim()
            if (cleanId.isNotEmpty()) {
                result.add(cleanId to grp.ifBlank { defaultGroup })
            }
        }

        return result.take(12)
    }

    internal fun normalizeBaseServerUrl(rawAddr: String): String? {
        val firstNode = rawAddr.split(',').firstOrNull()?.trim().orEmpty()
        if (firstNode.isEmpty() || firstNode.contains("${'$'}{") || firstNode.contains("@")) return null

        val withScheme = if (firstNode.startsWith("http://", true) || firstNode.startsWith("https://", true)) {
            firstNode
        } else {
            val hostPort = if (firstNode.contains(':')) firstNode else "$firstNode:8848"
            "http://$hostPort"
        }.trimEnd('/')

        val afterScheme = withScheme.substringAfter("://")
        return if (afterScheme.contains('/')) withScheme else "$withScheme/nacos"
    }

    private fun obtainAccessToken(
        baseUrl: String,
        username: String,
        password: String,
        forceRefresh: Boolean,
        traceLog: MutableList<String>?
    ): String? {
        val tokKey = "$baseUrl|$username"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            tokenCache[tokKey]?.let { cached ->
                if (now < cached.expiresAtMs) {
                    traceLog?.add("[Nacos] 复用缓存 accessToken (user=$username)")
                    return cached.token
                }
            }
        }

        val form = FormBody.Builder()
            .add("username", username)
            .add("password", password)
            .build()
        val req = Request.Builder().url("$baseUrl/v1/auth/login").post(form).build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    traceLog?.add("[Nacos] 登录失败 HTTP ${resp.code} (user=$username, pwd=***)")
                    return@use null
                }
                val raw = resp.body?.string().orEmpty()
                val obj = JsonParser.parseString(raw).asJsonObject
                val token = obj.get("accessToken")?.asString
                if (token == null) {
                    traceLog?.add("[Nacos] 登录响应缺少 accessToken")
                    return@use null
                }
                val ttlSec = if (obj.has("tokenTtl") && obj.get("tokenTtl").isJsonPrimitive) {
                    obj.get("tokenTtl").asLong
                } else {
                    DEFAULT_TOKEN_TTL_MS / 1000L
                }
                val expAt = System.currentTimeMillis() + ((ttlSec - 60L).coerceAtLeast(60L) * 1000L)
                tokenCache[tokKey] = CachedNacosToken(token, expAt)
                traceLog?.add("[Nacos] 登录成功获取 accessToken (user=$username)")
                token
            }
        } catch (e: Exception) {
            circuitOpenUntil[baseUrl] = System.currentTimeMillis() + CIRCUIT_COOLDOWN_MS
            traceLog?.add("[Nacos] 登录连接异常，触发 5 分钟熔断: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun getSingleConfigText(
        baseUrl: String,
        dataId: String,
        group: String,
        namespace: String,
        accessToken: String?,
        traceLog: MutableList<String>?
    ): String? {
        val urlBuilder = StringBuilder("$baseUrl/v1/cs/configs")
        urlBuilder.append("?dataId=").append(urlEnc(dataId))
        urlBuilder.append("&group=").append(urlEnc(group.ifBlank { "DEFAULT_GROUP" }))
        val cleanNs = namespace.trim()
        if (cleanNs.isNotEmpty() && !cleanNs.equals("public", ignoreCase = true)) {
            urlBuilder.append("&tenant=").append(urlEnc(cleanNs))
        }
        if (!accessToken.isNullOrBlank()) {
            urlBuilder.append("&accessToken=").append(urlEnc(accessToken))
        }

        val req = Request.Builder().url(urlBuilder.toString()).get().build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string()
                if (!resp.isSuccessful) {
                    traceLog?.add("[Nacos] GET $dataId (ns=${cleanNs.ifEmpty { "public" }}, group=$group) -> HTTP ${resp.code}")
                    return@use null
                }
                if (bodyStr.isNullOrBlank()) {
                    traceLog?.add("[Nacos] GET $dataId -> HTTP 200 (内容为空)")
                    return@use null
                }
                bodyStr
            }
        } catch (e: Exception) {
            circuitOpenUntil[baseUrl] = System.currentTimeMillis() + CIRCUIT_COOLDOWN_MS
            traceLog?.add("[Nacos] GET $dataId 连接异常，触发熔断: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)
}
