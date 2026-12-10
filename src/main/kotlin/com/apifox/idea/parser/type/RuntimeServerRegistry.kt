package com.apifox.idea.parser.type

import com.intellij.execution.ExecutionListener
import com.intellij.execution.configurations.ModuleBasedConfiguration
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class DetectedRuntimeServer(
    val scheme: String,
    val port: Int,
    val contextPath: String,
    val appName: String,
    val pid: Long? = null,
    val moduleName: String? = null,
    val workingDir: String? = null,
    val mainClass: String? = null,
    val isDebug: Boolean = false
)

enum class RuntimeServerEventKind {
    STARTED_OR_UPDATED,
    TERMINATED
}

data class RuntimeServerEvent(
    val kind: RuntimeServerEventKind,
    val runName: String,
    val moduleName: String? = null,
    val mainClass: String? = null,
    val port: Int? = null
)

/**
 * 项目级运行态 Web 容器端口与上下文注册中心：
 * 实时监听 IDEA 内启动/停止的进程控制台日志并绑定精确的模块归属、工作目录、启动类与 Debug 状态，
 * 避免多微服务并行运行时的端口与上下文路径串台，并在进程终止时即时推送切换通知。
 */
@Service(Service.Level.PROJECT)
class RuntimeServerRegistry {

    private data class RunProcessMeta(
        val moduleName: String? = null,
        val workingDir: String? = null,
        var mainClass: String? = null,
        val isDebug: Boolean = false
    )

    private val serversByRunName = ConcurrentHashMap<String, DetectedRuntimeServer>()
    private val serversByHandlerHash = ConcurrentHashMap<Int, DetectedRuntimeServer>()
    private val handlerByRunName = ConcurrentHashMap<String, ProcessHandler>()
    private val metaByHandlerHash = ConcurrentHashMap<Int, RunProcessMeta>()
    private val listeners = CopyOnWriteArrayList<(RuntimeServerEvent) -> Unit>()

