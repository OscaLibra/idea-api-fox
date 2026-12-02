package com.apifox.idea.network

import com.apifox.idea.auth.*
import com.apifox.idea.model.*
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 核心 HTTP 执行引擎：
 * 串联环境变量替换 -> 鉴权管线 -> OkHttp 异步发包 -> 7 阶段计时采集 -> OAuth2 401 自动续期重放 -> 后置变量提取。
 */
@Service(Service.Level.PROJECT)
class HttpExecutorService(private val project: Project) {

    private val sharedConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    fun executeAsync(endpoint: ApiEndpointModel): CompletableFuture<ApiResponseModel> {
        return CompletableFuture.supplyAsync {
            executeBlocking(endpoint)
        }
    }

    fun executeBlocking(endpoint: ApiEndpointModel): ApiResponseModel {
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val env = settings.getCurrentEnv()
        val cookieJar = EnvironmentCookieJar(settings)
        val baseClient = buildOkHttpClient(settings.networkSettings, cookieJar)

        val resolvedAuth = settings.resolveAuthForEndpoint(endpoint.authConfig)
        val inheritGlobal = endpoint.authConfig.scope != AuthScope.SINGLE_OVERRIDE
        var finalResp = executeSingleAttempt(endpoint, resolvedAuth, inheritGlobal, env, settings, baseClient, cookieJar)

        // 若启用了 OAuth 2.0 401 自动刷新且存在 refresh_token，自动静默续期并重发一次请求
        if (finalResp.statusCode == 401 &&
            resolvedAuth.mode == AuthMode.OAUTH2 &&
            resolvedAuth.oauth2.autoRefreshOn401 &&
            resolvedAuth.oauth2.refreshToken.isNotBlank()
        ) {
            val refreshed = OAuth2AuthManager.refreshToken(resolvedAuth.oauth2, env.variables, baseClient)
            if (refreshed != null) {
                resolvedAuth.oauth2.accessToken = refreshed.accessToken
                if (!refreshed.refreshToken.isNullOrBlank()) {
                    resolvedAuth.oauth2.refreshToken = refreshed.refreshToken
                }
                resolvedAuth.oauth2.expiresAtEpochMs = System.currentTimeMillis() + refreshed.expiresInSeconds * 1000L
                if (inheritGlobal) {
                    syncOAuthTokenToGlobal(settings, resolvedAuth.oauth2)
                }
                finalResp = executeSingleAttempt(endpoint, resolvedAuth, inheritGlobal, env, settings, baseClient, cookieJar)
            }
        }

        // 完整记录请求与响应历史快照（支持全量回溯，并对超大响应体做安全截断）
        val nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
        val resolvedUrlPreview = VariableInterpolator.interpolate(endpoint.url.trim(), env.variables)
        val maxBodyChars = 128_000
        val snapshotBodyText = if (finalResp.bodyText.length > maxBodyChars) {
            finalResp.bodyText.take(maxBodyChars) + "\n... [历史快照已截断，原始大小 ${finalResp.sizeBytes} bytes]"
        } else {
            finalResp.bodyText
        }
        val statusDisplay = if (finalResp.statusCode > 0) {
            "${finalResp.statusCode} ${finalResp.statusText}"
        } else {
            "0 ${finalResp.statusText.ifBlank { "请求异常" }}"
        }

        settings.historyRecords.add(
            0,
            HistoryRecord(
                timestamp = nowStr,
                method = endpoint.method.name,
                url = endpoint.url,
                statusText = statusDisplay,
                totalMs = finalResp.timing.totalMs,
                endpointId = endpoint.endpointId,
                activeEnvId = env.id,
                envName = env.name,
                resolvedUrl = resolvedUrlPreview,
                requestSnapshot = endpoint.deepCopy(),
                responseSnapshot = HistoryResponseSnapshot(
                    statusCode = finalResp.statusCode,
                    statusText = finalResp.statusText,
                    timing = finalResp.timing,
                    headers = finalResp.headers.map { it.first to it.second },
                    capturedCookies = finalResp.capturedCookies.map { it.copy() },
                    bodyText = snapshotBodyText,
                    contentType = finalResp.contentType,
                    sizeBytes = finalResp.sizeBytes,
                    errorMessage = finalResp.errorMessage
                )
            )
        )
        if (settings.historyRecords.size > 80) {
            settings.historyRecords.removeAt(settings.historyRecords.lastIndex)
        }
        return finalResp
    }

