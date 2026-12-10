package com.apifox.idea.parser.type

import com.apifox.idea.model.UrlOriginType
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.JavaParameters
import com.intellij.execution.configurations.ModuleBasedConfiguration
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.CompilerModuleExtension
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import javax.management.MBeanServerConnection
import javax.management.ObjectName
import javax.management.remote.JMXConnectorFactory
import javax.management.remote.JMXServiceURL

data class ServerBaseConfig(
    val scheme: String = "http",
    val host: String = "localhost",
    val port: Int = 8080,
    val contextPath: String = "",
    val appName: String? = null,
    val detected: Boolean = false,
    val originType: UrlOriginType = UrlOriginType.FALLBACK_ENV,
    val originSourceName: String = "{{baseUrl}}",
    val originDetailTooltip: String = "未探测到特定端口与上下文配置，使用环境变量 {{baseUrl}}",
    val traceLines: List<String> = emptyList()
) {
    fun toServerRootUrl(): String {
        val cleanCtx = normalizeContextPath(contextPath)
        return "$scheme://$host:$port$cleanCtx"
    }

    companion object {
        fun normalizeContextPath(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed == "/") return ""
            val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
            return withLeading.trimEnd('/')
        }
    }
}

data class PendingEndpointDetection(
    val immediateConfig: ServerBaseConfig,
    val pendingNacosMeta: NacosConnectionMeta? = null,
    val appLabel: String = "",
    val localFallbackPort: Int? = null,
    val localFallbackCtx: String = "",
    val localConfigResult: ServerBaseConfig? = null,
    val traceLines: MutableList<String> = mutableListOf()
)

/**
 * 五级递进式服务端地址与来源溯源引擎（专为 Nacos/Apollo 配置中心、Maven @...@ 过滤及多模块工程设计）：
 * 1. 运行态进程 (控制台实时监听 + 线程安全全编辑器控制台文本 + 本地 JVM JMX MBean)
 * 2. IDEA 启动配置参数 (--server.port / -Dserver.port)
 * 3. 免启动按需直读远程 Nacos 配置中心 (支持 target/classes 编译过滤文件 + pom.xml 属性 + 同文件属性自引用)
 * 4. 跨模块 (传递依赖模块 + 关联启动模块 + 同项目含配置模块) 多 Profile 本地配置文件
 * 5. 回退使用默认环境变量 {{baseUrl}}
 */
object ProjectPortDetector {

    private data class CachedJmxResult(
        val timestampMs: Long,
        val config: ServerBaseConfig?
    )

    private val jmxCacheByPid = ConcurrentHashMap<Long, CachedJmxResult>()
    private const val JMX_CACHE_TTL_MS = 15_000L

    private val GENERIC_MODULE_STOPWORDS = setOf(
        "boot", "biz", "api", "web", "app", "srv", "svc", "server", "service", "services",
        "common", "core", "base", "admin", "system", "module", "start", "starter",
        "parent", "root", "main", "cloud", "provider", "consumer", "rest", "controller",
        "application", "impl", "client", "gateway", "open", "manager"
    )

    private val PLACEHOLDER_WITH_DEFAULT = Regex("""\$\{([^:}]+):([^}]*)}""")
    private val PLACEHOLDER_SIMPLE = Regex("""\$\{([^:}]+)}""")
    private val MAVEN_AT_PLACEHOLDER = Regex("""@([a-zA-Z0-9_.-]+)@""")
    private val STARTED_APP_PATTERN = Regex("""Started\s+([A-Za-z0-9_$]+)\s+in\s+[\d.]+\s+seconds""")

    private data class DescriptorScanOutcome(
        val matchedConfig: ServerBaseConfig? = null,
        val activeCount: Int = 0,
        val rejectedEditors: Set<Editor> = emptySet(),
        val rejectedNamesLower: Set<String> = emptySet(),
        val allActiveExplicitlyRejected: Boolean = false
    )

    fun clearJmxCache() {
        jmxCacheByPid.clear()
    }

    fun detectForElement(element: PsiElement, forceRefresh: Boolean = false): ServerBaseConfig {
        val pending = detectPsiPhase(element, forceRefresh)
        return resolvePendingNetworkPhase(pending, forceRefresh)
    }

    /**
     * 阶段 A（必须在 ReadAction 内调用）：仅做本地 PSI/模块配置/严格模块归属校准后的运行态控制台探测，绝不发起外部网络 I/O。
     */
    fun detectPsiPhase(element: PsiElement, forceRefresh: Boolean = false): PendingEndpointDetection {
        val trace = mutableListOf<String>()
        val project = element.project
        runCatching { RuntimeServerRegistry.getInstance(project).pruneTerminatedProcesses() }
        if (forceRefresh) {
            jmxCacheByPid.clear()
            NacosConfigClient.clearCache()
            trace.add("[操作] 已清空本地 Nacos / JMX 及已终止运行态缓存，执行强制重新探测")
        }

        val controllerModule = ModuleUtilCore.findModuleForPsiElement(element)
        trace.add("[定位] Controller 所属模块: ${controllerModule?.name ?: "未知"}")

        val allModules = runCatching { ModuleManager.getInstance(project).modules.toList() }.getOrDefault(emptyList())
        val isSingleModuleProject = allModules.size <= 1
        val uniqueTokens = computeUniqueTokensForModule(controllerModule, allModules)

        // 1A. 优先查与当前模块归属严格匹配的运行态活动进程（Run/Debug/Services）
        val descOutcome = detectFromRunningDescriptors(project, controllerModule, uniqueTokens, isSingleModuleProject, trace)
        descOutcome.matchedConfig?.let {
            return PendingEndpointDetection(immediateConfig = it, traceLines = trace)
        }

        // 1B. 若活动进程并非全部被明确否定，再扫描控制台 Viewer 编辑器（严禁无主控制台 RunningApp 或日志正文串台）
        if (descOutcome.allActiveExplicitlyRejected) {
            trace.add("[运行态] 当前全部 ${descOutcome.activeCount} 个活动进程均归属于其他无关模块，跳过模糊控制台扫描")
        } else {
            detectFromAllViewerEditors(
                project = project,
                controllerModule = controllerModule,
                uniqueTokens = uniqueTokens,
                isSingleModuleProject = isSingleModuleProject,
                excludedEditors = descOutcome.rejectedEditors,
                excludedNamesLower = descOutcome.rejectedNamesLower,
                trace = trace
            )?.let {
                return PendingEndpointDetection(immediateConfig = it, traceLines = trace)
            }
        }

        // 1C. 匹配 RuntimeServerRegistry 中记录且严格归属于当前模块的服务（绝不盲取 firstOrNull，且跳过已被 1A 否决的进程）
        detectFromRegistryCache(
            project = project,
            controllerModule = controllerModule,
            uniqueTokens = uniqueTokens,
            isSingleModuleProject = isSingleModuleProject,
            excludedNamesLower = descOutcome.rejectedNamesLower,
            trace = trace
        )?.let {
            return PendingEndpointDetection(immediateConfig = it, traceLines = trace)
        }

        // 2. 检查 IDEA RunConfiguration 启动参数
        detectFromRunConfigurations(project, controllerModule, trace)?.let {
            return PendingEndpointDetection(immediateConfig = it, traceLines = trace)
        }

        // 3 & 4. 跨模块（含传递依赖、target/classes 编译过滤输出、pom.xml 属性）收集 Nacos 元数据与本地文件
        return collectNacosMetaOrLocalResult(project, controllerModule, trace)
    }

    /**
     * 阶段 B（在 PSI ReadAction 锁外执行）：按需向远程 Nacos 拉取配置并生成最终 ServerBaseConfig。
     */
    fun resolvePendingNetworkPhase(pending: PendingEndpointDetection, forceRefresh: Boolean = false): ServerBaseConfig {
        val trace = pending.traceLines.toMutableList()
        if (pending.immediateConfig.detected) {
            return pending.immediateConfig.copy(traceLines = trace)
        }

        val meta = pending.pendingNacosMeta
        if (meta != null) {
            trace.add("[Nacos] 准备拉取配置: serverAddr=${meta.serverAddr}, ns=${meta.namespace.ifBlank { "public" }}, group=${meta.group}, prefix=${meta.prefix}, ext=${meta.fileExtension}, profiles=${meta.activeProfiles}")
            val remote = NacosConfigClient.fetchConfig(meta, forceRefresh, trace)
            if (remote != null && (remote.port != null || !remote.contextPath.isNullOrBlank())) {
                val finalPort = remote.port ?: pending.localFallbackPort ?: 8080
                val finalCtx = ServerBaseConfig.normalizeContextPath(remote.contextPath ?: pending.localFallbackCtx)
                val nsLabel = meta.namespace.ifBlank { "public" }
                return ServerBaseConfig(
                    port = finalPort,
                    contextPath = finalCtx,
                    appName = pending.appLabel,
                    detected = true,
                    originType = UrlOriginType.REMOTE_NACOS,
                    originSourceName = remote.matchedDataId,
                    originDetailTooltip = "远程 Nacos: ${remote.serverAddr} | Namespace: $nsLabel | Group: ${remote.group} | DataId: ${remote.matchedDataId}",
                    traceLines = trace
                )
            }
        }

        val localRes = pending.localConfigResult
        if (localRes != null) {
            return localRes.copy(traceLines = trace)
        }
        trace.add("[结果] 未探测到端口或上下文配置，回退使用默认环境变量 {{baseUrl}}")
        return pending.immediateConfig.copy(traceLines = trace)
    }

