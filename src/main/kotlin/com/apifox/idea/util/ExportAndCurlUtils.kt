package com.apifox.idea.util

import com.apifox.idea.auth.MutableRequestContext
import com.apifox.idea.auth.SignatureAuthProcessor
import com.apifox.idea.auth.VariableInterpolator
import com.apifox.idea.model.*
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.google.gson.GsonBuilder
import java.io.File

/**
 * 一键生成可执行的 cURL 命令，以及纯离线 JSON 配置的导入与导出。
 */
object ExportAndCurlUtils {

    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    fun toCurlCommand(
        endpoint: ApiEndpointModel,
        envVars: Map<String, String>,
        resolvedAuth: AuthConfig = endpoint.authConfig
    ): String {
        var url = VariableInterpolator.interpolate(endpoint.url.trim(), envVars)
        for (p in endpoint.pathParams) {
            if (p.enabled) {
                url = url.replace("{${p.name}}", VariableInterpolator.interpolate(p.value, envVars))
            }
        }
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

        val bodyText = when (endpoint.bodyMode) {
            BodyMode.JSON -> VariableInterpolator.interpolate(endpoint.jsonBody, envVars)
            BodyMode.RAW -> VariableInterpolator.interpolate(endpoint.rawBody, envVars)
            else -> ""
        }
        val ctx = MutableRequestContext(
            method = endpoint.method.name,
            url = url,
            queryParams = queryMap,
            headers = headerMap,
            body = bodyText,
            env = envVars.toMutableMap()
        )

        when (resolvedAuth.mode) {
            AuthMode.BEARER -> {
                val tok = VariableInterpolator.interpolate(resolvedAuth.bearerToken, envVars).trim()
                if (tok.isNotEmpty()) {
                    val hName = resolvedAuth.bearerHeaderName.ifBlank { "Authorization" }
                    ctx.headers[hName] = "${resolvedAuth.bearerPrefix}$tok"
                }
            }
            AuthMode.OAUTH2 -> {
                val tok = resolvedAuth.oauth2.accessToken.trim()
                if (tok.isNotEmpty()) {
                    ctx.headers["Authorization"] = "Bearer $tok"
                }
            }
            AuthMode.SIGNATURE -> {
                runCatching { SignatureAuthProcessor.apply(resolvedAuth, ctx) }
            }
            AuthMode.NONE, AuthMode.COOKIE -> Unit
        }

        val queryParts = ctx.queryParams.entries.joinToString("&") { "${it.key}=${it.value}" }
        if (queryParts.isNotEmpty()) {
            url += (if (url.contains("?")) "&" else "?") + queryParts
        }

        val lines = mutableListOf("curl -X ${endpoint.method.name} \"$url\"")
        for ((k, v) in ctx.headers) {
            lines.add("  -H \"$k: $v\"")
        }
        when (endpoint.bodyMode) {
            BodyMode.JSON -> {
                val body = VariableInterpolator.interpolate(endpoint.jsonBody, envVars).replace("'", "'\\''")
                lines.add("  -d '$body'")
            }
            BodyMode.RAW -> {
                val body = VariableInterpolator.interpolate(endpoint.rawBody, envVars).replace("'", "'\\''")
                lines.add("  -d '$body'")
            }
            BodyMode.URL_ENCODED -> {
                for (f in endpoint.formData.filter { it.enabled && it.name.isNotBlank() }) {
                    lines.add("  --data-urlencode \"${f.name}=${VariableInterpolator.interpolate(f.value, envVars)}\"")
                }
            }
            BodyMode.FORM_DATA -> {
                for (f in endpoint.formData.filter { it.enabled && it.name.isNotBlank() }) {
                    if (f.fieldType == FormFieldType.FILE) {
                        val resolvedPath = VariableInterpolator.interpolate(f.value.trim(), envVars)
                        val mime = MimeTypeDetector.detectContentType(File(resolvedPath))
                        lines.add("  -F \"${f.name}=@${resolvedPath};type=$mime\"")
                    } else {
                        lines.add("  -F \"${f.name}=${VariableInterpolator.interpolate(f.value, envVars)}\"")
                    }
                }
            }
            BodyMode.NONE -> Unit
        }
        return lines.joinToString(" \\\n")
    }

    data class OfflineExportBundle(
        val plugin: String = "IdeaApiFox",
        val version: String = "1.0.0",
        val envProfiles: List<EnvProfile> = emptyList(),
        val networkSettings: OfflineNetworkSettings = OfflineNetworkSettings(),
        val globalAuth: AuthConfig = AuthConfig(),
        val endpoints: List<ApiEndpointModel> = emptyList()
    )

    fun exportToJson(settings: IdeaApiFoxSettingsState, currentTabs: List<ApiEndpointModel>): String {
        val bundle = OfflineExportBundle(
            envProfiles = settings.envProfiles,
            networkSettings = settings.networkSettings,
            globalAuth = settings.globalAuth,
            endpoints = currentTabs
        )
        return gson.toJson(bundle)
    }

    fun importFromJson(jsonText: String, settings: IdeaApiFoxSettingsState): List<ApiEndpointModel> {
        val bundle = gson.fromJson(jsonText, OfflineExportBundle::class.java)
        if (bundle.envProfiles.isNotEmpty()) {
            settings.envProfiles = bundle.envProfiles.toMutableList()
            settings.activeEnvId = settings.envProfiles.first().id
        }
        settings.networkSettings = bundle.networkSettings
        settings.globalAuth = bundle.globalAuth
        return bundle.endpoints
    }
}