    private fun executeSingleAttempt(
        endpoint: ApiEndpointModel,
        auth: AuthConfig,
        inheritGlobal: Boolean,
        env: EnvProfile,
        settings: IdeaApiFoxSettingsState,
        baseClient: OkHttpClient,
        cookieJar: EnvironmentCookieJar
    ): ApiResponseModel {
        val prepareStart = System.nanoTime()
        var prepareNote = "环境变量插值完成"
        var timingListener: TimingEventListener? = null

        return try {
            val envVars = env.variables

            // 1. 解析 URL 与 Path 占位符替换
            var rawUrl = VariableInterpolator.interpolate(endpoint.url.trim(), envVars)
            for (pathParam in endpoint.pathParams) {
                if (!pathParam.enabled) continue
                val valStr = VariableInterpolator.interpolate(pathParam.value, envVars)
                rawUrl = rawUrl.replace("{${pathParam.name}}", valStr)
            }
            if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) {
                rawUrl = "http://$rawUrl"
            }

            val parsedHttpUrl = rawUrl.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("无法解析的请求地址: $rawUrl")

            // 2. 组装 Query、Headers、Body 到可变上下文，供鉴权/加签读取与改写
            val queryMap = linkedMapOf<String, String>()
            for (q in endpoint.queryParams) {
                if (q.enabled && q.name.isNotBlank()) {
                    queryMap[q.name] = VariableInterpolator.interpolate(q.value, envVars)
                }
            }

            val headerMap = linkedMapOf<String, String>()
            for (h in endpoint.headers) {
                if (h.enabled && h.name.isNotBlank()) {
                    headerMap[h.name] = VariableInterpolator.interpolate(h.value, envVars)
                }
            }

            val rawBodyText = when (endpoint.bodyMode) {
                BodyMode.JSON -> VariableInterpolator.interpolate(endpoint.jsonBody, envVars)
                BodyMode.RAW -> VariableInterpolator.interpolate(endpoint.rawBody, envVars)
                else -> ""
            }

            val ctx = MutableRequestContext(
                method = endpoint.method.name,
                url = parsedHttpUrl.toString(),
                queryParams = queryMap,
                headers = headerMap,
                body = rawBodyText,
                env = envVars
            )

            // 3. 应用四大鉴权管线
            when (auth.mode) {
                AuthMode.NONE -> prepareNote = "变量插值完成 (免鉴权)"
                AuthMode.BEARER -> {
                    val tok = VariableInterpolator.interpolate(auth.bearerToken, envVars).trim()
                    if (tok.isNotEmpty()) {
                        val hName = auth.bearerHeaderName.ifBlank { "Authorization" }
                        ctx.headers[hName] = "${auth.bearerPrefix}$tok"
                    }
                    prepareNote = "变量插值 + JWT Bearer 注入"
                }
                AuthMode.SIGNATURE -> {
                    SignatureAuthProcessor.apply(auth, ctx)
                    prepareNote = "变量插值 + ${auth.signatureSubMode.label}加签"
                }
                AuthMode.OAUTH2 -> {
                    var tok = auth.oauth2.accessToken
                    if (tok.isBlank() || (auth.oauth2.expiresAtEpochMs in 1..System.currentTimeMillis())) {
                        val obtained = OAuth2AuthManager.obtainToken(auth.oauth2, envVars, baseClient)
                        tok = obtained.accessToken
                        auth.oauth2.accessToken = tok
                        if (!obtained.refreshToken.isNullOrBlank()) auth.oauth2.refreshToken = obtained.refreshToken
                        auth.oauth2.expiresAtEpochMs = System.currentTimeMillis() + obtained.expiresInSeconds * 1000L
                        if (inheritGlobal) {
                            syncOAuthTokenToGlobal(settings, auth.oauth2)
                        }
                    }
                    ctx.headers["Authorization"] = "Bearer $tok"
                    prepareNote = "变量插值 + OAuth 2.0 令牌注入"
                }
                AuthMode.COOKIE -> {
                    prepareNote = "变量插值 + Cookie 会话自动携带"
                }
            }

            // 4. 构建最终 OkHttp Request
            val urlBuilder = parsedHttpUrl.newBuilder()
            ctx.queryParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }

            val requestBody: RequestBody? = buildOkHttpRequestBody(endpoint, ctx, envVars)
            val reqBuilder = Request.Builder().url(urlBuilder.build())
            ctx.headers.forEach { (k, v) ->
                // Multipart 请求的 boundary 由 OkHttp 自动生成 Content-Type，避免外部写死冲突
                if (!(endpoint.bodyMode == BodyMode.FORM_DATA && k.equals("Content-Type", ignoreCase = true))) {
                    reqBuilder.header(k, v)
                }
            }

            val methodUpper = ctx.method.uppercase()
            when {
                methodUpper in setOf("GET", "HEAD") -> reqBuilder.method(methodUpper, null)
                methodUpper in setOf("POST", "PUT", "PATCH") -> reqBuilder.method(
                    methodUpper,
                    requestBody ?: ByteArray(0).toRequestBody(null)
                )
                else -> reqBuilder.method(methodUpper, requestBody)
            }

            val prepareEnd = System.nanoTime()
            val activeListener = TimingEventListener(prepareStart, prepareEnd, prepareNote)
            timingListener = activeListener

            val timedClient = baseClient.newBuilder()
                .eventListener(activeListener)
                .build()