    private fun detectFromRunningDescriptors(
        project: Project,
        controllerModule: Module?,
        uniqueTokens: Set<String>,
        isSingleModuleProject: Boolean,
        trace: MutableList<String>
    ): DescriptorScanOutcome {
        val descriptors: List<RunContentDescriptor> = runCatching {
            RunContentManager.getInstance(project).allDescriptors
        }.getOrNull() ?: return DescriptorScanOutcome()

        val activeDescriptors = descriptors.filter { desc ->
            val h = desc.processHandler
            h != null && !h.isProcessTerminated && !h.isProcessTerminating
        }
        if (activeDescriptors.isEmpty()) {
            trace.add("[运行态] RunContentManager 中无活动进程")
            return DescriptorScanOutcome()
        }

        trace.add("[运行态] 发现 ${activeDescriptors.size} 个活动运行描述符: ${activeDescriptors.joinToString { it.displayName }}")
        val runSettings = runCatching { RunManager.getInstance(project).allSettings }.getOrDefault(emptyList())
        val configs = runSettings.map { it.configuration }
        val allModules = runCatching { ModuleManager.getInstance(project).modules.toList() }.getOrDefault(emptyList())
        val registry = runCatching { RuntimeServerRegistry.getInstance(project) }.getOrNull()

        data class ScoredDesc(val desc: RunContentDescriptor, val score: Int, val hostModule: Module?)

        val candidates = mutableListOf<ScoredDesc>()
        val rejectedEditors = HashSet<Editor>()
        val rejectedNamesLower = HashSet<String>()
        var explicitlyRejectedCount = 0

        for (desc in activeDescriptors) {
            val handler = desc.processHandler ?: continue
            val runName = desc.displayName
            val regSrv = registry?.getByHandler(handler) ?: registry?.getByRunName(runName)
            val matchedConfig = configs.firstOrNull { it.name == runName }
            val cmdLine = (handler as? OSProcessHandler)?.commandLine.orEmpty()
            val cmdMainClass = extractMainClassFromCmdLine(cmdLine)

            val hostModule: Module? = (matchedConfig as? ModuleBasedConfiguration<*, *>)?.configurationModule?.module
                ?: resolveModuleByName(allModules, regSrv?.moduleName)
                ?: resolveModuleByWorkingDir(regSrv?.workingDir, allModules)
                ?: resolveModuleByClassName(project, regSrv?.mainClass)
                ?: resolveModuleByClassName(project, cmdMainClass)
                ?: resolveModuleByClassName(project, runName)

            val depends = (hostModule != null && controllerModule != null && isModuleDependingOn(hostModule, controllerModule))
            // 仅传入运行配置名、模块名与精准主类名，绝不拼接整条含 -classpath 的命令行
            val textHints = listOfNotNull(runName, regSrv?.moduleName, regSrv?.mainClass, cmdMainClass).joinToString(" ")
            val score = evaluateRuntimeModuleMatch(
                controllerModule = controllerModule,
                hostModule = hostModule,
                dependsOnController = depends,
                candidateText = textHints,
                uniqueModuleTokens = uniqueTokens,
                isSingleModuleProject = isSingleModuleProject,
                hostModuleNameHint = regSrv?.moduleName
            )

            if (score < 0) {
                trace.add("[运行态] 跳过不相关服务进程: $runName (宿主模块=${hostModule?.name ?: "未知"}, 目标模块=${controllerModule?.name ?: "未知"})")
                rejectedEditors.addAll(extractConsoleEditors(desc))
                listOfNotNull(runName, regSrv?.mainClass, cmdMainClass)
                    .map { it.trim().lowercase() }
                    .filter { it.isNotBlank() }
                    .forEach {
                        rejectedNamesLower.add(it)
                        val simple = it.substringAfterLast('.')
                        if (simple.isNotBlank()) rejectedNamesLower.add(simple)
                    }
                if (hostModule != null || !regSrv?.moduleName.isNullOrBlank()) {
                    explicitlyRejectedCount++
                }
                continue
            }
            candidates.add(ScoredDesc(desc, score, hostModule))
        }

        for ((desc, score, hostModule) in candidates.sortedByDescending { it.score }) {
            val handler = desc.processHandler ?: continue
            val runName = desc.displayName

            val cachedSrv = registry?.getByHandler(handler) ?: registry?.getByRunName(runName)
            if (cachedSrv != null) {
                trace.add("[运行态] 命中监听缓存 $runName (score=$score, 模块=${hostModule?.name ?: "未知"}) -> port=${cachedSrv.port}, ctx=${cachedSrv.contextPath}")
                return DescriptorScanOutcome(
                    matchedConfig = ServerBaseConfig(
                        scheme = cachedSrv.scheme,
                        host = "localhost",
                        port = cachedSrv.port,
                        contextPath = cachedSrv.contextPath,
                        appName = runName,
                        detected = true,
                        originType = UrlOriginType.RUNTIME_PROCESS,
                        originSourceName = runName,
                        originDetailTooltip = "运行态进程监听缓存 | 应用: $runName | 模块: ${hostModule?.name ?: "单模块"} | PID: ${cachedSrv.pid ?: "未知"}"
                    ),
                    activeCount = activeDescriptors.size,
                    rejectedEditors = rejectedEditors,
                    rejectedNamesLower = rejectedNamesLower
                )
            }

            // 直接读取当前已鉴权匹配描述符自有的控制台文本（不退化为无主 RunningApp）
            for (descEditor in extractConsoleEditors(desc)) {
                val text = ReadAction.compute<String, RuntimeException> { descEditor.document.text }
                val parsed = RuntimeServerRegistry.parseWebServerStartupLog(text)
                if (parsed != null) {
                    val normCtx = ServerBaseConfig.normalizeContextPath(parsed.third)
                    trace.add("[运行态] 直接命中描述符控制台日志 $runName (score=$score) -> ${parsed.first}://localhost:${parsed.second}$normCtx")
                    return DescriptorScanOutcome(
                        matchedConfig = ServerBaseConfig(
                            scheme = parsed.first,
                            host = "localhost",
                            port = parsed.second,
                            contextPath = normCtx,
                            appName = runName,
                            detected = true,
                            originType = UrlOriginType.RUNTIME_PROCESS,
                            originSourceName = runName,
                            originDetailTooltip = "运行态进程控制台 | 应用: $runName | 模块: ${hostModule?.name ?: "单模块"} | 协议: ${parsed.first}"
                        ),
                        activeCount = activeDescriptors.size,
                        rejectedEditors = rejectedEditors,
                        rejectedNamesLower = rejectedNamesLower
                    )
                }
            }

            if (handler is OSProcessHandler) {
                detectViaJmx(handler, runName, trace)?.let { jmxCfg ->
                    return DescriptorScanOutcome(
                        matchedConfig = jmxCfg,
                        activeCount = activeDescriptors.size,
                        rejectedEditors = rejectedEditors,
                        rejectedNamesLower = rejectedNamesLower
                    )
                }
            }
        }
        return DescriptorScanOutcome(
            matchedConfig = null,
            activeCount = activeDescriptors.size,
            rejectedEditors = rejectedEditors,
            rejectedNamesLower = rejectedNamesLower,
            allActiveExplicitlyRejected = (activeDescriptors.isNotEmpty() && explicitlyRejectedCount == activeDescriptors.size)
        )
    }

