package com.apifox.idea.model

enum class AuthScope(val label: String) {
    SINGLE_OVERRIDE("当前单接口覆盖"),
    INHERIT_GROUP("继承模块/分组默认鉴权"),
    INHERIT_GLOBAL("继承项目全局鉴权")
}

enum class AuthMode(val label: String) {
    NONE("无需鉴权 (No Auth)"),
    BEARER("JWT Bearer Token"),
    SIGNATURE("自定义接口签名 (网关防篡改)"),
    OAUTH2("OAuth 2.0 (纯内网本机回调)"),
    COOKIE("Cookie / Session 自动会话")
}

enum class SignatureSubMode(val label: String) {
    TEMPLATE("免代码可视化模板"),
    GROOVY("Groovy 前置加签脚本沙箱")
}

enum class DigestAlgo(val label: String) {
    HMAC_SHA256("HMAC-SHA256"),
    MD5_UPPER("MD5 (大写)"),
    MD5_LOWER("MD5 (小写)"),
    SHA256("SHA-256")
}

enum class TimestampUnit(val label: String) {
    MILLIS("毫秒 (13位)"),
    SECONDS("秒 (10位)")
}

enum class SignatureTargetLocation(val label: String) {
    HEADER("注入 Header"),
    QUERY("注入 Query")
}

data class SignatureTemplateConfig(
    var appKey: String = "client-app-01",
    var appSecret: String = "{{appSecret}}",
    var appKeyField: String = "X-App-Key",
    var timestampField: String = "X-Timestamp",
    var nonceField: String = "X-Nonce",
    var signField: String = "X-Sign",
    var timestampUnit: TimestampUnit = TimestampUnit.MILLIS,
    var digestAlgo: DigestAlgo = DigestAlgo.HMAC_SHA256,
    var targetLocation: SignatureTargetLocation = SignatureTargetLocation.HEADER,
    var includeQuerySorted: Boolean = true,
    var includeBody: Boolean = true,
    var includeHeaders: Boolean = false
) {
    fun normalizeNulls(): SignatureTemplateConfig = SignatureTemplateConfig(
        appKey = safeStr(appKey, "client-app-01"),
        appSecret = safeStr(appSecret, "{{appSecret}}"),
        appKeyField = safeStr(appKeyField, "X-App-Key"),
        timestampField = safeStr(timestampField, "X-Timestamp"),
        nonceField = safeStr(nonceField, "X-Nonce"),
        signField = safeStr(signField, "X-Sign"),
        timestampUnit = safeVal(timestampUnit, TimestampUnit.MILLIS),
        digestAlgo = safeVal(digestAlgo, DigestAlgo.HMAC_SHA256),
        targetLocation = safeVal(targetLocation, SignatureTargetLocation.HEADER),
        includeQuerySorted = includeQuerySorted,
        includeBody = includeBody,
        includeHeaders = includeHeaders
    )
}

enum class OAuthGrantType(val label: String) {
    AUTH_CODE_PKCE("Authorization Code + PKCE"),
    CLIENT_CREDENTIALS("Client Credentials (客户端凭证)"),
    PASSWORD("Password Credentials (密码模式)")
}

data class OAuth2Config(
    var grantType: OAuthGrantType = OAuthGrantType.AUTH_CODE_PKCE,
    var authUrl: String = "https://127.0.0.1:9000/oauth2/authorize",
    var tokenUrl: String = "https://127.0.0.1:9000/oauth2/token",
    var clientId: String = "idea-api-fox-dev",
    var clientSecret: String = "",
    var scope: String = "read write",
    var username: String = "",
    var password: String = "",
    var callbackPort: Int = 54321,
    var accessToken: String = "",
    var refreshToken: String = "",
    var expiresAtEpochMs: Long = 0L,
    var autoRefreshOn401: Boolean = true
) {
    fun normalizeNulls(): OAuth2Config = OAuth2Config(
        grantType = safeVal(grantType, OAuthGrantType.AUTH_CODE_PKCE),
        authUrl = safeStr(authUrl, "https://127.0.0.1:9000/oauth2/authorize"),
        tokenUrl = safeStr(tokenUrl, "https://127.0.0.1:9000/oauth2/token"),
        clientId = safeStr(clientId, "idea-api-fox-dev"),
        clientSecret = safeStr(clientSecret),
        scope = safeStr(scope, "read write"),
        username = safeStr(username),
        password = safeStr(password),
        callbackPort = callbackPort,
        accessToken = safeStr(accessToken),
        refreshToken = safeStr(refreshToken),
        expiresAtEpochMs = expiresAtEpochMs,
        autoRefreshOn401 = autoRefreshOn401
    )
}

data class AuthConfig(
    var scope: AuthScope = AuthScope.SINGLE_OVERRIDE,
    var mode: AuthMode = AuthMode.NONE,
    var bearerToken: String = "{{access_token}}",
    var bearerHeaderName: String = "Authorization",
    var bearerPrefix: String = "Bearer ",
    var signatureSubMode: SignatureSubMode = SignatureSubMode.TEMPLATE,
    var signatureTemplate: SignatureTemplateConfig = SignatureTemplateConfig(),
    var groovyScript: String = DEFAULT_GROOVY_SCRIPT,
    var oauth2: OAuth2Config = OAuth2Config()
) {
    fun normalizeNulls(): AuthConfig = deepCopy()

    fun deepCopy(): AuthConfig = AuthConfig(
        scope = safeVal(scope, AuthScope.SINGLE_OVERRIDE),
        mode = safeVal(mode, AuthMode.NONE),
        bearerToken = safeStr(bearerToken, "{{access_token}}"),
        bearerHeaderName = safeStr(bearerHeaderName, "Authorization"),
        bearerPrefix = safeStr(bearerPrefix, "Bearer "),
        signatureSubMode = safeVal(signatureSubMode, SignatureSubMode.TEMPLATE),
        signatureTemplate = (signatureTemplate as SignatureTemplateConfig?)?.normalizeNulls()
            ?: SignatureTemplateConfig(),
        groovyScript = safeStr(groovyScript, DEFAULT_GROOVY_SCRIPT),
        oauth2 = (oauth2 as OAuth2Config?)?.normalizeNulls() ?: OAuth2Config()
    )

    companion object {
        const val DEFAULT_GROOVY_SCRIPT = """// 内置工具: pm (method/path/url/headers/queryParams/body/env), crypto (md5/sha256/hmacSha256/aesEncrypt/rsaSign/sm3)
String ts = String.valueOf(System.currentTimeMillis())
String raw = pm.method + "|" + pm.path + "|" + ts + "|" + (pm.body ?: "")
String secret = pm.env.get("appSecret") ?: "demo_secret"
String sign = crypto.sm3(raw + secret)
pm.headers.put("X-Timestamp", ts)
pm.headers.put("X-SM3-Sign", sign)"""
    }
}

data class CookieItem(
    var enabled: Boolean = true,
    var name: String = "",
    var value: String = "",
    var domain: String = "127.0.0.1",
    var path: String = "/",
    var httpOnly: Boolean = false,
    var secure: Boolean = false,
    var expiresAt: Long = Long.MAX_VALUE
) {
    fun normalizeNulls(): CookieItem = CookieItem(
        enabled = enabled,
        name = safeStr(name),
        value = safeStr(value),
        domain = safeStr(domain, "127.0.0.1"),
        path = safeStr(path, "/"),
        httpOnly = httpOnly,
        secure = secure,
        expiresAt = expiresAt
    )
}
