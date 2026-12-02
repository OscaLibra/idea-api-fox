package com.apifox.idea.storage

import com.apifox.idea.model.*
import com.google.gson.GsonBuilder
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 项目级离线配置持久化状态（存放在 .idea/ideaApiFox.xml）。
 * 注意：
 * 1. 敏感密钥（Token/Secret/Password）托管给 CredentialVaultService (PasswordSafe)，XML 中不写明文；
 * 2. getState() 保持纯函数零副作用且每次返回全新 State 快照，彻底杜绝平台 archiveState() 异常；
 * 3. loadState() 对所有反序列化模型执行 normalizeNulls() 自愈并异步恢复凭据库，兼容任意旧版本配置。
 */
@Service(Service.Level.PROJECT)
@State(
    name = "IdeaApiFoxSettingsState",
    storages = [Storage("ideaApiFox.xml")]
)
class IdeaApiFoxSettingsState(private val project: Project) : PersistentStateComponent<IdeaApiFoxSettingsState.State> {

    data class State(
        var activeEnvId: String = "local",
        var envProfilesJson: String = "",
        var networkSettingsJson: String = "",
        var globalAuthJson: String = "",
        var cookiesJson: String = "",
        var historyJson: String = "",
        var savedEndpointsJson: String = ""
    )

    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    @Volatile
    var activeEnvId: String = "local"

    @Volatile
    var envProfiles: MutableList<EnvProfile> = CopyOnWriteArrayList(
        listOf(
            EnvProfile(
                id = "local",
                name = "本地开发 (直连)",
                variables = linkedMapOf(
                    "baseUrl" to "http://127.0.0.1:8080",
                    "access_token" to "",
                    "appSecret" to "dev_secret_2026"
                )
            ),
            EnvProfile(
                id = "test",
                name = "内网测试网关 (忽略自签SSL)",
                variables = linkedMapOf(
                    "baseUrl" to "https://192.168.10.25:8443",
                    "access_token" to "",
                    "appSecret" to "test_secret_2026"
                )
            )
        )
    )

    @Volatile
    var networkSettings: OfflineNetworkSettings = OfflineNetworkSettings()

    @Volatile
    var globalAuth: AuthConfig = AuthConfig(scope = AuthScope.SINGLE_OVERRIDE, mode = AuthMode.NONE)

    val cookiesByEnv: MutableMap<String, MutableList<CookieItem>> = ConcurrentHashMap()
    val historyRecords: MutableList<HistoryRecord> = CopyOnWriteArrayList()
    val savedEndpoints: MutableMap<String, ApiEndpointModel> = ConcurrentHashMap()

    override fun getState(): State {
        val safeActiveEnv = (activeEnvId as String?).orEmpty().ifBlank { "local" }

        val envJson = runCatching {
            val sanitizedEnvs = envProfiles.toList().map { env ->
                val norm = env.normalizeNulls()
                val safeVars = norm.variables.filterKeys { !isSensitiveVarKey(it) }.toMutableMap()
                norm.copy(variables = safeVars)
            }
            gson.toJson(sanitizedEnvs)
        }.getOrDefault("")

        val netJson = runCatching {
            gson.toJson(networkSettings.normalizeNulls())
        }.getOrDefault("")

        val authJson = runCatching {
            gson.toJson(sanitizeAuth(globalAuth))
        }.getOrDefault("")

        val cookiesJson = runCatching {
            val snapshotCookies = linkedMapOf<String, List<CookieItem>>()
            for ((k, list) in cookiesByEnv.entries.toList()) {
                snapshotCookies[k] = list.toList().map { it.normalizeNulls() }
            }
            gson.toJson(snapshotCookies)
        }.getOrDefault("")

        val historyJson = runCatching {
            val sanitizedHistory = historyRecords.toList().take(80).map { rec ->
                val normRec = rec.normalizeNulls()
                normRec.copy(
                    requestSnapshot = normRec.requestSnapshot?.deepCopy()?.apply {
                        authConfig = sanitizeAuth(authConfig)
                    }
                )
            }
            gson.toJson(sanitizedHistory)
        }.getOrDefault("")

        val endpointsJson = runCatching {
            val sanitizedEndpoints = linkedMapOf<String, ApiEndpointModel>()
            for ((k, ep) in savedEndpoints.entries.toList()) {
                sanitizedEndpoints[k] = ep.deepCopy().apply { authConfig = sanitizeAuth(authConfig) }
            }
            gson.toJson(sanitizedEndpoints)
        }.getOrDefault("")

        return State(
            activeEnvId = safeActiveEnv,
            envProfilesJson = envJson,
            networkSettingsJson = netJson,
            globalAuthJson = authJson,
            cookiesJson = cookiesJson,
            historyJson = historyJson,
            savedEndpointsJson = endpointsJson
        )
    }