    /**
     * 线程安全地扫描 IDEA 当前项目所有只读控制台 Viewer 编辑器（通杀 Run / Debug / Services 窗口）：
     * 仅在存在未明确归属的活动进程时启用，并强制校验启动类/宿主模块归属，严禁无主控制台 RunningApp 或日志正文串台给兄弟服务。
     */
    private fun detectFromAllViewerEditors(
        project: Project,
        controllerModule: Module?,
        uniqueTokens: Set<String>,
        isSingleModuleProject: Boolean,
        excludedEditors: Set<Editor>,
        excludedNamesLower: Set<String>,
        trace: MutableList<String>
    ): ServerBaseConfig? {
        val allDescriptors = runCatching {
            RunContentManager.getInstance(project).allDescriptors
        }.getOrDefault(emptyList())
        val activeDescriptors = allDescriptors.filter { desc ->
            val h = desc.processHandler
            h != null && !h.isProcessTerminated && !h.isProcessTerminating
        }
        if (activeDescriptors.isEmpty()) {
            trace.add("[控制台编辑器] 当前无活动运行进程，跳过历史控制台日志扫描")
            return null
        }

        val terminatedDescriptors = allDescriptors.filter { desc ->
            val h = desc.processHandler
            h != null && (h.isProcessTerminated || h.isProcessTerminating)
        }
        val skipEditors = HashSet<Editor>(excludedEditors)
        for (td in terminatedDescriptors) {
            skipEditors.addAll(extractConsoleEditors(td))
        }
        val activeNamesLower = activeDescriptors.map { it.displayName.lowercase() }.toSet()
        val terminatedNamesLower = terminatedDescriptors
            .map { it.displayName.lowercase() }
            .filter { it !in activeNamesLower }
            .toSet()
        val combinedExcludedNamesLower = terminatedNamesLower + excludedNamesLower

        val activeEditors = activeDescriptors.flatMap { extractConsoleEditors(it) }.toSet()
        val editors = (activeEditors + runCatching { EditorFactory.getInstance().allEditors.toList() }.getOrDefault(emptyList())).distinct()
        val candidates = mutableListOf<Triple<Int, ServerBaseConfig, String>>()

        for (editor in editors) {
            if (editor.project != project || !editor.isViewer) continue
            if (editor in skipEditors) continue
            val text = ReadAction.compute<String, RuntimeException> { editor.document.text }
            if (text.isBlank()) continue

            val parsed = RuntimeServerRegistry.parseWebServerStartupLog(text) ?: continue
            val appName = STARTED_APP_PATTERN.findAll(text).lastOrNull()?.groupValues?.get(1) ?: ""
            if (appName.isNotBlank()) {
                val appLower = appName.lowercase()
                if (combinedExcludedNamesLower.any { it == appLower || it.contains(appLower) || appLower.contains(it) } &&
                    activeNamesLower.none { it.contains(appLower) && it !in excludedNamesLower }
                ) {
                    trace.add("[控制台编辑器] 跳过已停止或已否决服务的控制台日志 ($appName)")
                    continue
                }
            }

            val hostModule = resolveModuleByClassName(project, appName)
            val depends = (hostModule != null && controllerModule != null && isModuleDependingOn(hostModule, controllerModule))
            val score = evaluateViewerEditorMatch(
                controllerModule = controllerModule,
                hostModule = hostModule,
                dependsOnController = depends,
                appName = appName,
                uniqueModuleTokens = uniqueTokens,
                isSingleModuleProject = isSingleModuleProject
            )
            if (score < 0) {
                trace.add("[控制台编辑器] 跳过无关或无明确宿主模块的控制台日志 (${appName.ifBlank { "无主控制台" }}, 宿主模块=${hostModule?.name ?: "未知"})")
                continue
            }

            val displayApp = appName.ifBlank { hostModule?.name ?: "RunningApp" }
            val normCtx = ServerBaseConfig.normalizeContextPath(parsed.third)
            candidates.add(
                Triple(
                    score,
                    ServerBaseConfig(
                        scheme = parsed.first,
                        host = "localhost",
                        port = parsed.second,
                        contextPath = normCtx,
                        appName = displayApp,
                        detected = true,
                        originType = UrlOriginType.RUNTIME_PROCESS,
                        originSourceName = displayApp,
                        originDetailTooltip = "运行态控制台日志识别 | 应用: $displayApp | 模块: ${hostModule?.name ?: "未知"} | 协议: ${parsed.first}"
                    ),
                    displayApp
                )
            )
        }

        val best = candidates.maxByOrNull { it.first }
        if (best != null && best.first > 0) {
            trace.add("[控制台编辑器] 命中运行日志 (${best.third}, score=${best.first}) -> ${best.second.toServerRootUrl()}")
            return best.second
        }
        return null
    }

    internal fun evaluateViewerEditorMatch(
        controllerModule: Module?,
        hostModule: Module?,
        dependsOnController: Boolean,
        appName: String,
        uniqueModuleTokens: Set<String>,
        isSingleModuleProject: Boolean
    ): Int {
        // 多模块工程下严禁无启动类名且无宿主模块的控制台日志（RunningApp）冒充任何服务
        if (!isSingleModuleProject && hostModule == null && appName.isBlank()) {
            return -1
        }
        return evaluateRuntimeModuleMatch(
            controllerModule = controllerModule,
            hostModule = hostModule,
            dependsOnController = dependsOnController,
            candidateText = appName,
            uniqueModuleTokens = uniqueModuleTokens,
            isSingleModuleProject = isSingleModuleProject
        )
    }

    private fun extractConsoleEditors(desc: RunContentDescriptor): List<Editor> {
        val result = linkedSetOf<Editor>()
        val console = runCatching { desc.executionConsole }.getOrNull()
        if (console != null) {
            runCatching { console.javaClass.getMethod("getEditor").invoke(console) as? Editor }
                .getOrNull()?.let { result.add(it) }
            runCatching {
                val primary = console.javaClass.getMethod("getPrimaryConsoleView").invoke(console)
                primary?.javaClass?.getMethod("getEditor")?.invoke(primary) as? Editor
            }.getOrNull()?.let { result.add(it) }
        }
        val rootComp = runCatching { desc.component }.getOrNull()
        if (rootComp != null) {
            collectComponentEditors(rootComp, result, 0)
        }
        return result.toList()
    }

    private fun collectComponentEditors(comp: java.awt.Component, out: MutableSet<Editor>, depth: Int) {
        if (depth > 16) return
        runCatching { comp.javaClass.getMethod("getEditor").invoke(comp) as? Editor }
            .getOrNull()?.let { out.add(it) }
        if (comp is java.awt.Container) {
            for (child in comp.components) {
                collectComponentEditors(child, out, depth + 1)
            }
        }
    }

    private fun detectFromRegistryCache(
        project: Project,
        controllerModule: Module?,
        uniqueTokens: Set<String>,
        isSingleModuleProject: Boolean,
        excludedNamesLower: Set<String>,
        trace: MutableList<String>
    ): ServerBaseConfig? {
        val registry = runCatching { RuntimeServerRegistry.getInstance(project) }.getOrNull() ?: return null
        val servers = registry.allServers()
        if (servers.isEmpty()) return null

        val allModules = runCatching { ModuleManager.getInstance(project).modules.toList() }.getOrDefault(emptyList())
        val runConfigs = runCatching { RunManager.getInstance(project).allSettings.map { it.configuration } }.getOrDefault(emptyList())

        var bestScore = -1
        var bestServer: DetectedRuntimeServer? = null
        var bestHostModule: Module? = null

        for (srv in servers) {
            val srvAppLower = srv.appName.trim().lowercase()
            val srvMainSimple = srv.mainClass?.trim()?.substringAfterLast('.')?.lowercase().orEmpty()
            if (srvAppLower in excludedNamesLower || (srvMainSimple.isNotEmpty() && srvMainSimple in excludedNamesLower)) {
                trace.add("[运行态缓存] 跳过已否决服务缓存: ${srv.appName}")
                continue
            }
            val matchedConfig = runConfigs.firstOrNull { it.name == srv.appName }
            val hostModule: Module? = resolveModuleByName(allModules, srv.moduleName)
                ?: (matchedConfig as? ModuleBasedConfiguration<*, *>)?.configurationModule?.module
                ?: resolveModuleByWorkingDir(srv.workingDir, allModules)
                ?: resolveModuleByClassName(project, srv.mainClass)
                ?: resolveModuleByClassName(project, srv.appName)

            val depends = (hostModule != null && controllerModule != null && isModuleDependingOn(hostModule, controllerModule))
            val textHints = listOfNotNull(srv.appName, srv.moduleName, srv.mainClass).joinToString(" ")
            val score = evaluateRuntimeModuleMatch(
                controllerModule = controllerModule,
                hostModule = hostModule,
                dependsOnController = depends,
                candidateText = textHints,
                uniqueModuleTokens = uniqueTokens,
                isSingleModuleProject = isSingleModuleProject,
                hostModuleNameHint = srv.moduleName
            )
            if (score < 0) {
                trace.add("[运行态缓存] 跳过无关服务缓存: ${srv.appName} (宿主模块=${hostModule?.name ?: srv.moduleName ?: "未知"}, 目标模块=${controllerModule?.name ?: "未知"})")
                continue
            }
            if (score > bestScore) {
                bestScore = score
                bestServer = srv
                bestHostModule = hostModule
            }
        }

        val chosen = bestServer ?: return null
        if (bestScore <= 0) return null
        trace.add("[运行态缓存] 命中匹配服务 ${chosen.appName} (score=$bestScore, 模块=${bestHostModule?.name ?: chosen.moduleName ?: "未知"}) -> ${chosen.scheme}://localhost:${chosen.port}${chosen.contextPath}")
        return ServerBaseConfig(
            scheme = chosen.scheme,
            host = "localhost",
            port = chosen.port,
            contextPath = chosen.contextPath,
            appName = chosen.appName,
            detected = true,
            originType = UrlOriginType.RUNTIME_PROCESS,
            originSourceName = chosen.appName,
            originDetailTooltip = "运行态进程实时监听 | 应用: ${chosen.appName} | 模块: ${bestHostModule?.name ?: chosen.moduleName ?: "当前"} | 协议: ${chosen.scheme}",
            traceLines = trace
        )
    }

    private fun computeUniqueTokensForModule(controllerModule: Module?, allModules: List<Module>): Set<String> {
        if (controllerModule == null) return emptySet()
        val unrelatedNames = allModules
            .filter { mod ->
                mod != controllerModule &&
                    !isModuleDependingOn(mod, controllerModule) &&
                    !isModuleDependingOn(controllerModule, mod)
            }
            .map { it.name }
        return extractUniqueModuleTokens(controllerModule.name, unrelatedNames)
    }

    internal fun extractUniqueModuleTokens(
        targetModuleName: String,
        unrelatedModuleNames: Collection<String>
    ): Set<String> {
        fun tokenize(name: String): Set<String> = name
            .split('-', '_', '.')
            .map { it.trim().lowercase() }
            .filter { it.length >= 3 && it !in GENERIC_MODULE_STOPWORDS }
            .toSet()

        val targetTokens = tokenize(targetModuleName)
        if (targetTokens.isEmpty()) return emptySet()
        val sharedInUnrelated = unrelatedModuleNames.flatMap { tokenize(it) }.toSet()
        return targetTokens - sharedInUnrelated
    }

