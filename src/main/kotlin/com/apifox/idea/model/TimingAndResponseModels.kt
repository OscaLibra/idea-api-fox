package com.apifox.idea.model

data class WaterfallStage(
    val index: Int = 0,
    val name: String = "",
    val durationMs: Double = 0.0,
    val offsetMs: Double = 0.0,
    val colorHex: String = "#3574F0",
    val note: String = "",
    val highlight: Boolean = false
) {
    fun normalizeNulls(): WaterfallStage = WaterfallStage(
        index = index,
        name = safeStr(name),
        durationMs = durationMs,
        offsetMs = offsetMs,
        colorHex = safeStr(colorHex, "#3574F0"),
        note = safeStr(note),
        highlight = highlight
    )
}

data class RequestTimingSnapshot(
    val totalMs: Double = 0.0,
    val stages: List<WaterfallStage> = emptyList(),
    val connectionReused: Boolean = false,
    val tlsProtocol: String? = null,
    val cipherSuite: String? = null,
    val remoteAddress: String? = null,
    val failedStage: String? = null,
    val errorMessage: String? = null
) {
    fun normalizeNulls(): RequestTimingSnapshot = RequestTimingSnapshot(
        totalMs = totalMs,
        stages = safeMutableList(stages) { it.normalizeNulls() },
        connectionReused = connectionReused,
        tlsProtocol = tlsProtocol,
        cipherSuite = cipherSuite,
        remoteAddress = remoteAddress,
        failedStage = failedStage,
        errorMessage = errorMessage
    )
}

data class ApiResponseModel(
    val statusCode: Int,
    val statusText: String,
    val timing: RequestTimingSnapshot,
    val headers: List<Pair<String, String>> = emptyList(),
    val capturedCookies: List<CookieItem> = emptyList(),
    val bodyBytes: ByteArray = ByteArray(0),
    val bodyText: String = "",
    val contentType: String = "application/json",
    val sizeBytes: Long = 0L,
    val errorMessage: String? = null
) {
    fun isImage(): Boolean = contentType.lowercase().startsWith("image/")

    fun isBinaryDownload(): Boolean {
        val ct = contentType.lowercase()
        return ct.contains("octet-stream") ||
            ct.contains("pdf") ||
            ct.contains("excel") ||
            ct.contains("spreadsheetml") ||
            ct.contains("zip")
    }
}

data class EnvProfile(
    var id: String = "local",
    var name: String = "本地开发 (直连)",
    var variables: MutableMap<String, String> = linkedMapOf(
        "baseUrl" to "http://127.0.0.1:8080",
        "access_token" to "",
        "appSecret" to "dev_secret_2026"
    )
) {
    fun normalizeNulls(): EnvProfile = EnvProfile(
        id = safeStr(id, "local"),
        name = safeStr(name, "本地开发 (直连)"),
        variables = safeMutableStringMap(variables)
    )
}

enum class ProxyMode(val label: String) {
    NO_PROXY("直连模式 (No Proxy - 推荐)"),
    HTTP("手动内网 HTTP 代理"),
    SOCKS("手动内网 SOCKS5 代理")
}

data class OfflineNetworkSettings(
    var proxyMode: ProxyMode = ProxyMode.NO_PROXY,
    var proxyHost: String = "127.0.0.1",
    var proxyPort: Int = 8888,
    var ignoreSslVerify: Boolean = true,
    var disableReverseDns: Boolean = true,
    var connectTimeoutMs: Long = 10000L,
    var readTimeoutMs: Long = 30000L,
    var writeTimeoutMs: Long = 30000L,
    var disableReadTimeoutInDebug: Boolean = true
) {
    fun normalizeNulls(): OfflineNetworkSettings = OfflineNetworkSettings(
        proxyMode = safeVal(proxyMode, ProxyMode.NO_PROXY),
        proxyHost = safeStr(proxyHost, "127.0.0.1"),
        proxyPort = proxyPort,
        ignoreSslVerify = ignoreSslVerify,
        disableReverseDns = disableReverseDns,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        writeTimeoutMs = writeTimeoutMs,
        disableReadTimeoutInDebug = disableReadTimeoutInDebug
    )
}

data class HistoryResponseSnapshot(
    var statusCode: Int = 0,
    var statusText: String = "",
    var timing: RequestTimingSnapshot = RequestTimingSnapshot(0.0, emptyList()),
    var headers: List<Pair<String, String>> = emptyList(),
    var capturedCookies: List<CookieItem> = emptyList(),
    var bodyText: String = "",
    var contentType: String = "application/json",
    var sizeBytes: Long = 0L,
    var errorMessage: String? = null
) {
    fun normalizeNulls(): HistoryResponseSnapshot {
        val safeHeaders = mutableListOf<Pair<String, String>>()
        @Suppress("UNCHECKED_CAST")
        val rawHeaders = headers as List<Pair<String?, String?>?>?
        if (rawHeaders != null) {
            for (h in rawHeaders) {
                if (h != null) {
                    safeHeaders.add(safeStr(h.first) to safeStr(h.second))
                }
            }
        }
        return HistoryResponseSnapshot(
            statusCode = statusCode,
            statusText = safeStr(statusText),
            timing = (timing as RequestTimingSnapshot?)?.normalizeNulls() ?: RequestTimingSnapshot(0.0, emptyList()),
            headers = safeHeaders,
            capturedCookies = safeMutableList(capturedCookies) { it.normalizeNulls() },
            bodyText = safeStr(bodyText),
            contentType = safeStr(contentType, "application/json"),
            sizeBytes = sizeBytes,
            errorMessage = errorMessage
        )
    }

    fun toApiResponseModel(): ApiResponseModel {
        val norm = normalizeNulls()
        return ApiResponseModel(
            statusCode = norm.statusCode,
            statusText = norm.statusText,
            timing = norm.timing,
            headers = norm.headers,
            capturedCookies = norm.capturedCookies,
            bodyBytes = norm.bodyText.toByteArray(Charsets.UTF_8),
            bodyText = norm.bodyText,
            contentType = norm.contentType,
            sizeBytes = norm.sizeBytes,
            errorMessage = norm.errorMessage
        )
    }
}

data class HistoryRecord(
    var timestamp: String = "",
    var method: String = "GET",
    var url: String = "",
    var statusText: String = "",
    var totalMs: Double = 0.0,
    var endpointId: String? = null,
    var activeEnvId: String? = null,
    var envName: String? = null,
    var resolvedUrl: String? = null,
    var requestSnapshot: ApiEndpointModel? = null,
    var responseSnapshot: HistoryResponseSnapshot? = null
) {
    fun normalizeNulls(): HistoryRecord = HistoryRecord(
        timestamp = safeStr(timestamp),
        method = safeStr(method, "GET"),
        url = safeStr(url),
        statusText = safeStr(statusText),
        totalMs = totalMs,
        endpointId = endpointId,
        activeEnvId = activeEnvId,
        envName = envName,
        resolvedUrl = resolvedUrl,
        requestSnapshot = requestSnapshot?.normalizeNulls(),
        responseSnapshot = responseSnapshot?.normalizeNulls()
    )
}
