package com.apifox.idea.storage

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ConcurrentHashMap

/**
 * 操作系统级安全凭据托管服务：
 * 底层调用 IntelliJ PasswordSafe（Windows 凭据管理器 / macOS Keychain），
 * 并结合内存镜像与后台异步落盘，避免在 EDT 阻塞 UI。
 */
@Service(Service.Level.PROJECT)
class CredentialVaultService(private val project: Project) {

    private val memoryCache = ConcurrentHashMap<String, String>()

    fun saveSecret(key: String, secretValue: String) {
        val scopedKey = "${project.locationHash}::$key"
        if (secretValue.isEmpty()) {
            memoryCache.remove(scopedKey)
        } else {
            memoryCache[scopedKey] = secretValue
        }
        AppExecutorUtil.getAppExecutorService().execute {
            runCatching {
                val attrs = CredentialAttributes(generateServiceName("IdeaApiFox", scopedKey))
                if (secretValue.isEmpty()) {
                    PasswordSafe.instance.set(attrs, null)
                } else {
                    PasswordSafe.instance.set(attrs, Credentials(key, secretValue))
                }
            }
        }
    }

    fun getSecret(key: String): String? {
        val scopedKey = "${project.locationHash}::$key"
        memoryCache[scopedKey]?.let { return it }
        return runCatching {
            val attrs = CredentialAttributes(generateServiceName("IdeaApiFox", scopedKey))
            PasswordSafe.instance.getPassword(attrs)?.also { memoryCache[scopedKey] = it }
        }.getOrNull()
    }

    fun loadSecretsAsync(keys: Collection<String>, onLoaded: (Map<String, String>) -> Unit = {}) {
        AppExecutorUtil.getAppExecutorService().execute {
            val loaded = linkedMapOf<String, String>()
            for (k in keys) {
                getSecret(k)?.let { loaded[k] = it }
            }
            onLoaded(loaded)
        }
    }

    companion object {
        fun getInstance(project: Project): CredentialVaultService {
            return project.getService(CredentialVaultService::class.java)
        }
    }
}