    internal fun evaluateRuntimeModuleMatch(
        controllerModule: Module?,
        hostModule: Module?,
        dependsOnController: Boolean,
        candidateText: String,
        uniqueModuleTokens: Set<String>,
        isSingleModuleProject: Boolean,
        hostModuleNameHint: String? = null
    ): Int {
        if (controllerModule == null) {
            return if (isSingleModuleProject) 50 else -1
        }
        if (hostModule != null) {
            return when {
                hostModule == controllerModule -> 100
                dependsOnController -> 90
                else -> -1
            }
        }
        if (!hostModuleNameHint.isNullOrBlank()) {
            return if (hostModuleNameHint.trim().equals(controllerModule.name.trim(), ignoreCase = true)) 95 else -1
        }
        if (isSingleModuleProject) return 60

        val modName = controllerModule.name
        val exactModuleRegex = Regex("""(?:^|[^a-zA-Z0-9])${Regex.escape(modName)}(?:$|[^a-zA-Z0-9])""", RegexOption.IGNORE_CASE)
        if (exactModuleRegex.containsMatchIn(candidateText)) {
            return 80
        }
        if (uniqueModuleTokens.isNotEmpty() && uniqueModuleTokens.any { tok -> candidateText.contains(tok, ignoreCase = true) }) {
            return 75
        }
        return -1
    }

    private fun resolveModuleByName(allModules: List<Module>, moduleName: String?): Module? {
        if (moduleName.isNullOrBlank()) return null
        return allModules.firstOrNull { it.name.equals(moduleName.trim(), ignoreCase = true) }
    }

    private fun resolveModuleByWorkingDir(workingDir: String?, allModules: List<Module>): Module? {
        if (workingDir.isNullOrBlank()) return null
        val normWork = workingDir.trim().replace('\\', '/').trimEnd('/')
        var matched: Module? = null
        var bestPathLen = -1
        for (mod in allModules) {
            for (root in ModuleRootManager.getInstance(mod).contentRoots) {
                val rootPath = root.path.replace('\\', '/').trimEnd('/')
                if (normWork == rootPath || normWork.startsWith("$rootPath/")) {
                    if (rootPath.length > bestPathLen) {
                        bestPathLen = rootPath.length
                        matched = mod
                    }
                }
            }
        }
        return matched
    }

    private fun resolveModuleByClassName(project: Project, classNameOrSimpleName: String?): Module? {
        val raw = classNameOrSimpleName?.trim().orEmpty()
        if (raw.isEmpty() || raw.contains(' ')) return null
        val scope = GlobalSearchScope.projectScope(project)
        val classes = runCatching {
            if (raw.contains('.')) {
                JavaPsiFacade.getInstance(project).findClasses(raw, scope).toList()
            } else {
                PsiShortNamesCache.getInstance(project).getClassesByName(raw, scope).toList()
            }
        }.getOrDefault(emptyList())
        if (classes.isEmpty()) return null
        val modules = classes.mapNotNull { ModuleUtilCore.findModuleForPsiElement(it) }.distinct()
        return if (modules.size == 1) modules.first() else null
    }

    internal fun extractMainClassFromCmdLine(cmdLine: String): String? {
        if (cmdLine.isBlank()) return null
        val tokens = cmdLine.split(Regex("""\s+"""))
        for (i in tokens.indices.reversed()) {
            val tok = tokens[i].trim('"', '\'')
            if (tok.startsWith("-") || tok.contains('/') || tok.contains('\\') || tok.endsWith(".jar", true)) continue
            if (tok.matches(Regex("""[a-zA-Z_$][a-zA-Z0-9_$]*(?:\.[a-zA-Z_$][a-zA-Z0-9_$]*)+"""))) {
                return tok
            }
        }
        return null
    }