    override fun loadState(state: State) {
        activeEnvId = (state.activeEnvId as String?).orEmpty().ifBlank { "local" }

        val rawEnvJson = (state.envProfilesJson as String?).orEmpty()
        if (rawEnvJson.isNotBlank()) {
            runCatching {
                val parsed = gson.fromJson(rawEnvJson, Array<EnvProfile?>::class.java)
                val clean = parsed?.filterNotNull()?.map { it.normalizeNulls() }.orEmpty()
                if (clean.isNotEmpty()) {
                    envProfiles = CopyOnWriteArrayList(clean)
                }
            }
        }

        val rawNetJson = (state.networkSettingsJson as String?).orEmpty()
        if (rawNetJson.isNotBlank()) {
            runCatching {
                val parsed = gson.fromJson(rawNetJson, OfflineNetworkSettings::class.java)
                if (parsed != null) {
                    networkSettings = parsed.normalizeNulls()
                }
            }
        }

        val rawAuthJson = (state.globalAuthJson as String?).orEmpty()
        if (rawAuthJson.isNotBlank()) {
            runCatching {
                val parsed = gson.fromJson(rawAuthJson, AuthConfig::class.java)
                if (parsed != null) {
                    globalAuth = parsed.normalizeNulls()
                }
            }
        }

        val rawCookiesJson = (state.cookiesJson as String?).orEmpty()
        if (rawCookiesJson.isNotBlank()) {
            runCatching {
                val type = com.google.gson.reflect.TypeToken.getParameterized(
                    MutableMap::class.java,
                    String::class.java,
                    com.google.gson.reflect.TypeToken.getParameterized(MutableList::class.java, CookieItem::class.java).type
                ).type
                val parsed: Map<String?, List<CookieItem?>?>? = gson.fromJson(rawCookiesJson, type)
                if (parsed != null) {
                    cookiesByEnv.clear()
                    for ((envKey, items) in parsed) {
                        val safeKey = envKey?.takeIf { it.isNotBlank() } ?: continue
                        val cleanItems = CopyOnWriteArrayList(items?.filterNotNull()?.map { it.normalizeNulls() }.orEmpty())
                        cookiesByEnv[safeKey] = cleanItems
                    }
                }
            }
        }

        val rawHistoryJson = (state.historyJson as String?).orEmpty()
        if (rawHistoryJson.isNotBlank()) {
            runCatching {
                val parsed = gson.fromJson(rawHistoryJson, Array<HistoryRecord?>::class.java)
                val clean = parsed?.filterNotNull()?.map { it.normalizeNulls() }.orEmpty()
                historyRecords.clear()
                historyRecords.addAll(clean)
            }
        }

        val rawEndpointsJson = (state.savedEndpointsJson as String?).orEmpty()
        if (rawEndpointsJson.isNotBlank()) {
            runCatching {
                val type = com.google.gson.reflect.TypeToken.getParameterized(
                    MutableMap::class.java,
                    String::class.java,
                    ApiEndpointModel::class.java
                ).type
                val parsed: Map<String?, ApiEndpointModel?>? = gson.fromJson(rawEndpointsJson, type)
                if (parsed != null) {
                    savedEndpoints.clear()
                    for ((epKey, ep) in parsed) {
                        if (ep == null) continue
                        val normEp = ep.normalizeNulls()
                        val safeId = epKey?.takeIf { it.isNotBlank() } ?: normEp.endpointId
                        if (safeId.isNotBlank()) {
                            savedEndpoints[safeId] = if (normEp.endpointId == safeId) normEp else normEp.copy(endpointId = safeId)
                        }
                    }
                }
            }
        }

        // 在后台线程池异步恢复操作系统凭据库密钥，避免在组件初始化协程栈阻塞 I/O
        runCatching {
            AppExecutorUtil.getAppExecutorService().execute {
                restoreSecretsFromVault()
            }
        }
    }

    fun applyGlobalAuthInheritance(forceAll: Boolean = false) {
        for (ep in savedEndpoints.values.toList()) {
            if (forceAll || (ep.authConfig.scope != AuthScope.INHERIT_GLOBAL && ep.authConfig.mode == AuthMode.NONE)) {
                ep.authConfig.scope = AuthScope.INHERIT_GLOBAL
            }
        }
    }

    fun persistSecretsToVault() {
        runCatching {
            val vault = CredentialVaultService.getInstance(project)
            saveAuthSecretsToVault(vault, "globalAuth", globalAuth.deepCopy())
            for (env in envProfiles.toList()) {
                val norm = env.normalizeNulls()
                for ((k, v) in norm.variables) {
                    if (isSensitiveVarKey(k)) {
                        vault.saveSecret("env.${norm.id}.$k", v)
                    }
                }
            }
            for ((epId, ep) in savedEndpoints.entries.toList()) {
                val safeAuth = ep.authConfig.deepCopy()
                if (safeAuth.scope == AuthScope.SINGLE_OVERRIDE) {
                    saveAuthSecretsToVault(vault, "ep.$epId", safeAuth)
                }
            }
        }
    }