    fun addStateListener(listener: (RuntimeServerEvent) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: (RuntimeServerEvent) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners(event: RuntimeServerEvent) {
        for (listener in listeners) {
            runCatching { listener(event) }
        }
    }

    private fun isDeadHandler(handler: ProcessHandler?): Boolean {
        return handler != null && (handler.isProcessTerminated || handler.isProcessTerminating)
    }

    fun registerRunMetadata(
        runName: String,
        handler: ProcessHandler,
        moduleName: String? = null,
        workingDir: String? = null,
        mainClass: String? = null,
        isDebug: Boolean = false
    ) {
        val hash = System.identityHashCode(handler)
        handlerByRunName[runName] = handler
        val detectedDebug = isDebug ||
            ((handler as? OSProcessHandler)?.commandLine?.contains("-agentlib:jdwp", ignoreCase = true) == true)
        metaByHandlerHash[hash] = RunProcessMeta(
            moduleName = moduleName?.takeIf { it.isNotBlank() },
            workingDir = workingDir?.takeIf { it.isNotBlank() },
            mainClass = mainClass?.takeIf { it.isNotBlank() },
            isDebug = detectedDebug
        )
    }

    fun recordOutputLine(
        runName: String,
        handler: ProcessHandler,
        line: String,
        moduleName: String? = null,
        workingDir: String? = null,
        mainClass: String? = null,
        isDebug: Boolean = false
    ) {
        if (isDeadHandler(handler)) return

        val hash = System.identityHashCode(handler)
        handlerByRunName[runName] = handler
        val existingMeta = metaByHandlerHash[hash]

        // 识别 Spring Boot 启动完成日志行中的启动类简名（Started XxxApplication in ... seconds）
        val startedAppClass = STARTED_CLASS_PATTERN.find(line)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        val resolvedModule = moduleName?.takeIf { it.isNotBlank() } ?: existingMeta?.moduleName
        val resolvedWorkDir = workingDir?.takeIf { it.isNotBlank() } ?: existingMeta?.workingDir
        val resolvedMain = mainClass?.takeIf { it.isNotBlank() }
            ?: existingMeta?.mainClass
            ?: startedAppClass
        val resolvedDebug = isDebug ||
            (existingMeta?.isDebug == true) ||
            ((handler as? OSProcessHandler)?.commandLine?.contains("-agentlib:jdwp", ignoreCase = true) == true)

        if (existingMeta == null ||
            (startedAppClass != null && existingMeta.mainClass.isNullOrBlank()) ||
            (resolvedDebug && !existingMeta.isDebug)
        ) {
            metaByHandlerHash[hash] = RunProcessMeta(resolvedModule, resolvedWorkDir, resolvedMain, resolvedDebug)
        }

        // 若此前已记录过服务端口但缺少 mainClass 或 debug 标记，补充更新之
        if (startedAppClass != null || resolvedDebug) {
            serversByHandlerHash[hash]?.let { cur ->
                val needClass = startedAppClass != null && cur.mainClass.isNullOrBlank()
                val needDebug = resolvedDebug && !cur.isDebug
                if (needClass || needDebug) {
                    val updated = cur.copy(
                        mainClass = if (needClass) startedAppClass else cur.mainClass,
                        isDebug = cur.isDebug || resolvedDebug
                    )
                    serversByHandlerHash[hash] = updated
                    serversByRunName[runName] = updated
                }
            }
        }

        val parsed = parseWebServerStartupLog(line) ?: return
        val pid = runCatching {
            (handler as? OSProcessHandler)?.process?.pid()
        }.getOrNull()
        val normCtx = ServerBaseConfig.normalizeContextPath(parsed.third)
        val info = DetectedRuntimeServer(
            scheme = parsed.first,
            port = parsed.second,
            contextPath = normCtx,
            appName = runName,
            pid = pid,
            moduleName = resolvedModule,
            workingDir = resolvedWorkDir,
            mainClass = resolvedMain,
            isDebug = resolvedDebug
        )
        val prev = serversByHandlerHash[hash] ?: serversByRunName[runName]
        serversByRunName[runName] = info
        serversByHandlerHash[hash] = info

        if (prev == null ||
            prev.port != info.port ||
            prev.contextPath != info.contextPath ||
            prev.scheme != info.scheme
        ) {
            notifyListeners(
                RuntimeServerEvent(
                    kind = RuntimeServerEventKind.STARTED_OR_UPDATED,
                    runName = runName,
                    moduleName = resolvedModule,
                    mainClass = resolvedMain,
                    port = info.port
                )
            )
        }
    }

    fun remove(runName: String, handler: ProcessHandler) {
        val hash = System.identityHashCode(handler)
        val removedByHash = serversByHandlerHash.remove(hash)
        val removedMeta = metaByHandlerHash.remove(hash)

        val curHandler = handlerByRunName[runName]
        var removedServer: DetectedRuntimeServer? = removedByHash
        var removedActiveHandler = false
        if (curHandler == null || curHandler === handler) {
            val byName = serversByRunName.remove(runName)
            if (removedServer == null) {
                removedServer = byName
            }
            if (handlerByRunName.remove(runName) != null) {
                removedActiveHandler = true
            }
        }

        if (removedServer != null || removedActiveHandler || removedMeta != null) {
            notifyListeners(
                RuntimeServerEvent(
                    kind = RuntimeServerEventKind.TERMINATED,
                    runName = runName,
                    moduleName = removedServer?.moduleName ?: removedMeta?.moduleName,
                    mainClass = removedServer?.mainClass ?: removedMeta?.mainClass,
                    port = removedServer?.port
                )
            )
        }
    }

    /**
     * 清理已终止或正在终止进程的残留缓存，避免重新探测时命中已关闭服务的历史监听状态。
     */
    fun pruneTerminatedProcesses() {
        val deadEntries = handlerByRunName.entries
            .filter { (_, h) -> isDeadHandler(h) }
            .map { it.key to it.value }
        for ((name, handler) in deadEntries) {
            remove(name, handler)
        }
    }

    fun getByHandler(handler: ProcessHandler): DetectedRuntimeServer? {
        if (isDeadHandler(handler)) {
            pruneTerminatedProcesses()
            return null
        }
        return serversByHandlerHash[System.identityHashCode(handler)]
    }

    fun getByRunName(runName: String): DetectedRuntimeServer? {
        val h = handlerByRunName[runName]
        if (isDeadHandler(h)) {
            if (h != null) remove(runName, h)
            return null
        }
        return serversByRunName[runName]
    }

    fun allServers(): Collection<DetectedRuntimeServer> {
        pruneTerminatedProcesses()
        return serversByRunName.values.toList()
    }

    fun hasActiveDebugProcess(): Boolean {
        pruneTerminatedProcesses()
        for ((runName, h) in handlerByRunName) {
            if (isDeadHandler(h)) continue
            val hash = System.identityHashCode(h)
            val meta = metaByHandlerHash[hash]
            val srv = serversByHandlerHash[hash] ?: serversByRunName[runName]
            if (meta?.isDebug == true || srv?.isDebug == true) return true
            val cmd = runCatching { (h as? OSProcessHandler)?.commandLine }.getOrNull().orEmpty()
            if (cmd.contains("-agentlib:jdwp", ignoreCase = true)) return true
        }
        return serversByRunName.entries.any { (name, srv) ->
            !isDeadHandler(handlerByRunName[name]) && srv.isDebug
        }
    }

    internal fun registerServerForTest(runName: String, server: DetectedRuntimeServer) {
        serversByRunName[runName] = server
    }

    internal fun clearAllForTest() {
        serversByRunName.clear()
        serversByHandlerHash.clear()
        handlerByRunName.clear()
        metaByHandlerHash.clear()
        listeners.clear()
    }

    companion object {
        private val TOMCAT_PATTERN = Regex(
            """Tomcat started on port(?:\(s\))?:?\s*(\d+)\s*\((https?)[^)]*\)(?:\s+with context path '([^']*)')?"""
        )
        private val UNDERTOW_JETTY_PATTERN = Regex(
            """(?:Undertow|Jetty) started on port(?:\(s\))?:?\s*(\d+)\s*\((https?)[^)]*\)(?:\s+with context path '([^']*)')?"""
        )
        private val NETTY_PATTERN = Regex(
            """Netty started on port(?:\(s\))?:?\s*(\d+)"""
        )
        private val SOLON_PATTERN = Regex(
            """(https?)://(?:localhost|127\.0\.0\.1|0\.0\.0\.0):(\d+)(/[^\s'"]*)?"""
        )
        private val STARTED_CLASS_PATTERN = Regex(
            """Started\s+([A-Za-z0-9_$]+)\s+in\s+[\d.]+\s+seconds"""
        )

        fun getInstance(project: Project): RuntimeServerRegistry {
            return project.getService(RuntimeServerRegistry::class.java)
        }

        /**
         * 从单行或完整控制台输出中反向提取最后一次 Web 容器启动监听信息（scheme, port, contextPath）。
         */
        fun parseWebServerStartupLog(text: String): Triple<String, Int, String>? {
            if (text.isBlank()) return null

            TOMCAT_PATTERN.findAll(text).lastOrNull()?.let { m ->
                val port = m.groupValues[1].toIntOrNull() ?: return@let
                val scheme = m.groupValues[2].ifBlank { "http" }
                val ctx = m.groupValues.getOrElse(3) { "" }
                return Triple(scheme, port, ctx)
            }

            UNDERTOW_JETTY_PATTERN.findAll(text).lastOrNull()?.let { m ->
                val port = m.groupValues[1].toIntOrNull() ?: return@let
                val scheme = m.groupValues[2].ifBlank { "http" }
                val ctx = m.groupValues.getOrElse(3) { "" }
                return Triple(scheme, port, ctx)
            }

            NETTY_PATTERN.findAll(text).lastOrNull()?.let { m ->
                val port = m.groupValues[1].toIntOrNull() ?: return@let
                return Triple("http", port, "")
            }

            SOLON_PATTERN.findAll(text).lastOrNull()?.let { m ->
                val scheme = m.groupValues[1].ifBlank { "http" }
                val port = m.groupValues[2].toIntOrNull() ?: return@let
                val ctx = m.groupValues.getOrElse(3) { "" }
                return Triple(scheme, port, ctx)
            }

            return null
        }
    }
}

/**
 * 订阅 IDEA ExecutionManager.EXECUTION_TOPIC：
 * 在任何运行/调试配置启动时挂载输出监听，自动绑定所属模块、捕获端口与上下文路径并在终止时清理与广播事件。
 */
class RuntimeProcessExecutionListener(private val project: Project) : ExecutionListener {

