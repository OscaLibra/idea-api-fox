package com.apifox.idea.navigation

import com.apifox.idea.model.ApiEndpointModel
import com.apifox.idea.parser.spi.FrameworkEndpointDispatcher
import com.apifox.idea.parser.type.PendingEndpointDetection
import com.apifox.idea.parser.type.ProjectPortDetector
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.WindowManager
import com.intellij.util.ModalityUiUtil
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.uast.UMethod

/**
 * 索引安全 + 读锁分离的统一后台解析调度器：
 * 1. 严格通过 ReadAction.nonBlocking(...).inSmartMode(project) 确保只在索引就绪后解析 PSI，彻底杜绝 IndexNotReadyException；
 * 2. 在 PSI 读锁之外执行远程 Nacos 网络拉取，绝不长时间占用读锁；
 * 3. 解析完成后自动切回 EDT 刷新界面。
 */
object SafeEndpointParser {

    fun parseMethodWhenSmart(
        project: Project,
        forceRefresh: Boolean = false,
        psiProvider: () -> UMethod?,
        onCompleteUi: (ApiEndpointModel?) -> Unit
    ) {
        if (DumbService.isDumb(project)) {
            WindowManager.getInstance().getStatusBar(project)?.info =
                "IdeaApiFox: 正在等待 IDEA 索引就绪后解析接口..."
        }

        AppExecutorUtil.getAppExecutorService().submit {
            val pair = runCatching {
                ReadAction.nonBlocking<Pair<ApiEndpointModel, PendingEndpointDetection?>?> {
                    val uMethod = psiProvider() ?: return@nonBlocking null
                    FrameworkEndpointDispatcher.parsePsiPhase(uMethod, project, forceRefresh)
                }
                    .inSmartMode(project)
                    .executeSynchronously()
            }.getOrNull()

            if (pair == null) {
                ModalityUiUtil.invokeLaterIfNeeded(ModalityState.defaultModalityState()) {
                    onCompleteUi(null)
                }
                return@submit
            }

            val model = pair.first
            val pending = pair.second
            if (pending != null) {
                val baseCfg = ProjectPortDetector.resolvePendingNetworkPhase(pending, forceRefresh)
                if (baseCfg.detected || !pending.immediateConfig.detected) {
                    val rawPath = model.url.substringAfter("{{baseUrl}}", "").ifEmpty {
                        model.title.substringAfter(' ').substringBefore(" [")
                    }
                    val normalizedPath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
                    model.url = if (baseCfg.detected) {
                        "${baseCfg.toServerRootUrl()}$normalizedPath"
                    } else {
                        "{{baseUrl}}$normalizedPath"
                    }
                    val titleSuffix = baseCfg.appName?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
                    model.title = "${model.method.name} $normalizedPath$titleSuffix"
                    model.originType = baseCfg.originType
                    model.originSourceName = baseCfg.originSourceName
                    model.originDetailTooltip = baseCfg.originDetailTooltip
                    model.originTraceLog = baseCfg.traceLines.joinToString("\n")
                    model.detectedServerPort = if (baseCfg.detected) baseCfg.port else null
                    model.detectedContextPath = if (baseCfg.detected) baseCfg.contextPath else ""
                }
            }

            ModalityUiUtil.invokeLaterIfNeeded(ModalityState.defaultModalityState()) {
                onCompleteUi(model)
            }
        }
    }
}
