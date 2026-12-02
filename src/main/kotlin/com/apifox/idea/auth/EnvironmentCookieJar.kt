package com.apifox.idea.auth

import com.apifox.idea.model.CookieItem
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.util.concurrent.ConcurrentHashMap

/**
 * 按“项目 + 激活环境”隔离的 Cookie / Session 会话管理器：
 * 自动捕获服务端 Set-Cookie 并持久化到会话池，后续同域接口请求自动匹配附带。
 */
class EnvironmentCookieJar(
    private val settingsState: IdeaApiFoxSettingsState
) : CookieJar {

    private val lastCapturedByThread = ConcurrentHashMap<Long, List<CookieItem>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val envCookies = settingsState.getEnvCookies()
        val capturedList = mutableListOf<CookieItem>()

        synchronized(envCookies) {
            for (c in cookies) {
                val item = CookieItem(
                    enabled = true,
                    name = c.name,
                    value = c.value,
                    domain = c.domain,
                    path = c.path,
                    httpOnly = c.httpOnly,
                    secure = c.secure,
                    expiresAt = c.expiresAt
                )
                capturedList.add(item)
                envCookies.removeAll { it.name == item.name && it.domain == item.domain && it.path == item.path }
                if (c.value.isNotEmpty()) {
                    envCookies.add(item)
                }
            }
        }
        lastCapturedByThread[Thread.currentThread().id] = capturedList
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val envCookies = settingsState.getEnvCookies()
        val now = System.currentTimeMillis()
        val matched = mutableListOf<Cookie>()

        synchronized(envCookies) {
            for (item in envCookies) {
                if (!item.enabled) continue
                if (item.expiresAt < now) continue
                if (!matchesDomain(url.host, item.domain)) continue
                if (!url.encodedPath.startsWith(item.path.ifBlank { "/" })) continue
                if (item.secure && !url.isHttps) continue

                val builder = Cookie.Builder()
                    .name(item.name)
                    .value(item.value)
                    .domain(item.domain.ifBlank { url.host })
                    .path(item.path.ifBlank { "/" })
                if (item.httpOnly) builder.httpOnly()
                if (item.secure) builder.secure()
                matched.add(builder.build())
            }
        }
        return matched
    }

    fun consumeLastCaptured(): List<CookieItem> {
        return lastCapturedByThread.remove(Thread.currentThread().id) ?: emptyList()
    }

    private fun matchesDomain(requestHost: String, cookieDomain: String): Boolean {
        val cleanDomain = cookieDomain.trim().trimStart('.').substringBefore(':')
        val cleanHost = requestHost.trim().substringBefore(':')
        if (cleanDomain.isEmpty()) return true
        return cleanHost.equals(cleanDomain, ignoreCase = true) ||
            cleanHost.endsWith(".$cleanDomain", ignoreCase = true)
    }
}