            timedClient.newCall(reqBuilder.build()).execute().use { resp ->
                val respBytes = resp.body?.bytes() ?: ByteArray(0)
                val ct = resp.header("Content-Type") ?: "application/octet-stream"
                val respHeaders = resp.headers.toMultimap().flatMap { (k, vals) -> vals.map { k to it } }
                val capturedCookies = cookieJar.consumeLastCaptured()
                val textBody = if (isTextLikeContentType(ct)) {
                    String(respBytes, Charsets.UTF_8)
                } else {
                    "[二进制响应内容，类型: $ct，大小: ${respBytes.size} bytes]"
                }

                // 执行后置提取规则（如登录接口提取 accessToken 写入环境变量）
                if (endpoint.extractRules.isNotEmpty() && isTextLikeContentType(ct)) {
                    ResponseExtractor.extractAndApply(endpoint.extractRules, textBody, respHeaders, env.variables)
                }

                ApiResponseModel(
                    statusCode = resp.code,
                    statusText = resp.message.ifBlank { "OK" },
                    timing = activeListener.buildSnapshot(),
                    headers = respHeaders,
                    capturedCookies = capturedCookies,
                    bodyBytes = respBytes,
                    bodyText = textBody,
                    contentType = ct,
                    sizeBytes = respBytes.size.toLong()
                )
            }
        } catch (e: Exception) {
            val endNano = System.nanoTime()
            val snapshot = timingListener?.buildSnapshot() ?: TimingEventListener(prepareStart, endNano, prepareNote).buildSnapshot().copy(
                failedStage = "1. 前置准备 / 请求构建",
                errorMessage = "${e.javaClass.simpleName}: ${e.message}"
            )
            ApiResponseModel(
                statusCode = 0,
                statusText = e.javaClass.simpleName,
                timing = snapshot,
                bodyText = "请求执行失败：${e.message ?: e.toString()}",
                errorMessage = e.message ?: e.toString()
            )
        }
    }

    private fun buildOkHttpRequestBody(
        endpoint: ApiEndpointModel,
        ctx: MutableRequestContext,
        envVars: Map<String, String>
    ): RequestBody? {
        return when (endpoint.bodyMode) {
            BodyMode.NONE -> null
            BodyMode.JSON -> ctx.body.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
            BodyMode.RAW -> {
                val ct = ctx.headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
                    ?: "text/plain; charset=utf-8"
                ctx.body.toRequestBody(ct.toMediaTypeOrNull())
            }
            BodyMode.URL_ENCODED -> {
                val fb = FormBody.Builder()
                for (item in endpoint.formData) {
                    if (item.enabled && item.name.isNotBlank()) {
                        fb.add(item.name, VariableInterpolator.interpolate(item.value, envVars))
                    }
                }
                fb.build()
            }
            BodyMode.FORM_DATA -> {
                val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                var hasPart = false
                for (item in endpoint.formData) {
                    if (!item.enabled || item.name.isBlank()) continue
                    hasPart = true
                    if (item.fieldType == FormFieldType.FILE) {
                        val file = File(item.value.trim())
                        if (file.exists() && file.isFile) {
                            mb.addFormDataPart(
                                item.name,
                                file.name,
                                file.asRequestBody("application/octet-stream".toMediaTypeOrNull())
                            )
                        } else {
                            throw IOException("上传文件不存在: ${item.value}")
                        }
                    } else {
                        mb.addFormDataPart(item.name, VariableInterpolator.interpolate(item.value, envVars))
                    }
                }
                if (!hasPart) {
                    mb.addFormDataPart("_empty", "")
                }
                mb.build()
            }
        }
    }

    fun buildOkHttpClient(netSettings: OfflineNetworkSettings, cookieJar: CookieJar): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .cookieJar(cookieJar)
            .connectTimeout(netSettings.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(netSettings.readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(netSettings.writeTimeoutMs, TimeUnit.MILLISECONDS)

        val proxy = when (netSettings.proxyMode) {
            ProxyMode.NO_PROXY -> Proxy.NO_PROXY
            ProxyMode.HTTP -> Proxy(Proxy.Type.HTTP, InetSocketAddress(netSettings.proxyHost, netSettings.proxyPort))
            ProxyMode.SOCKS -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(netSettings.proxyHost, netSettings.proxyPort))
        }
        builder.proxy(proxy)

        if (netSettings.ignoreSslVerify) {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            builder.sslSocketFactory(sslCtx.socketFactory, trustAll)
            builder.hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    private fun syncOAuthTokenToGlobal(settings: IdeaApiFoxSettingsState, source: OAuth2Config) {
        settings.globalAuth.oauth2.accessToken = source.accessToken
        settings.globalAuth.oauth2.refreshToken = source.refreshToken
        settings.globalAuth.oauth2.expiresAtEpochMs = source.expiresAtEpochMs
        settings.persistSecretsToVault()
    }

    private fun isTextLikeContentType(ct: String): Boolean {
        val lower = ct.lowercase()
        return lower.contains("json") ||
            lower.contains("text") ||
            lower.contains("xml") ||
            lower.contains("javascript") ||
            lower.contains("html") ||
            lower.contains("x-www-form-urlencoded")
    }

    companion object {
        fun getInstance(project: Project): HttpExecutorService {
            return project.getService(HttpExecutorService::class.java)
        }
    }
}
