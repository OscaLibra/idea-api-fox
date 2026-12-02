package com.apifox.idea.auth

import com.apifox.idea.model.OAuth2Config
import com.apifox.idea.model.OAuthGrantType
import com.google.gson.JsonParser
import com.intellij.ide.BrowserUtil
import com.sun.net.httpserver.HttpServer
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

data class OAuthTokenResult(
    val accessToken: String,
    val refreshToken: String?,
    val expiresInSeconds: Long
)

/**
 * 纯内网 OAuth 2.0 管理器：
 * 1. 支持 Authorization Code + PKCE（使用 127.0.0.1 本机回环端口捕获内网 SSO 回调）
 * 2. 支持 Client Credentials 与 Password 模式
 * 3. 支持收到 401 响应时静默刷新 Token
 */
object OAuth2AuthManager {

    fun obtainToken(
        config: OAuth2Config,
        envVariables: Map<String, String>,
        httpClient: OkHttpClient
    ): OAuthTokenResult {
        val tokenUrl = VariableInterpolator.interpolate(config.tokenUrl, envVariables)
        val authUrl = VariableInterpolator.interpolate(config.authUrl, envVariables)
        val clientId = VariableInterpolator.interpolate(config.clientId, envVariables)
        val clientSecret = VariableInterpolator.interpolate(config.clientSecret, envVariables)

        return when (config.grantType) {
            OAuthGrantType.CLIENT_CREDENTIALS -> {
                val form = FormBody.Builder()
                    .add("grant_type", "client_credentials")
                    .add("client_id", clientId)
                    .apply {
                        if (clientSecret.isNotBlank()) add("client_secret", clientSecret)
                        if (config.scope.isNotBlank()) add("scope", config.scope)
                    }
                    .build()
                exchangeToken(httpClient, tokenUrl, form)
            }

            OAuthGrantType.PASSWORD -> {
                val form = FormBody.Builder()
                    .add("grant_type", "password")
                    .add("client_id", clientId)
                    .add("username", VariableInterpolator.interpolate(config.username, envVariables))
                    .add("password", VariableInterpolator.interpolate(config.password, envVariables))
                    .apply {
                        if (clientSecret.isNotBlank()) add("client_secret", clientSecret)
                        if (config.scope.isNotBlank()) add("scope", config.scope)
                    }
                    .build()
                exchangeToken(httpClient, tokenUrl, form)
            }

            OAuthGrantType.AUTH_CODE_PKCE -> {
                executeAuthCodePkceFlow(httpClient, authUrl, tokenUrl, clientId, clientSecret, config)
            }
        }
    }

    fun refreshToken(
        config: OAuth2Config,
        envVariables: Map<String, String>,
        httpClient: OkHttpClient
    ): OAuthTokenResult? {
        if (config.refreshToken.isBlank()) return null
        val tokenUrl = VariableInterpolator.interpolate(config.tokenUrl, envVariables)
        val clientId = VariableInterpolator.interpolate(config.clientId, envVariables)
        val clientSecret = VariableInterpolator.interpolate(config.clientSecret, envVariables)

        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", config.refreshToken)
            .add("client_id", clientId)
            .apply { if (clientSecret.isNotBlank()) add("client_secret", clientSecret) }
            .build()
        return runCatching { exchangeToken(httpClient, tokenUrl, form) }.getOrNull()
    }

    private fun executeAuthCodePkceFlow(
        httpClient: OkHttpClient,
        authUrl: String,
        tokenUrl: String,
        clientId: String,
        clientSecret: String,
        config: OAuth2Config
    ): OAuthTokenResult {
        val verifierBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val codeVerifier = Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes)
        val challengeHash = MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
        val codeChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeHash)

        val codeFuture = CompletableFuture<String>()
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = HttpServer.create(InetSocketAddress(loopback, config.callbackPort.coerceAtLeast(0)), 0)
        val actualPort = server.address.port
        val redirectUri = "http://127.0.0.1:$actualPort/oauth2/callback"

        server.createContext("/oauth2/callback") { exchange ->
            val query = exchange.requestURI.rawQuery.orEmpty()
            val params = query.split('&').mapNotNull { kv ->
                val idx = kv.indexOf('=')
                if (idx > 0) {
                    URLDecoder.decode(kv.substring(0, idx), StandardCharsets.UTF_8) to
                        URLDecoder.decode(kv.substring(idx + 1), StandardCharsets.UTF_8)
                } else null
            }.toMap()

            val html = """
                <html><body style="font-family:sans-serif;padding:24px;">
                <h3>IdeaApiFox 内网 OAuth 2.0 授权回调已完成</h3>
                <p>授权码已成功传回 IDE 插件，您可以安全关闭此浏览器页面。</p>
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)

            exchange.responseHeaders.add("Content-Type", "text/html; charset=UTF-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }

            val code = params["code"]
            if (!code.isNullOrBlank()) {
                codeFuture.complete(code)
            } else {
                codeFuture.completeExceptionally(IllegalStateException("回调缺少 code 参数: ${params["error"] ?: query}"))
            }
        }
        server.start()

        try {
            val sep = if (authUrl.contains("?")) "&" else "?"
            val fullAuthUrl = buildString {
                append(authUrl).append(sep)
                append("response_type=code")
                append("&client_id=").append(urlEnc(clientId))
                append("&redirect_uri=").append(urlEnc(redirectUri))
                if (config.scope.isNotBlank()) append("&scope=").append(urlEnc(config.scope))
                append("&code_challenge=").append(urlEnc(codeChallenge))
                append("&code_challenge_method=S256")
            }
            BrowserUtil.browse(fullAuthUrl)
            val code = codeFuture.get(120, TimeUnit.SECONDS)

            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", redirectUri)
                .add("client_id", clientId)
                .add("code_verifier", codeVerifier)
                .apply { if (clientSecret.isNotBlank()) add("client_secret", clientSecret) }
                .build()
            return exchangeToken(httpClient, tokenUrl, form)
        } finally {
            server.stop(0)
        }
    }

    private fun exchangeToken(httpClient: OkHttpClient, tokenUrl: String, formBody: FormBody): OAuthTokenResult {
        val req = Request.Builder().url(tokenUrl).post(formBody).build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OAuth2 Token 接口返回 ${resp.code}: $raw")
            }
            val json = JsonParser.parseString(raw).asJsonObject
            val accessToken = json.get("access_token")?.asString
                ?: throw IllegalStateException("响应缺少 access_token: $raw")
            val refreshToken = if (json.has("refresh_token") && !json.get("refresh_token").isJsonNull) {
                json.get("refresh_token").asString
            } else null
            val expiresIn = if (json.has("expires_in") && json.get("expires_in").isJsonPrimitive) {
                json.get("expires_in").asLong
            } else 3600L
            return OAuthTokenResult(accessToken, refreshToken, expiresIn)
        }
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)
}
