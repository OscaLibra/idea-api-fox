package com.apifox.idea.model

internal fun safeStr(v: String?, default: String = ""): String = v ?: default

internal fun <T> safeVal(v: T?, default: T): T = v ?: default

internal inline fun <T> safeMutableList(v: List<T>?, mapper: (T) -> T): MutableList<T> {
    if (v == null) return mutableListOf()
    val out = ArrayList<T>(v.size)
    for (item in v) {
        if (item != null) out.add(mapper(item))
    }
    return out
}

internal fun safeMutableStringMap(v: Map<*, *>?): MutableMap<String, String> {
    if (v == null) return linkedMapOf()
    val out = linkedMapOf<String, String>()
    for ((k, value) in v) {
        if (k is String && value is String) {
            out[k] = value
        }
    }
    return out
}

enum class HttpMethodType(val displayName: String) {
    GET("GET"),
    POST("POST"),
    PUT("PUT"),
    DELETE("DELETE"),
    PATCH("PATCH"),
    HEAD("HEAD"),
    OPTIONS("OPTIONS");

    companion object {
        fun fromString(raw: String?): HttpMethodType {
            return entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: GET
        }
    }
}

enum class ParamLocation {
    PATH,
    QUERY
}

data class ParamItem(
    var enabled: Boolean = true,
    var name: String = "",
    var value: String = "",
    var javaType: String = "String",
    var required: Boolean = false,
    var description: String = "",
    var location: ParamLocation = ParamLocation.QUERY
) {
    fun normalizeNulls(): ParamItem = ParamItem(
        enabled = enabled,
        name = safeStr(name),
        value = safeStr(value),
        javaType = safeStr(javaType, "String"),
        required = required,
        description = safeStr(description),
        location = safeVal(location, ParamLocation.QUERY)
    )
}

data class HeaderItem(
    var enabled: Boolean = true,
    var name: String = "",
    var value: String = "",
    var description: String = ""
) {
    fun normalizeNulls(): HeaderItem = HeaderItem(
        enabled = enabled,
        name = safeStr(name),
        value = safeStr(value),
        description = safeStr(description)
    )
}

enum class FormFieldType(val label: String) {
    TEXT("Text"),
    FILE("File")
}

data class FormFieldItem(
    var enabled: Boolean = true,
    var name: String = "",
    var fieldType: FormFieldType = FormFieldType.TEXT,
    var value: String = "",
    var description: String = ""
) {
    fun normalizeNulls(): FormFieldItem = FormFieldItem(
        enabled = enabled,
        name = safeStr(name),
        fieldType = safeVal(fieldType, FormFieldType.TEXT),
        value = safeStr(value),
        description = safeStr(description)
    )
}

enum class BodyMode(val label: String) {
    NONE("none"),
    FORM_DATA("form-data"),
    URL_ENCODED("x-www-form-urlencoded"),
    JSON("json"),
    RAW("raw");

    companion object {
        fun fromLabel(label: String?): BodyMode {
            return entries.firstOrNull {
                it.label.equals(label, ignoreCase = true) || it.name.equals(label, ignoreCase = true)
            } ?: NONE
        }
    }
}

enum class ExtractSource(val label: String) {
    JSON_BODY("Body (JSONPath)"),
    HEADER("Response Header")
}

data class ExtractRule(
    var enabled: Boolean = true,
    var source: ExtractSource = ExtractSource.JSON_BODY,
    var expression: String = "$.data.accessToken",
    var targetVar: String = "access_token"
) {
    fun normalizeNulls(): ExtractRule = ExtractRule(
        enabled = enabled,
        source = safeVal(source, ExtractSource.JSON_BODY),
        expression = safeStr(expression, "$.data.accessToken"),
        targetVar = safeStr(targetVar, "access_token")
    )
}

enum class UrlOriginType(val label: String) {
    RUNTIME_PROCESS("运行态实例"),
    REMOTE_NACOS("远程 Nacos"),
    RUN_CONFIG_ARGS("启动配置参数"),
    LOCAL_CONFIG_FILE("本地配置文件"),
    OPEN_FEIGN("Feign 服务变量"),
    FALLBACK_ENV("默认环境变量")
}

data class EndpointQuickSummary(
    val framework: String = "Manual",
    val method: HttpMethodType = HttpMethodType.GET,
    val path: String = "",
    val displayTitle: String = ""
)

data class ApiEndpointModel(
    val endpointId: String = "",
    var title: String = "",
    val framework: String = "Manual",
    val sourceFile: String = "",
    val classQualifiedName: String = "",
    val methodName: String = "",
    var moduleName: String = "",
    var method: HttpMethodType = HttpMethodType.GET,
    var url: String = "",
    var originType: UrlOriginType? = UrlOriginType.FALLBACK_ENV,
    var originSourceName: String? = "{{baseUrl}}",
    var originDetailTooltip: String? = "未探测到特定端口与上下文配置，使用环境变量 {{baseUrl}}",
    var originTraceLog: String? = "",
    var detectedServerPort: Int? = null,
    var detectedContextPath: String? = "",
    val pathParams: MutableList<ParamItem> = mutableListOf(),
    val queryParams: MutableList<ParamItem> = mutableListOf(),
    val headers: MutableList<HeaderItem> = mutableListOf(),
    var bodyMode: BodyMode = BodyMode.NONE,
    var jsonBody: String = "",
    val formData: MutableList<FormFieldItem> = mutableListOf(),
    var rawBody: String = "",
    var authConfig: AuthConfig = AuthConfig(scope = AuthScope.INHERIT_GLOBAL, mode = AuthMode.NONE),
    val extractRules: MutableList<ExtractRule> = mutableListOf()
) {
    fun normalizeNulls(): ApiEndpointModel = deepCopy()

    fun deepCopy(): ApiEndpointModel = ApiEndpointModel(
        endpointId = safeStr(endpointId),
        title = safeStr(title),
        framework = safeStr(framework, "Manual"),
        sourceFile = safeStr(sourceFile),
        classQualifiedName = safeStr(classQualifiedName),
        methodName = safeStr(methodName),
        moduleName = safeStr(moduleName),
        method = safeVal(method, HttpMethodType.GET),
        url = safeStr(url),
        originType = originType,
        originSourceName = originSourceName,
        originDetailTooltip = originDetailTooltip,
        originTraceLog = originTraceLog,
        detectedServerPort = detectedServerPort,
        detectedContextPath = detectedContextPath,
        pathParams = safeMutableList(pathParams) { it.normalizeNulls() },
        queryParams = safeMutableList(queryParams) { it.normalizeNulls() },
        headers = safeMutableList(headers) { it.normalizeNulls() },
        bodyMode = safeVal(bodyMode, BodyMode.NONE),
        jsonBody = safeStr(jsonBody),
        formData = safeMutableList(formData) { it.normalizeNulls() },
        rawBody = safeStr(rawBody),
        authConfig = (authConfig as AuthConfig?)?.deepCopy()
            ?: AuthConfig(scope = AuthScope.INHERIT_GLOBAL, mode = AuthMode.NONE),
        extractRules = safeMutableList(extractRules) { it.normalizeNulls() }
    )
}
