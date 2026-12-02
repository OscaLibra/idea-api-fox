package com.apifox.idea.parser.spi

import com.apifox.idea.model.ApiEndpointModel
import com.apifox.idea.model.EndpointQuickSummary
import com.apifox.idea.parser.type.PendingEndpointDetection
import com.intellij.openapi.project.Project
import org.jetbrains.uast.UMethod

/**
 * 统一的多框架接口扫描 SPI 接口。
 * 遵循轻量快筛（quickSummary）、Smart ReadAction 静态解析（parsePsiOnly）与锁外网络探测三段分离设计。
 */
interface FrameworkEndpointScanner {
    val frameworkName: String

    fun supports(uMethod: UMethod): Boolean

    fun quickSummary(uMethod: UMethod): EndpointQuickSummary?

    fun parse(uMethod: UMethod, project: Project): ApiEndpointModel? = parse(uMethod, project, forceRefresh = false)

    fun parse(uMethod: UMethod, project: Project, forceRefresh: Boolean): ApiEndpointModel? = parse(uMethod, project)

    /**
     * 仅执行 PSI 与本地模块配置收集（不发起任何网络请求），返回待处理的网络探测上下文。
     */
    fun parsePsiPhase(uMethod: UMethod, project: Project, forceRefresh: Boolean): Pair<ApiEndpointModel, PendingEndpointDetection?>? {
        val m = parse(uMethod, project, forceRefresh) ?: return null
        return m to null
    }
}