    override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
        val profile = env.runProfile
        val runName = profile.name
        val moduleName = (profile as? ModuleBasedConfiguration<*, *>)?.configurationModule?.module?.name
        val workingDir = extractProfileStringProp(profile, "getWorkingDirectory")
        val mainClass = extractProfileStringProp(profile, "getMainClassName", "getRunClass", "getSpringBootMainClass")
        val isDebug = executorId.equals("Debug", ignoreCase = true) ||
            ((handler as? OSProcessHandler)?.commandLine?.contains("-agentlib:jdwp", ignoreCase = true) == true)

        val registry = RuntimeServerRegistry.getInstance(project)
        registry.registerRunMetadata(runName, handler, moduleName, workingDir, mainClass, isDebug)
        val lineBuffer = StringBuilder()

        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                val chunk = event.text ?: return
                lineBuffer.append(chunk)
                while (true) {
                    val nl = lineBuffer.indexOf('\n')
                    if (nl < 0) break
                    val line = lineBuffer.substring(0, nl)
                    lineBuffer.delete(0, nl + 1)
                    registry.recordOutputLine(runName, handler, line, moduleName, workingDir, mainClass, isDebug)
                }
                if (lineBuffer.length > 2048) {
                    registry.recordOutputLine(runName, handler, lineBuffer.toString(), moduleName, workingDir, mainClass, isDebug)
                    lineBuffer.clear()
                }
            }

            override fun processWillTerminate(event: ProcessEvent, willBeDestroyed: Boolean) {
                registry.remove(runName, handler)
            }

            override fun processTerminated(event: ProcessEvent) {
                if (lineBuffer.isNotEmpty()) {
                    lineBuffer.clear()
                }
                registry.remove(runName, handler)
            }
        })
    }

    override fun processTerminating(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
        RuntimeServerRegistry.getInstance(project).remove(env.runProfile.name, handler)
    }

    override fun processTerminated(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler, exitCode: Int) {
        RuntimeServerRegistry.getInstance(project).remove(env.runProfile.name, handler)
    }

    private fun extractProfileStringProp(profile: Any, vararg methodNames: String): String? {
        for (m in methodNames) {
            val valStr = runCatching { profile.javaClass.getMethod(m).invoke(profile)?.toString() }.getOrNull()
            if (!valStr.isNullOrBlank()) return valStr.trim()
        }
        return null
    }
}