    private fun restoreSecretsFromVault() {
        runCatching {
            val vault = CredentialVaultService.getInstance(project)
            loadAuthSecretsFromVault(vault, "globalAuth", globalAuth)
            for (env in envProfiles.toList()) {
                val keysToRestore = linkedSetOf<String>()
                keysToRestore.addAll(env.variables.keys.filter { isSensitiveVarKey(it) })
                if (env.id == "local" || env.id == "test") {
                    keysToRestore.add("access_token")
                    keysToRestore.add("appSecret")
                }
                for (k in keysToRestore) {
                    vault.getSecret("env.${env.id}.$k")?.takeIf { it.isNotEmpty() }?.let {
                        env.variables[k] = it
                    }
                }
            }
            for ((epId, ep) in savedEndpoints.entries.toList()) {
                if (ep.authConfig.scope == AuthScope.SINGLE_OVERRIDE) {
                    loadAuthSecretsFromVault(vault, "ep.$epId", ep.authConfig)
                }
            }
        }
    }

    private fun saveAuthSecretsToVault(vault: CredentialVaultService, prefix: String, auth: AuthConfig) {
        val safeAuth = auth.deepCopy()
        if (!safeAuth.bearerToken.startsWith("{{")) {
            vault.saveSecret("$prefix.bearerToken", safeAuth.bearerToken)
        }
        if (!safeAuth.signatureTemplate.appSecret.startsWith("{{")) {
            vault.saveSecret("$prefix.appSecret", safeAuth.signatureTemplate.appSecret)
        }
        vault.saveSecret("$prefix.oauth2.clientSecret", safeAuth.oauth2.clientSecret)
        vault.saveSecret("$prefix.oauth2.password", safeAuth.oauth2.password)
        vault.saveSecret("$prefix.oauth2.accessToken", safeAuth.oauth2.accessToken)
        vault.saveSecret("$prefix.oauth2.refreshToken", safeAuth.oauth2.refreshToken)
    }

    private fun loadAuthSecretsFromVault(vault: CredentialVaultService, prefix: String, auth: AuthConfig) {
        if (!auth.bearerToken.startsWith("{{")) {
            vault.getSecret("$prefix.bearerToken")?.takeIf { it.isNotEmpty() }?.let { auth.bearerToken = it }
        }
        if (!auth.signatureTemplate.appSecret.startsWith("{{")) {
            vault.getSecret("$prefix.appSecret")?.takeIf { it.isNotEmpty() }?.let {
                auth.signatureTemplate.appSecret = it
            }
        }
        vault.getSecret("$prefix.oauth2.clientSecret")?.takeIf { it.isNotEmpty() }?.let { auth.oauth2.clientSecret = it }
        vault.getSecret("$prefix.oauth2.password")?.takeIf { it.isNotEmpty() }?.let { auth.oauth2.password = it }
        vault.getSecret("$prefix.oauth2.accessToken")?.takeIf { it.isNotEmpty() }?.let { auth.oauth2.accessToken = it }
        vault.getSecret("$prefix.oauth2.refreshToken")?.takeIf { it.isNotEmpty() }?.let { auth.oauth2.refreshToken = it }
    }

    fun getCurrentEnv(): EnvProfile {
        return envProfiles.firstOrNull { it.id == activeEnvId } ?: envProfiles.first()
    }

    fun getEnvCookies(envId: String = activeEnvId): MutableList<CookieItem> {
        return cookiesByEnv.getOrPut(envId) { CopyOnWriteArrayList() }
    }

    fun resolveAuthForEndpoint(endpointAuth: AuthConfig): AuthConfig {
        return when (endpointAuth.scope) {
            AuthScope.INHERIT_GLOBAL -> globalAuth.deepCopy()
            AuthScope.INHERIT_GROUP -> globalAuth.deepCopy()
            AuthScope.SINGLE_OVERRIDE -> endpointAuth
        }
    }

    private fun sanitizeAuth(auth: AuthConfig): AuthConfig {
        return auth.deepCopy().apply {
            if (!bearerToken.startsWith("{{")) bearerToken = ""
            if (!signatureTemplate.appSecret.startsWith("{{")) signatureTemplate.appSecret = ""
            oauth2.clientSecret = ""
            oauth2.password = ""
            oauth2.accessToken = ""
            oauth2.refreshToken = ""
        }
    }

    companion object {
        fun getInstance(project: Project): IdeaApiFoxSettingsState {
            return project.getService(IdeaApiFoxSettingsState::class.java)
        }

        fun isSensitiveVarKey(key: String): Boolean {
            val lower = key.lowercase()
            return lower.contains("token") ||
                lower.contains("secret") ||
                lower.contains("password") ||
                lower.contains("pwd") ||
                lower.contains("privatekey")
        }
    }
}