    internal fun isModuleDependingOn(sourceModule: Module, targetModule: Module): Boolean {
        val visited = hashSetOf<Module>()
        val queue = ArrayDeque<Module>()
        queue.add(sourceModule)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            if (cur == targetModule) return true
            val deps = ModuleRootManager.getInstance(cur).dependencies
            for (d in deps) {
                if (d !in visited) queue.add(d)
            }
        }
        return false
    }

    private fun detectViaJmx(handler: OSProcessHandler, appName: String, trace: MutableList<String>): ServerBaseConfig? {
        val pid = runCatching { handler.process.pid() }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        jmxCacheByPid[pid]?.let { cached ->
            if (now - cached.timestampMs < JMX_CACHE_TTL_MS) {
                if (cached.config != null) trace.add("[JMX] 命中 PID=$pid 缓存")
                return cached.config
            }
        }

        val result = runCatching {
            val cmdLine = handler.commandLine
            val jmxPortMatch = Regex("""-Dcom\.sun\.management\.jmxremote\.port=(\d+)""").find(cmdLine)
            val serviceUrl = if (jmxPortMatch != null) {
                "service:jmx:rmi:///jndi/rmi://127.0.0.1:${jmxPortMatch.groupValues[1]}/jmxrmi"
            } else {
                resolveLocalJmxConnectorUrl(pid)
            } ?: return@runCatching null

            JMXConnectorFactory.connect(JMXServiceURL(serviceUrl), null).use { connector ->
                val mbsc = connector.mBeanServerConnection
                querySpringBootAdminMBean(mbsc, appName, pid) ?: queryTomcatConnectorMBean(mbsc, appName, pid)
            }
        }.onFailure {
            trace.add("[JMX] 连接 PID=$pid 跳过: ${it.javaClass.simpleName}")
        }.getOrNull()

        if (result != null) {
            trace.add("[JMX] 从运行态 JVM 读取成功: ${result.toServerRootUrl()}")
        }
        jmxCacheByPid[pid] = CachedJmxResult(now, result)
        return result
    }

    private fun resolveLocalJmxConnectorUrl(pid: Long): String? {
        return runCatching {
            val vmClass = Class.forName("com.sun.tools.attach.VirtualMachine")
            val attachMethod = vmClass.getMethod("attach", String::class.java)
            val vm = attachMethod.invoke(null, pid.toString())
            try {
                val getAgentProps = vmClass.getMethod("getAgentProperties")
                val props = getAgentProps.invoke(vm) as? Properties
                var addr = props?.getProperty("com.sun.management.jmxremote.localConnectorAddress")
                if (addr.isNullOrBlank()) {
                    val startLocal = vmClass.getMethod("startLocalManagementAgent")
                    addr = startLocal.invoke(vm) as? String
                }
                addr
            } finally {
                runCatching { vmClass.getMethod("detach").invoke(vm) }
            }
        }.getOrNull()
    }

    private fun querySpringBootAdminMBean(mbsc: MBeanServerConnection, appName: String, pid: Long): ServerBaseConfig? {
        val names = mbsc.queryNames(ObjectName("org.springframework.boot:type=Admin,*"), null)
        val adminName = names.firstOrNull() ?: return null

        fun getProp(key: String): String? = runCatching {
            mbsc.invoke(adminName, "getProperty", arrayOf(key), arrayOf(String::class.java.name))?.toString()
        }.getOrNull()?.takeIf { it.isNotBlank() }

        val portStr = getProp("local.server.port") ?: getProp("server.port") ?: return null
        val port = portStr.toIntOrNull() ?: return null
        val servletCtx = getProp("server.servlet.context-path") ?: getProp("server.context-path") ?: ""
        val mvcServlet = getProp("spring.mvc.servlet.path") ?: ""
        val combinedCtx = mergeContextPaths(servletCtx, mvcServlet)
        val sslEnabled = getProp("server.ssl.enabled")?.equals("true", ignoreCase = true) == true

        return ServerBaseConfig(
            scheme = if (sslEnabled) "https" else "http",
            host = "localhost",
            port = port,
            contextPath = combinedCtx,
            appName = appName,
            detected = true,
            originType = UrlOriginType.RUNTIME_PROCESS,
            originSourceName = appName,
            originDetailTooltip = "运行态 JVM JMX MBean 读取 | 应用: $appName | PID: $pid"
        )
    }

    private fun queryTomcatConnectorMBean(mbsc: MBeanServerConnection, appName: String, pid: Long): ServerBaseConfig? {
        val connectors = mbsc.queryNames(ObjectName("Tomcat:type=Connector,*"), null)
            .ifEmpty { mbsc.queryNames(ObjectName("Catalina:type=Connector,*"), null) }
        val conn = connectors.firstOrNull() ?: return null

        val port = runCatching {
            (mbsc.getAttribute(conn, "localPort") ?: mbsc.getAttribute(conn, "port"))?.toString()?.toIntOrNull()
        }.getOrNull() ?: return null

        val scheme = runCatching { mbsc.getAttribute(conn, "scheme")?.toString() }.getOrNull() ?: "http"

        val webModules = mbsc.queryNames(ObjectName("Tomcat:j2eeType=WebModule,*"), null)
            .ifEmpty { mbsc.queryNames(ObjectName("Catalina:j2eeType=WebModule,*"), null) }
        var ctx = ""
        for (wm in webModules) {
            val rawPath = runCatching { mbsc.getAttribute(wm, "path")?.toString() }.getOrNull()
            if (!rawPath.isNullOrBlank() && rawPath != "/") {
                ctx = rawPath
                break
            }
            val canonical = wm.getKeyProperty("name") ?: ""
            val afterHost = canonical.substringAfter("//", "").substringAfter("/", "")
            if (afterHost.isNotBlank()) {
                ctx = "/$afterHost"
                break
            }
        }

        return ServerBaseConfig(
            scheme = scheme,
            host = "localhost",
            port = port,
            contextPath = ServerBaseConfig.normalizeContextPath(ctx),
            appName = appName,
            detected = true,
            originType = UrlOriginType.RUNTIME_PROCESS,
            originSourceName = appName,
            originDetailTooltip = "运行态 Tomcat MBean 读取 | 应用: $appName | PID: $pid"
        )
    }

    private data class RunConfigHints(
        val configName: String,
        val explicitPort: Int?,
        val explicitContextPath: String?,
        val activeProfiles: List<String>,
        val envAndVmVars: Map<String, String>,
        val module: Module?
    )

    private fun collectRunConfigHints(project: Project, controllerModule: Module?): List<RunConfigHints> {
        val settingsList = runCatching { RunManager.getInstance(project).allSettings }.getOrNull() ?: return emptyList()
        val sorted = settingsList.map { it.configuration }.sortedByDescending { cfg ->
            if (cfg is ModuleBasedConfiguration<*, *>) {
                val m = cfg.configurationModule.module
                when {
                    m == controllerModule -> 100
                    m != null && controllerModule != null && isModuleDependingOn(m, controllerModule) -> 85
                    else -> 10
                }
            } else 0
        }

        return sorted.map { cfg ->
            val rawArgs = extractArgsTextFromRunConfig(cfg)
            val port = Regex("""(?:--server\.port=|-Dserver\.port=)(\d+)""").find(rawArgs)?.groupValues?.get(1)?.toIntOrNull()
            val ctx = Regex("""(?:--server\.servlet\.context-path=|--server\.context-path=|-Dserver\.servlet\.context-path=|-Dserver\.context-path=)([^\s"']+)""")
                .find(rawArgs)?.groupValues?.get(1)
            val profilesStr = Regex("""(?:--spring\.profiles\.active=|-Dspring\.profiles\.active=)([^\s"']+)""")
                .find(rawArgs)?.groupValues?.get(1).orEmpty()
            val profiles = profilesStr.split(',').map { it.trim() }.filter { it.isNotEmpty() }

            val envMap = linkedMapOf<String, String>()
            extractEnvsFromRunConfig(cfg, envMap)
            Regex("""-D([a-zA-Z0-9_.-]+)=([^\s"']+)""").findAll(rawArgs).forEach { m ->
                envMap[m.groupValues[1]] = m.groupValues[2]
            }

            val mod = (cfg as? ModuleBasedConfiguration<*, *>)?.configurationModule?.module
            RunConfigHints(cfg.name, port, ctx, profiles, envMap, mod)
        }
    }

    private fun detectFromRunConfigurations(
        project: Project,
        controllerModule: Module?,
        trace: MutableList<String>
    ): ServerBaseConfig? {
        val hints = collectRunConfigHints(project, controllerModule)
        for (h in hints) {
            if (h.module != null && controllerModule != null && h.module != controllerModule && !isModuleDependingOn(h.module, controllerModule)) {
                continue
            }
            if (h.explicitPort != null || !h.explicitContextPath.isNullOrBlank()) {
                trace.add("[启动配置] 从 ${h.configName} 命令行参数提取到 port=${h.explicitPort}, ctx=${h.explicitContextPath}")
                return ServerBaseConfig(
                    port = h.explicitPort ?: 8080,
                    contextPath = ServerBaseConfig.normalizeContextPath(h.explicitContextPath),
                    appName = h.configName,
                    detected = true,
                    originType = UrlOriginType.RUN_CONFIG_ARGS,
                    originSourceName = h.configName,
                    originDetailTooltip = "IDEA 运行配置命令行/VM 参数 | 配置名: ${h.configName}"
                )
            }
        }
        return null
    }

    private fun collectNacosMetaOrLocalResult(
        project: Project,
        controllerModule: Module?,
        trace: MutableList<String>
    ): PendingEndpointDetection {
        val hints = collectRunConfigHints(project, controllerModule)
        val candidateModules = buildOrderedCandidateModules(project, controllerModule, hints)
        trace.add("[跨模块扫描] 候选模块顺序: ${candidateModules.joinToString(" -> ") { it.name }}")

        // 解析根 pom.xml 与模块 pom.xml 的 <properties>（用于展开 @...@ Maven 过滤占位符）
        val globalPomProps = collectProjectPomProperties(project, controllerModule)
        if (globalPomProps.isNotEmpty()) {
            trace.add("[Maven POM] 提取到 ${globalPomProps.size} 个 POM 属性可用于展开 @...@ 占位符")
        }

        var firstNacosPending: PendingEndpointDetection? = null
        var firstLocalResult: ServerBaseConfig? = null

        for (mod in candidateModules) {
            val modHint = hints.firstOrNull { it.module == mod }
            val envLookup = linkedMapOf<String, String>()
            envLookup.putAll(globalPomProps)
            collectModulePomProperties(mod, envLookup)
            modHint?.envAndVmVars?.let { envLookup.putAll(it) }

            val collected = collectModuleProperties(mod, modHint?.activeProfiles.orEmpty(), envLookup, trace)
            val props = collected.props
            if (props.isEmpty() && collected.extraNacosDataIds.isEmpty()) continue

            // 将本模块收集到的全部属性也放入占位符查找表，支持 YAML 同文件属性自引用（如 ${spring.cloud.nacos.discovery.server-addr}）
            val fullLookup = linkedMapOf<String, String>()
            fullLookup.putAll(props)
            fullLookup.putAll(envLookup)

            val localPort = props["server.port"]?.let { resolvePlaceholder(it, fullLookup) }?.toIntOrNull()
            val localServletCtx = (props["server.servlet.context-path"]
                ?: props["server.context-path"]
                ?: props["server.contextPath"])?.let { resolvePlaceholder(it, fullLookup) }
            val localMvc = props["spring.mvc.servlet.path"]?.let { resolvePlaceholder(it, fullLookup) }
            val localMergedCtx = mergeContextPaths(localServletCtx, localMvc)

            val localCfg = if (localPort != null || localMergedCtx.isNotBlank()) {
                val appLabel = modHint?.configName ?: mod.name
                val fileSrc = collected.matchedLocalSourceFiles.lastOrNull() ?: "application.yml"
                ServerBaseConfig(
                    port = localPort ?: 8080,
                    contextPath = localMergedCtx,
                    appName = appLabel,
                    detected = true,
                    originType = UrlOriginType.LOCAL_CONFIG_FILE,
                    originSourceName = fileSrc,
                    originDetailTooltip = "本地配置文件 | 模块: ${mod.name} | 命中文件: ${collected.matchedLocalSourceFiles.joinToString(", ")}"
                )
            } else null

            if (firstLocalResult == null && localCfg != null) {
                firstLocalResult = localCfg
            }

            val rawNacosAddr = props["spring.cloud.nacos.config.server-addr"]
                ?: props["spring.cloud.nacos.server-addr"]
                ?: props["spring.cloud.nacos.discovery.server-addr"]
            val nacosServerAddr = rawNacosAddr?.let { resolvePlaceholder(it, fullLookup) }

            if (!nacosServerAddr.isNullOrBlank() && firstNacosPending == null) {
                val ns = (props["spring.cloud.nacos.config.namespace"]
                    ?: props["spring.cloud.nacos.namespace"]).orEmpty().let { resolvePlaceholder(it, fullLookup) }
                val explicitConfigGroup = props["spring.cloud.nacos.config.group"]?.let { resolvePlaceholder(it, fullLookup) }
                val group = explicitConfigGroup?.ifBlank { "DEFAULT_GROUP" } ?: "DEFAULT_GROUP"
                val discoveryGroup = props["spring.cloud.nacos.discovery.group"]
                    ?.let { resolvePlaceholder(it, fullLookup) }.orEmpty().trim()
                val user = (props["spring.cloud.nacos.config.username"]
                    ?: props["spring.cloud.nacos.username"]).orEmpty().let { resolvePlaceholder(it, fullLookup) }
                val pwd = (props["spring.cloud.nacos.config.password"]
                    ?: props["spring.cloud.nacos.password"]).orEmpty().let { resolvePlaceholder(it, fullLookup) }
                val prefix = (props["spring.cloud.nacos.config.name"]
                    ?: props["spring.cloud.nacos.config.prefix"]
                    ?: props["spring.application.name"]).orEmpty().let { resolvePlaceholder(it, fullLookup) }
                val ext = (props["spring.cloud.nacos.config.file-extension"] ?: "properties")
                    .let { resolvePlaceholder(it, fullLookup) }

                val resolvedExtraIds = collected.extraNacosDataIds.map { resolvePlaceholder(it, fullLookup) }
                val resolvedExtraPairs = collected.extraNacosPairs.map { (d, g) ->
                    resolvePlaceholder(d, fullLookup) to resolvePlaceholder(g, fullLookup)
                }.toMutableList()

                // 若未显式指定 config.group，但指定了非默认的 discovery.group（如 group: spot），追加作为兜底候选分组
                if (explicitConfigGroup.isNullOrBlank() &&
                    discoveryGroup.isNotEmpty() &&
                    !discoveryGroup.equals("DEFAULT_GROUP", ignoreCase = true) &&
                    prefix.isNotBlank()
                ) {
                    val cleanExt = ext.trim().trimStart('.').ifBlank { "properties" }.lowercase()
                    for (p in collected.activeProfiles) {
                        if (p.isNotBlank()) {
                            resolvedExtraPairs.add("$prefix-${p.trim()}.$cleanExt" to discoveryGroup)
                        }
                    }
                    resolvedExtraPairs.add("$prefix.$cleanExt" to discoveryGroup)
                }

                val meta = NacosConnectionMeta(
                    serverAddr = nacosServerAddr,
                    namespace = ns,
                    group = group,
                    username = user,
                    password = pwd,
                    prefix = prefix,
                    fileExtension = ext,
                    activeProfiles = collected.activeProfiles,
                    extraDataIds = resolvedExtraIds,
                    extraConfigs = resolvedExtraPairs
                )
                trace.add(
                    "[模块 ${mod.name}] 提取到 Nacos 配置元数据: addr=$nacosServerAddr, ns=${ns.ifBlank { "public" }}, " +
                        "group=$group, prefix=$prefix, ext=$ext, profiles=${collected.activeProfiles}, auth=${if (user.isNotBlank()) "user=$user" else "免鉴权"}"
                )
                firstNacosPending = PendingEndpointDetection(
                    immediateConfig = ServerBaseConfig(detected = false),
                    pendingNacosMeta = meta,
                    appLabel = modHint?.configName ?: prefix.ifBlank { mod.name },
                    localFallbackPort = localPort,
                    localFallbackCtx = localMergedCtx,
                    localConfigResult = localCfg,
                    traceLines = trace
                )
                // 当前最高优先级关联模块已命中完整 Nacos 元数据，立即终止跨模块遍历，避免扫描无关模块
                break
            }
        }

        if (firstNacosPending != null) {
            return firstNacosPending.copy(
                localConfigResult = firstNacosPending.localConfigResult ?: firstLocalResult,
                traceLines = trace
            )
        }
        return PendingEndpointDetection(
            immediateConfig = firstLocalResult ?: ServerBaseConfig(detected = false),
            localConfigResult = firstLocalResult,
            traceLines = trace
        )
    }

    /**
     * 严格按依赖拓扑构建候选模块序：
     * 当前 Controller 所属模块 -> 关联当前模块的运行配置模块 -> 依赖当前模块的下游启动模块 -> 当前模块依赖的上游公共模块。
     * 绝不扫描无依赖关系的平行兄弟微服务模块（如 spot-gansu / spot-hebei 等）。
     */
    private fun buildOrderedCandidateModules(
        project: Project,
        controllerModule: Module?,
        hints: List<RunConfigHints>
    ): List<Module> {
        val ordered = linkedSetOf<Module>()
        val allModules = runCatching { ModuleManager.getInstance(project).modules.toList() }.getOrDefault(emptyList())

        if (controllerModule != null) {
            ordered.add(controllerModule)
            for (h in hints) {
                val m = h.module ?: continue
                if (m == controllerModule || isModuleDependingOn(m, controllerModule)) {
                    ordered.add(m)
                }
            }
            // 1. BFS 收集直接或传递依赖当前模块的下游启动模块（如 controller 在 *-biz，bootstrap.yml 在 *-boot）
            val downQueue = ArrayDeque<Module>()
            val downVisited = hashSetOf<Module>()
            downQueue.add(controllerModule)
            while (downQueue.isNotEmpty()) {
                val cur = downQueue.removeFirst()
                if (!downVisited.add(cur)) continue
                val directDependents = runCatching {
                    ModuleManager.getInstance(project).getModuleDependentModules(cur)
                }.getOrDefault(emptyList())
                for (dep in directDependents) {
                    ordered.add(dep)
                    if (dep !in downVisited) downQueue.add(dep)
                }
            }
            // 2. BFS 收集当前模块直接或传递依赖的上游公共模块（如公共配置放在 common-config 模块中）
            val upQueue = ArrayDeque<Module>()
            val upVisited = hashSetOf<Module>()
            upQueue.add(controllerModule)
            while (upQueue.isNotEmpty()) {
                val cur = upQueue.removeFirst()
                if (!upVisited.add(cur)) continue
                val deps = runCatching { ModuleRootManager.getInstance(cur).dependencies }.getOrDefault(emptyArray())
                for (d in deps) {
                    ordered.add(d)
                    if (d !in upVisited) upQueue.add(d)
                }
            }
            return ordered.toList()
        }

        // 仅当极端情况下无法定位 Controller 所属模块时，才回退扫描运行配置模块与项目模块
        for (h in hints) {
            h.module?.let { ordered.add(it) }
        }
        ordered.addAll(allModules)
        return ordered.toList()
    }

    internal data class YamlDocumentSegment(
        val rawText: String,
        val props: Map<String, String>
    ) {
        val profileCondition: String?
            get() = props["spring.config.activate.on-profile"] ?: props["spring.profiles"]
    }

    private data class LoadedConfigFile(
        val file: VirtualFile,
        val isCompiledOutput: Boolean,
        val isYaml: Boolean,
        val rawText: String,
        val yamlDocs: List<YamlDocumentSegment>,
        val flatProps: Map<String, String>
    )

    private data class CollectedModuleProps(
        val props: MutableMap<String, String>,
        val activeProfiles: List<String>,
        val extraNacosDataIds: List<String>,
        val extraNacosPairs: List<Pair<String, String>>,
        val matchedLocalSourceFiles: MutableList<String>
    )

    private fun collectModuleProperties(
        module: Module,
        explicitProfiles: List<String>,
        envVars: Map<String, String>,
        trace: MutableList<String>
    ): CollectedModuleProps {
        val allProps = linkedMapOf<String, String>()
        val extraDataIds = linkedSetOf<String>()
        val extraPairs = linkedSetOf<Pair<String, String>>()
        val matchedFiles = mutableListOf<String>()

        // 1. 严格优先读取源码资源目录 (src/main/resources 及其 config/ 子目录)，编译输出目录仅用于回填未解析的 @...@ 占位符
        val sourceDirs = linkedSetOf<VirtualFile>()
        val compiledDirs = linkedSetOf<VirtualFile>()
        val rootMgr = ModuleRootManager.getInstance(module)
        for (srcRoot in rootMgr.getSourceRoots(true)) {
            sourceDirs.add(srcRoot)
            srcRoot.findChild("config")?.let { sourceDirs.add(it) }
        }
        for (contentRoot in rootMgr.contentRoots) {
            contentRoot.findChild("config")?.let { sourceDirs.add(it) }
        }
        CompilerModuleExtension.getInstance(module)?.compilerOutputPath?.let { compiledDirs.add(it) }
        for (contentRoot in rootMgr.contentRoots) {
            contentRoot.findFileByRelativePath("target/classes")?.let { compiledDirs.add(it) }
            contentRoot.findFileByRelativePath("build/resources/main")?.let { compiledDirs.add(it) }
        }
        compiledDirs.removeAll(sourceDirs)

        val baseFileNames = listOf(
            "bootstrap.properties", "bootstrap.yml", "bootstrap.yaml",
            "application.properties", "application.yml", "application.yaml"
        )
        val loadedBaseFiles = loadOrderedConfigFiles(sourceDirs, compiledDirs, baseFileNames)
        if (loadedBaseFiles.isNotEmpty()) {
            val displayPaths = loadedBaseFiles.filter { !it.isCompiledOutput }.ifEmpty { loadedBaseFiles }
                .map { it.file.path.substringAfterLast(module.name).ifBlank { it.file.name } }
                .distinct()
            trace.add("[模块 ${module.name}] 读取基础配置: ${displayPaths.take(6).joinToString(", ")}")
        }

        // 第一阶段：仅合并无条件基础文档片段（过滤掉带 on-profile / spring.profiles 的条件文档块），确定真实的 activeProfiles
        for (cfg in loadedBaseFiles) {
            if (cfg.isYaml) {
                for (doc in cfg.yamlDocs) {
                    if (doc.profileCondition == null) {
                        mergePropsWithCompiledRule(doc.props, allProps, cfg.isCompiledOutput)
                        if (!cfg.isCompiledOutput) {
                            extractSharedConfigsAndMatchedFile(doc.rawText, cfg.file.name, extraDataIds, extraPairs, matchedFiles)
                        }
                    }
                }
            } else {
                val cond = cfg.flatProps["spring.config.activate.on-profile"] ?: cfg.flatProps["spring.profiles"]
                if (cond == null) {
                    mergePropsWithCompiledRule(cfg.flatProps, allProps, cfg.isCompiledOutput)
                    if (!cfg.isCompiledOutput) {
                        extractSharedConfigsAndMatchedFile(cfg.rawText, cfg.file.name, extraDataIds, extraPairs, matchedFiles)
                    }
                }
            }
        }

        val tempLookup = linkedMapOf<String, String>().apply {
            putAll(allProps)
            putAll(envVars)
        }
        val primaryProfiles = if (explicitProfiles.isNotEmpty()) {
            explicitProfiles
        } else {
            allProps["spring.profiles.active"]
                ?.let { resolvePlaceholder(it, tempLookup) }
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() && !it.startsWith("@") && !it.contains("${'$'}{") }
                ?: emptyList()
        }
        val includedProfiles = allProps["spring.profiles.include"]
            ?.let { resolvePlaceholder(it, tempLookup) }
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && !it.startsWith("@") && !it.contains("${'$'}{") }
            ?: emptyList()
        val activeProfiles = (primaryProfiles + includedProfiles).distinct()

        // 第二阶段 A：合并多文档配置文件中与当前 activeProfiles 精确匹配的条件文档片段（彻底丢弃其他环境块）
        for (cfg in loadedBaseFiles) {
            if (cfg.isYaml) {
                for (doc in cfg.yamlDocs) {
                    val rawCond = doc.profileCondition ?: continue
                    val resolvedCond = resolvePlaceholder(rawCond, tempLookup)
                    if (matchesProfileExpression(resolvedCond, activeProfiles)) {
                        mergePropsWithCompiledRule(doc.props, allProps, cfg.isCompiledOutput)
                        if (!cfg.isCompiledOutput) {
                            extractSharedConfigsAndMatchedFile(doc.rawText, cfg.file.name, extraDataIds, extraPairs, matchedFiles)
                        }
                    }
                }
            } else {
                val rawCond = cfg.flatProps["spring.config.activate.on-profile"] ?: cfg.flatProps["spring.profiles"] ?: continue
                val resolvedCond = resolvePlaceholder(rawCond, tempLookup)
                if (matchesProfileExpression(resolvedCond, activeProfiles)) {
                    mergePropsWithCompiledRule(cfg.flatProps, allProps, cfg.isCompiledOutput)
                    if (!cfg.isCompiledOutput) {
                        extractSharedConfigsAndMatchedFile(cfg.rawText, cfg.file.name, extraDataIds, extraPairs, matchedFiles)
                    }
                }
            }
        }

        // 第二阶段 B：按生效的 activeProfiles 依次加载外部独立环境配置文件 (bootstrap-{profile}.yml / application-{profile}.yml)
        for (profile in activeProfiles) {
            val profileFileNames = listOf(
                "bootstrap-$profile.properties", "bootstrap-$profile.yml", "bootstrap-$profile.yaml",
                "application-$profile.properties", "application-$profile.yml", "application-$profile.yaml"
            )
            val loadedProfileFiles = loadOrderedConfigFiles(sourceDirs, compiledDirs, profileFileNames)
            for (cfg in loadedProfileFiles) {
                if (cfg.isYaml) {
                    for (doc in cfg.yamlDocs) {
                        val rawCond = doc.profileCondition
                        val resolvedCond = rawCond?.let { resolvePlaceholder(it, tempLookup) }
                        if (resolvedCond == null || matchesProfileExpression(resolvedCond, activeProfiles)) {
                            mergePropsWithCompiledRule(doc.props, allProps, cfg.isCompiledOutput)
                            if (!cfg.isCompiledOutput) {
                                extractSharedConfigsAndMatchedFile(doc.rawText, cfg.file.name, extraDataIds, extraPairs, matchedFiles)
                            }
                        }
                    }
                } else {
                    val rawCond = cfg.flatProps["spring.config.activate.on-profile"] ?: cfg.flatProps["spring.profiles"]
                    val resolvedCond = rawCond?.let { resolvePlaceholder(it, tempLookup) }
                    if (resolvedCond == null || matchesProfileExpression(resolvedCond, activeProfiles)) {
                        mergePropsWithCompiledRule(cfg.flatProps, allProps, cfg.isCompiledOutput)
                        if (!cfg.isCompiledOutput) {
                            extractSharedConfigsAndMatchedFile(cfg.rawText, cfg.file.name, extraDataIds, extraPairs, matchedFiles)
                        }
                    }
                }
            }
        }

        allProps["spring.config.import"]?.let { importVal ->
            Regex("""nacos:([^\s?,;]+)""").findAll(importVal).forEach { m ->
                extraDataIds.add(m.groupValues[1])
            }
        }

        return CollectedModuleProps(allProps, activeProfiles, extraDataIds.toList(), extraPairs.toList(), matchedFiles)
    }

    private fun loadOrderedConfigFiles(
        sourceDirs: Set<VirtualFile>,
        compiledDirs: Set<VirtualFile>,
        fileNames: List<String>
    ): List<LoadedConfigFile> {
        val list = mutableListOf<LoadedConfigFile>()
        fun loadFrom(dirs: Set<VirtualFile>, isCompiled: Boolean) {
            for (dir in dirs) {
                for (name in fileNames) {
                    val vf = dir.findChild(name) ?: continue
                    runCatching {
                        val text = String(vf.contentsToByteArray(), StandardCharsets.UTF_8)
                        val isYaml = !vf.name.endsWith(".properties", ignoreCase = true)
                        if (isYaml) {
                            list.add(LoadedConfigFile(vf, isCompiled, true, text, parseYamlDocuments(text), emptyMap()))
                        } else {
                            val map = linkedMapOf<String, String>()
                            parsePropertiesIntoMap(text, map)
                            list.add(LoadedConfigFile(vf, isCompiled, false, text, emptyList(), map))
                        }
                    }
                }
            }
        }
        loadFrom(sourceDirs, isCompiled = false)
        loadFrom(compiledDirs, isCompiled = true)
        return list
    }

    /**
     * 属性合并规则：
     * - 源码目录配置文件 (isCompiledOutput == false)：正常按 Spring 加载顺序覆盖更新；
     * - 编译目录配置文件 (isCompiledOutput == true)：仅当源码目录中已存在同名键且该值仍包含未展开的 @...@ 占位符时，才用编译过滤值回填，
     *   或者当模块完全没有源码资源文件（纯字节码目录）时兜底填入，彻底杜绝陈旧 target/classes 覆盖源码最新改动。
     */
    private fun mergePropsWithCompiledRule(
        incoming: Map<String, String>,
        target: MutableMap<String, String>,
        isCompiledOutput: Boolean
    ) {
        if (!isCompiledOutput) {
            target.putAll(incoming)
            return
        }
        val targetWasEmpty = target.isEmpty()
        for ((k, v) in incoming) {
            val existing = target[k]
            if (existing != null && existing.contains("@") && !v.contains("@")) {
                target[k] = v
            } else if (targetWasEmpty && existing == null) {
                target[k] = v
            }
        }
    }

    private fun extractSharedConfigsAndMatchedFile(
        segmentText: String,
        fileName: String,
        extraDataIds: MutableSet<String>,
        extraPairs: MutableSet<Pair<String, String>>,
        matchedFiles: MutableList<String>
    ) {
        val idMatches = Regex("""data-?[iI]d:\s*["']?([^\s"']+)["']?""").findAll(segmentText).toList()
        for (m in idMatches) {
            val dId = m.groupValues[1]
            extraDataIds.add(dId)
            val window = segmentText.substring(m.range.first, (m.range.last + 120).coerceAtMost(segmentText.length))
            val grp = Regex("""group:\s*["']?([^\s"']+)["']?""").find(window)?.groupValues?.get(1)
            if (!grp.isNullOrBlank()) {
                extraPairs.add(dId to grp)
            }
        }
        if ((segmentText.contains("server.port") || segmentText.contains("port:") ||
                segmentText.contains("context-path") || segmentText.contains("contextPath")) &&
            fileName !in matchedFiles
        ) {
            matchedFiles.add(fileName)
        }
    }

    private fun collectProjectPomProperties(project: Project, controllerModule: Module?): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val baseDir = project.basePath?.let { com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(it) }
        baseDir?.findChild("pom.xml")?.let { parsePomFileInto(it, result) }
        controllerModule?.let { collectModulePomProperties(it, result) }
        return result
    }

    private fun collectModulePomProperties(module: Module, target: MutableMap<String, String>) {
        for (root in ModuleRootManager.getInstance(module).contentRoots) {
            root.findChild("pom.xml")?.let { parsePomFileInto(it, target) }
            root.parent?.findChild("pom.xml")?.let { parsePomFileInto(it, target) }
        }
    }

    private fun parsePomFileInto(pomFile: VirtualFile, target: MutableMap<String, String>) {
        runCatching {
            val xml = String(pomFile.contentsToByteArray(), StandardCharsets.UTF_8)
            // 提取顶层 <properties>...</properties>
            val propsBlock = Regex("""<properties>(.*?)</properties>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml)
                .map { it.groupValues[1] }
                .toList()
            for (block in propsBlock) {
                Regex("""<([a-zA-Z0-9_.-]+)>([^<]+)</\1>""").findAll(block).forEach { tag ->
                    target.putIfAbsent(tag.groupValues[1].trim(), tag.groupValues[2].trim())
                }
            }
            // 提取默认激活的 Maven Profile 属性覆盖
            Regex("""<profile>(.*?)</profile>""", RegexOption.DOT_MATCHES_ALL).findAll(xml).forEach { pm ->
                val pXml = pm.groupValues[1]
                if (pXml.contains("<activeByDefault>true</activeByDefault>")) {
                    Regex("""<properties>(.*?)</properties>""", RegexOption.DOT_MATCHES_ALL).find(pXml)?.let { pb ->
                        Regex("""<([a-zA-Z0-9_.-]+)>([^<]+)</\1>""").findAll(pb.groupValues[1]).forEach { tag ->
                            target[tag.groupValues[1].trim()] = tag.groupValues[2].trim()
                        }
                    }
                }
            }
        }
    }

    private fun extractArgsTextFromRunConfig(cfg: RunConfiguration): String {
        val sb = StringBuilder()
        for (methodName in listOf("getVMParameters", "getProgramParameters", "getActiveProfiles")) {
            runCatching {
                val v = cfg.javaClass.getMethod(methodName).invoke(cfg)?.toString()
                if (!v.isNullOrBlank()) {
                    if (methodName == "getActiveProfiles") sb.append(" --spring.profiles.active=").append(v)
                    else sb.append(' ').append(v)
                }
            }
        }
        if (cfg is JavaParameters) {
            sb.append(' ').append(cfg.vmParametersList.parametersString)
            sb.append(' ').append(cfg.programParametersList.parametersString)
        }
        return sb.toString()
    }

    private fun extractEnvsFromRunConfig(cfg: RunConfiguration, target: MutableMap<String, String>) {
        runCatching {
            val envs = cfg.javaClass.getMethod("getEnvs").invoke(cfg) as? Map<*, *>
            envs?.forEach { (k, v) ->
                if (k != null && v != null) target[k.toString()] = v.toString()
            }
        }
    }

    internal fun resolvePlaceholder(raw: String, lookupVars: Map<String, String> = emptyMap()): String {
        var result = raw.trim()
        repeat(4) {
            val step1 = MAVEN_AT_PLACEHOLDER.replace(result) { m ->
                val key = m.groupValues[1].trim()
                lookupVars[key] ?: System.getenv(key) ?: m.value
            }
            val step2 = PLACEHOLDER_WITH_DEFAULT.replace(step1) { m ->
                val varName = m.groupValues[1].trim()
                lookupVars[varName] ?: System.getenv(varName) ?: m.groupValues[2]
            }
            val step3 = PLACEHOLDER_SIMPLE.replace(step2) { m ->
                val varName = m.groupValues[1].trim()
                lookupVars[varName] ?: System.getenv(varName) ?: m.value
            }
            if (step3 == result) return result
            result = step3
        }
        return result
    }

    internal fun mergeContextPaths(servletCtx: String?, mvcPath: String?): String {
        val a = ServerBaseConfig.normalizeContextPath(servletCtx)
        val b = ServerBaseConfig.normalizeContextPath(mvcPath)
        return ServerBaseConfig.normalizeContextPath("$a$b")
    }

    internal fun parsePropertiesContent(content: String): Pair<Int?, String?> {
        val map = linkedMapOf<String, String>()
        parsePropertiesIntoMap(content, map)
        val port = map["server.port"]?.let { resolvePlaceholder(it, map) }?.toIntOrNull()
        val ctx = (map["server.servlet.context-path"]
            ?: map["server.context-path"]
            ?: map["server.contextPath"])?.let { resolvePlaceholder(it, map) }
        val mvc = map["spring.mvc.servlet.path"]?.let { resolvePlaceholder(it, map) }
        val merged = mergeContextPaths(ctx, mvc).ifEmpty { null }
        return port to merged
    }

    internal fun parseYamlContent(content: String, activeProfiles: List<String> = emptyList()): Pair<Int?, String?> {
        val (map, _) = mergeYamlPropertiesForProfiles(content, activeProfiles)
        val port = map["server.port"]?.let { resolvePlaceholder(it, map) }?.toIntOrNull()
        val ctx = (map["server.servlet.context-path"]
            ?: map["server.context-path"]
            ?: map["server.contextPath"])?.let { resolvePlaceholder(it, map) }
        val mvc = map["spring.mvc.servlet.path"]?.let { resolvePlaceholder(it, map) }
        val merged = mergeContextPaths(ctx, mvc).ifEmpty { null }
        return port to merged
    }

    private fun parsePropertiesIntoMap(content: String, target: MutableMap<String, String>) {
        val props = Properties()
        props.load(InputStreamReader(content.byteInputStream(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
        for (name in props.stringPropertyNames()) {
            target[name.trim()] = props.getProperty(name).trim()
        }
    }

    internal fun parseYamlIntoMap(content: String, target: MutableMap<String, String>) {
        val (merged, _) = mergeYamlPropertiesForProfiles(content)
        target.putAll(merged)
    }

    internal fun mergeYamlPropertiesForProfiles(
        content: String,
        explicitProfiles: List<String> = emptyList(),
        envVars: Map<String, String> = emptyMap()
    ): Pair<Map<String, String>, List<String>> {
        val docs = parseYamlDocuments(content)
        val merged = linkedMapOf<String, String>()

        // 第一阶段：仅合并无条件基础文档片段
        for (doc in docs) {
            if (doc.profileCondition == null) {
                merged.putAll(doc.props)
            }
        }

        val lookup = linkedMapOf<String, String>().apply {
            putAll(merged)
            putAll(envVars)
        }
        val primary = if (explicitProfiles.isNotEmpty()) {
            explicitProfiles
        } else {
            merged["spring.profiles.active"]
                ?.let { resolvePlaceholder(it, lookup) }
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() && !it.startsWith("@") && !it.contains("${'$'}{") }
                ?: emptyList()
        }
        val included = merged["spring.profiles.include"]
            ?.let { resolvePlaceholder(it, lookup) }
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && !it.startsWith("@") && !it.contains("${'$'}{") }
            ?: emptyList()
        val activeProfiles = (primary + included).distinct()

        // 第二阶段：仅合并与当前激活环境匹配的条件文档片段
        for (doc in docs) {
            val rawCond = doc.profileCondition ?: continue
            val resolvedCond = resolvePlaceholder(rawCond, lookup)
            if (matchesProfileExpression(resolvedCond, activeProfiles)) {
                merged.putAll(doc.props)
            }
        }

        return merged to activeProfiles
    }

    internal fun parseYamlDocuments(content: String): List<YamlDocumentSegment> {
        val documents = mutableListOf<YamlDocumentSegment>()
        var segmentLines = mutableListOf<String>()
        var currentMap = linkedMapOf<String, String>()
        var keyStack = mutableListOf<Pair<Int, String>>()
        var seenTopLevelKeys = hashSetOf<String>()

        fun flushSegment() {
            if (currentMap.isNotEmpty() || segmentLines.any { it.isNotBlank() && !it.trimStart().startsWith("#") }) {
                documents.add(YamlDocumentSegment(segmentLines.joinToString("\n"), currentMap))
            }
            segmentLines = mutableListOf()
            currentMap = linkedMapOf()
            keyStack = mutableListOf()
            seenTopLevelKeys = hashSetOf()
        }

        for (rawLine in content.lines()) {
            val trimmedStart = rawLine.trimStart()
            if (trimmedStart == "---" || trimmedStart.startsWith("--- ") || trimmedStart == "...") {
                flushSegment()
                continue
            }
            if (trimmedStart.isEmpty() || trimmedStart.startsWith("#")) {
                segmentLines.add(rawLine)
                continue
            }

            // 仅截断空白后的 # 注释，避免误切包含 # 的密码或 URL
            val noComment = rawLine.replace(Regex("""\s+#.*$"""), "")
            if (noComment.isBlank()) {
                segmentLines.add(rawLine)
                continue
            }

            val rawIndent = noComment.takeWhile { it == ' ' }.length
            var trimmed = noComment.trim()
            var effectiveIndent = rawIndent
            val isListItem = trimmed.startsWith("- ")
            if (isListItem) {
                trimmed = trimmed.removePrefix("- ").trimStart()
                effectiveIndent += 2
            }

            val colonIdx = trimmed.indexOf(':')
            if (colonIdx <= 0) {
                segmentLines.add(rawLine)
                continue
            }

            val key = trimmed.substring(0, colonIdx).trim().trim('"', '\'')
            val valuePart = trimmed.substring(colonIdx + 1).trim().trim('"', '\'')

            // 容错切分：若开发者漏写 --- 直接在同一文件连续编写多个顶层 spring: 环境块，检测到重复顶层 spring: 时自动开启新文档段
            if (rawIndent == 0 && !isListItem && valuePart.isEmpty() && key == "spring" &&
                (seenTopLevelKeys.contains("spring") ||
                    currentMap.containsKey("spring.config.activate.on-profile") ||
                    currentMap.containsKey("spring.profiles"))
            ) {
                flushSegment()
            }

            if (rawIndent == 0 && !isListItem) {
                seenTopLevelKeys.add(key)
            }

            segmentLines.add(rawLine)

            while (keyStack.isNotEmpty() && keyStack.last().first >= effectiveIndent) {
                keyStack.removeAt(keyStack.lastIndex)
            }
            keyStack.add(effectiveIndent to key)

            if (valuePart.isNotEmpty()) {
                currentMap[keyStack.joinToString(".") { it.second }] = valuePart
            }
        }
        flushSegment()
        return documents
    }

    internal fun matchesProfileExpression(expr: String, activeProfiles: List<String>): Boolean {
        val cleaned = expr.trim().trim('[', ']', '"', '\'').trim()
        if (cleaned.isEmpty()) return false
        val effective = if (activeProfiles.isEmpty()) {
            setOf("default")
        } else {
            activeProfiles.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }

        val commaTerms = cleaned.split(',').map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }
        if (commaTerms.isEmpty()) return false

        fun evalAndExpr(subExpr: String): Boolean {
            val orBranches = subExpr.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            if (orBranches.isEmpty()) return false
            return orBranches.any { branch ->
                val andFactors = branch.split('&').map { it.trim().trim('(', ')', ' ') }.filter { it.isNotEmpty() }
                andFactors.isNotEmpty() && andFactors.all { factor ->
                    if (factor.startsWith("!")) {
                        val target = factor.removePrefix("!").trim()
                        target.isNotEmpty() && target !in effective
                    } else {
                        factor in effective
                    }
                }
            }
        }

        // 遵循 Spring Profiles 规则：若所有逗号项均为取反条件（如 "!dev, !test"），需全部成立；否则任一项成立即激活
        val allNegated = commaTerms.all { it.startsWith("!") }
        return if (allNegated) {
            commaTerms.all { evalAndExpr(it) }
        } else {
            commaTerms.any { evalAndExpr(it) }
        }
    }
}
