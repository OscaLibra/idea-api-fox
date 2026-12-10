package com.apifox.idea.ui.toolwindow

import com.apifox.idea.model.*
import com.apifox.idea.navigation.SafeEndpointParser
import com.apifox.idea.parser.spi.FrameworkEndpointDispatcher
import com.apifox.idea.parser.type.ProjectPortDetector
import com.apifox.idea.parser.type.RuntimeServerEvent
import com.apifox.idea.parser.type.RuntimeServerEventKind
import com.apifox.idea.parser.type.RuntimeServerRegistry
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.apifox.idea.ui.common.*
import com.apifox.idea.ui.request.AuthConfigPanel
import com.apifox.idea.ui.request.EndpointTabPanel
import com.apifox.idea.util.ExportAndCurlUtils
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.table.JBTable
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElement
import java.awt.*
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.*
import javax.swing.table.DefaultTableModel

/**
 * IdeaApiFox 右侧 ToolWindow 工厂与 UI 2.0 主工作台容器。
 */
class ApiFoxToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val mainPanel = ApiFoxMainPanel.getOrCreate(project)
        val content = ContentFactory.getInstance().createContent(mainPanel, "", false)
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        const val TOOL_WINDOW_ID = "IdeaApiFox"

        fun openEndpointInToolWindow(project: Project, endpoint: ApiEndpointModel) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
            val panel = ApiFoxMainPanel.getOrCreate(project)
            tw.activate {
                panel.openOrFocusEndpoint(endpoint)
            }
        }
    }
}

class ApiFoxMainPanel private constructor(private val project: Project) : JBPanel<ApiFoxMainPanel>(BorderLayout()) {

    private val settings = IdeaApiFoxSettingsState.getInstance(project)
    private var currentTier: WidthTier = WidthTier.WIDE
    private val runtimeRefreshLock = Any()
    private var pendingRefreshFuture: ScheduledFuture<*>? = null
    private var pendingTerminatedRefresh = false
    private val pendingRefreshEvents = mutableListOf<RuntimeServerEvent>()

    // 第一层全局顶栏（按使用频率左右分区）
    private val envPill: SegmentedEnvPill = SegmentedEnvPill(
        onSelectEnv = { selected ->
            settings.activeEnvId = selected.id
            refreshEnvPill()
            refreshCookieCount()
            tabPanels.values.forEach {
                it.refreshOriginBanner()
                it.refreshAuthView()
            }
        },
        onManageEnvVars = { showEnvDialog() }
    )
    private val globalAuthBtn = FlatIconButton(
        ApiFoxIcons.shieldCheck(14),
        "项目全局 Auth 鉴权",
        boxSize = 28,
        outlined = true
    )
    private val scanTreeBtn = FlatIconButton(ApiFoxIcons.search(15), "扫描项目全部接口", boxSize = 26)
    private val cookieBtn = FlatIconButton(ApiFoxIcons.cookie(15), "Cookies / Session 会话池", boxSize = 26)
    private val historyBtn = FlatIconButton(ApiFoxIcons.history(15), "本地请求历史记录", boxSize = 26)
    private val moreBtn = FlatIconButton(ApiFoxIcons.moreVertical(15), "更多低频设置（内网代理 / 导入导出 JSON）", boxSize = 26)

    // 第二层：彩色方法微标多页签栏 + CardLayout 页签体容器
    private val tabPanels = linkedMapOf<String, EndpointTabPanel>()
    private var activeEndpointId: String? = null
    private val cardLayout = CardLayout()
    private val tabCardContainer = JPanel(cardLayout)
    private val endpointTabBar = ModernEndpointTabBar(
        onSelectTab = { id -> selectTab(id) },
        onCloseTab = { id -> closeTab(id) },
        onNewTab = { createBlankTab() },
        onCloseOthers = { id -> closeOtherTabs(id) },
        onCloseLeft = { id -> closeSideTabs(id, left = true) },
        onCloseRight = { id -> closeSideTabs(id, left = false) },
        onCloseAll = { closeAllTabs() },
        onNavigateToSource = { id ->
            selectTab(id)
            tabPanels[id]?.triggerNavigateToSource()
        }
    )

    init {
        val leftTopBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(envPill)
            add(Box.createHorizontalStrut(JBUI.scale(6)))
            add(globalAuthBtn)
        }
        val sepLine = JPanel().apply {
            background = UiPalette.borderColor
            preferredSize = Dimension(1, JBUI.scale(16))
            maximumSize = Dimension(1, JBUI.scale(16))
        }
        val rightTopBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(scanTreeBtn)
            add(Box.createHorizontalStrut(JBUI.scale(3)))
            add(cookieBtn)
            add(Box.createHorizontalStrut(JBUI.scale(3)))
            add(historyBtn)
            add(Box.createHorizontalStrut(JBUI.scale(5)))
            add(sepLine)
            add(Box.createHorizontalStrut(JBUI.scale(5)))
            add(moreBtn)
        }

        val topToolbar = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = true
            background = UiPalette.cardBg
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(UiPalette.borderColor),
                JBUI.Borders.empty(5, 10, 5, 10)
            )
            add(leftTopBox, BorderLayout.CENTER)
            add(rightTopBox, BorderLayout.EAST)
        }

        minimumSize = Dimension(JBUI.scale(220), JBUI.scale(150))

        val workspaceBody = JPanel(BorderLayout()).apply {
            add(endpointTabBar, BorderLayout.NORTH)
            add(tabCardContainer, BorderLayout.CENTER)
        }

        add(topToolbar, BorderLayout.NORTH)
        add(workspaceBody, BorderLayout.CENTER)

        globalAuthBtn.addActionListener { showGlobalAuthDialog() }
        scanTreeBtn.addActionListener { showEndpointsTreeDialog() }
        cookieBtn.addActionListener { showCookiesDialog() }
        historyBtn.addActionListener { showHistoryDialog() }
        moreBtn.addActionListener { showMoreMenuPopup() }

        fun applyTopResponsiveWidth(widthPx: Int) {
            if (widthPx <= 0) return
            val nextTier = resolveWidthTier(widthPx)
            if (nextTier != currentTier) {
                currentTier = nextTier
                envPill.setTier(nextTier)
                endpointTabBar.setTier(nextTier)
                historyBtn.isVisible = (nextTier != WidthTier.NARROW)
                topToolbar.revalidate()
                topToolbar.repaint()
            }
        }

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                applyTopResponsiveWidth(width)
                tabPanels.values.forEach { it.applyResponsiveWidth(width) }
            }
        })
        SwingUtilities.invokeLater {
            if (width > 0) {
                applyTopResponsiveWidth(width)
                tabPanels.values.forEach { it.applyResponsiveWidth(width) }
            }
        }

        refreshEnvPill()
        if (settings.savedEndpoints.isNotEmpty()) {
            settings.savedEndpoints.values.take(6).forEach { openOrFocusEndpoint(it) }
            DumbService.getInstance(project).runWhenSmart {
                tabPanels.values.toList().forEach { panel ->
                    val ep = panel.model
                    if (ep.classQualifiedName.isNotBlank() && ep.methodName.isNotBlank()) {
                        reparseEndpointAsync(ep, forceRefresh = false) { fresh ->
                            if (fresh != null) {
                                syncDetectedBaseUrlToLocalEnv(fresh.url)
                                panel.updateEndpointRouting(fresh)
                                settings.savedEndpoints[panel.model.endpointId] = panel.model.deepCopy()
                            }
                        }
                    }
                }
            }
        } else {
            createBlankTab()
        }
        refreshCookieCount()
        refreshGlobalAuthSummary()

        RuntimeServerRegistry.getInstance(project).addStateListener { ev ->
            scheduleRuntimeOriginRefresh(ev)
        }
    }

    private fun scheduleRuntimeOriginRefresh(event: RuntimeServerEvent) {
        if (event.kind == RuntimeServerEventKind.TERMINATED) {
            ProjectPortDetector.clearJmxCache()
        }
        synchronized(runtimeRefreshLock) {
            if (event.kind == RuntimeServerEventKind.TERMINATED) {
                pendingTerminatedRefresh = true
            }
            pendingRefreshEvents.add(event)
            pendingRefreshFuture?.cancel(false)
            pendingRefreshFuture = AppExecutorUtil.getAppScheduledExecutorService().schedule(
                {
                    val hasTerminated: Boolean
                    val eventsCopy: List<RuntimeServerEvent>
                    synchronized(runtimeRefreshLock) {
                        hasTerminated = pendingTerminatedRefresh
                        pendingTerminatedRefresh = false
                        eventsCopy = pendingRefreshEvents.toList()
                        pendingRefreshEvents.clear()
                    }
                    if (!project.isDisposed) {
                        applyRuntimeOriginRefreshOnUi(hasTerminated, eventsCopy)
                    }
                },
                300L,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun applyRuntimeOriginRefreshOnUi(
        hasTerminated: Boolean,
        events: List<RuntimeServerEvent>
    ) {
        SwingUtilities.invokeLater {
            if (project.isDisposed) return@invokeLater
            val panels = tabPanels.values.toList()
            if (panels.isEmpty()) return@invokeLater

            val eventModules = events.mapNotNull { it.moduleName?.takeIf { m -> m.isNotBlank() } }.distinct()
            val allEventsHaveModule = events.isNotEmpty() && eventModules.size == events.size

            val candidates = panels.filter { panel ->
                val ep = panel.model
                if (hasTerminated) {
                    ep.originType == UrlOriginType.RUNTIME_PROCESS ||
                        events.any { ev ->
                            (!ev.moduleName.isNullOrBlank() && ev.moduleName == ep.moduleName) ||
                                (ev.runName.isNotBlank() && ev.runName == ep.originSourceName)
                        }
                } else {
                    if (ep.classQualifiedName.isBlank() || ep.methodName.isBlank()) return@filter false
                    if (!allEventsHaveModule || ep.moduleName.isBlank()) return@filter true
                    if (eventModules.any { it.equals(ep.moduleName, ignoreCase = true) }) return@filter true
                    val modMgr = ModuleManager.getInstance(project)
                    val epMod = modMgr.findModuleByName(ep.moduleName) ?: return@filter true
                    eventModules.any { evModName ->
                        val evMod = modMgr.findModuleByName(evModName)
                        evMod != null && ProjectPortDetector.isModuleDependingOn(evMod, epMod)
                    }
                }
            }
            if (candidates.isEmpty()) return@invokeLater

            val withSource = candidates.filter {
                it.model.classQualifiedName.isNotBlank() && it.model.methodName.isNotBlank()
            }
            if (hasTerminated) {
                candidates
                    .filter { it.model.classQualifiedName.isBlank() || it.model.methodName.isBlank() }
                    .forEach { panel ->
                        panel.resetStaleRuntimeOriginToFallback()
                        settings.savedEndpoints[panel.model.endpointId] = panel.model.deepCopy()
                    }
            }

            if (withSource.isNotEmpty()) {
                DumbService.getInstance(project).runWhenSmart {
                    if (project.isDisposed) return@runWhenSmart
                    withSource.forEach { panel ->
                        val ep = panel.model
                        reparseEndpointAsync(ep, forceRefresh = false) { fresh ->
                            if (fresh != null) {
                                syncDetectedBaseUrlToLocalEnv(fresh.url)
                                panel.updateEndpointRouting(fresh)
                                settings.savedEndpoints[panel.model.endpointId] = panel.model.deepCopy()
                                syncEndpointTabBar()
                            }
                        }
                    }
                }
            }
        }
    }

    fun openOrFocusEndpoint(endpoint: ApiEndpointModel) {
        syncDetectedBaseUrlToLocalEnv(endpoint.url)

        val existing = tabPanels[endpoint.endpointId]
        if (existing != null) {
            if (endpoint.url.isNotBlank()) {
                existing.updateEndpointRouting(endpoint)
                syncEndpointTabBar()
            }
            selectTab(endpoint.endpointId)
            return
        }

        val cached = settings.savedEndpoints[endpoint.endpointId]
        val initial = if (cached != null) {
            cached.deepCopy().apply {
                url = endpoint.url
                method = endpoint.method
                title = endpoint.title
                if (endpoint.moduleName.isNotBlank()) moduleName = endpoint.moduleName
                originType = endpoint.originType
                originSourceName = endpoint.originSourceName
                originDetailTooltip = endpoint.originDetailTooltip
                originTraceLog = endpoint.originTraceLog
                detectedServerPort = endpoint.detectedServerPort
                detectedContextPath = endpoint.detectedContextPath
                if (authConfig.scope == AuthScope.SINGLE_OVERRIDE &&
                    authConfig.mode == AuthMode.NONE &&
                    settings.globalAuth.mode != AuthMode.NONE
                ) {
                    authConfig.scope = AuthScope.INHERIT_GLOBAL
                }
            }
        } else {
            endpoint
        }

        val tabPanel = EndpointTabPanel(
            project = project,
            initialModel = initial,
            onSyncFromSourceAsyncRequest = { current, callback ->
                reparseEndpointAsync(current, forceRefresh = true) { fresh ->
                    if (fresh != null) {
                        syncDetectedBaseUrlToLocalEnv(fresh.url)
                    }
                    callback(fresh)
                }
            },
            onReDetectAsyncRequest = { current, callback ->
                reparseEndpointAsync(current, forceRefresh = true) { fresh ->
                    if (fresh != null) {
                        syncDetectedBaseUrlToLocalEnv(fresh.url)
                    }
                    callback(fresh)
                }
            },
            onEnvUpdatedCallback = {
                refreshCookieCount()
                refreshEnvPill()
            },
            onOpenGlobalAuthRequest = { showGlobalAuthDialog() },
            onGlobalAuthChangedCallback = {
                refreshGlobalAuthSummary()
                tabPanels.values.forEach { it.refreshAuthView() }
            },
            onRoutingHeaderChangedCallback = {
                syncEndpointTabBar()
            }
        )

        tabPanels[endpoint.endpointId] = tabPanel
        tabCardContainer.add(tabPanel, endpoint.endpointId)
        if (width > 0) {
            tabPanel.applyResponsiveWidth(width)
        }
        selectTab(endpoint.endpointId)
        syncEndpointTabBar()
    }

    private fun selectTab(endpointId: String) {
        if (!tabPanels.containsKey(endpointId)) return
        activeEndpointId = endpointId
        cardLayout.show(tabCardContainer, endpointId)
        endpointTabBar.setActiveId(endpointId)
    }

    private fun closeTab(endpointId: String) {
        val removed = tabPanels.remove(endpointId) ?: return
        tabCardContainer.remove(removed)
        if (tabPanels.isEmpty()) {
            createBlankTab()
            return
        }
        if (activeEndpointId == endpointId) {
            val nextId = tabPanels.keys.last()
            selectTab(nextId)
        }
        syncEndpointTabBar()
        tabCardContainer.revalidate()
        tabCardContainer.repaint()
    }

    private fun closeOtherTabs(keepEndpointId: String) {
        val toRemove = tabPanels.keys.filter { it != keepEndpointId }
        for (id in toRemove) {
            tabPanels.remove(id)?.let { tabCardContainer.remove(it) }
        }
        if (tabPanels.isEmpty()) {
            createBlankTab()
            return
        }
        selectTab(keepEndpointId)
        syncEndpointTabBar()
        tabCardContainer.revalidate()
        tabCardContainer.repaint()
    }

    private fun closeSideTabs(anchorEndpointId: String, left: Boolean) {
        val keys = tabPanels.keys.toList()
        val idx = keys.indexOf(anchorEndpointId)
        if (idx < 0) return
        val toRemove = if (left) keys.subList(0, idx) else keys.subList(idx + 1, keys.size)
        for (id in toRemove) {
            tabPanels.remove(id)?.let { tabCardContainer.remove(it) }
        }
        if (tabPanels.isEmpty()) {
            createBlankTab()
            return
        }
        if (activeEndpointId == null || !tabPanels.containsKey(activeEndpointId)) {
            selectTab(anchorEndpointId)
        }
        syncEndpointTabBar()
        tabCardContainer.revalidate()
        tabCardContainer.repaint()
    }

    private fun closeAllTabs() {
        tabPanels.values.forEach { tabCardContainer.remove(it) }
        tabPanels.clear()
        createBlankTab()
    }

    private fun syncEndpointTabBar() {
        val entries = tabPanels.values.map { panel ->
            val m = panel.model
            val disambig = m.moduleName.ifBlank {
                m.originSourceName?.takeIf { !it.startsWith("{{") }.orEmpty()
            }
            ModernEndpointTabBar.TabEntry(
                endpointId = m.endpointId,
                method = m.method,
                title = m.title,
                disambiguator = disambig,
                fullUrl = m.url
            )
        }
        endpointTabBar.setTabs(entries, activeEndpointId)
    }

    private fun syncDetectedBaseUrlToLocalEnv(endpointUrl: String) {
        val m = Regex("""^(https?://(?:localhost|127\.0\.0\.1):\d+(/[^?#]*?)?)/""").find(endpointUrl) ?: return
        val localEnv = settings.envProfiles.firstOrNull { it.id == "local" } ?: return
        val curBase = localEnv.variables["baseUrl"]?.trim().orEmpty()
        val moduleCount = runCatching { ModuleManager.getInstance(project).modules.size }.getOrDefault(1)
        if (curBase.isEmpty() || (moduleCount <= 2 && curBase == "http://127.0.0.1:8080")) {
            localEnv.variables["baseUrl"] = m.groupValues[1]
            refreshEnvPill()
        }
    }

    private fun createBlankTab() {
        val id = "custom-${System.currentTimeMillis()}"
        openOrFocusEndpoint(
            ApiEndpointModel(
                endpointId = id,
                title = "新建空白请求",
                framework = "Manual",
                method = HttpMethodType.GET,
                url = "{{baseUrl}}/api/health"
            )
        )
    }

    private fun reparseEndpointAsync(
        current: ApiEndpointModel,
        forceRefresh: Boolean = false,
        onComplete: (ApiEndpointModel?) -> Unit
    ) {
        if (current.classQualifiedName.isBlank() || current.methodName.isBlank()) {
            onComplete(null)
            return
        }
        SafeEndpointParser.parseMethodWhenSmart(
            project = project,
            forceRefresh = forceRefresh,
            psiProvider = {
                val facade = JavaPsiFacade.getInstance(project)
                var psiClass: PsiClass? = null
                if (current.moduleName.isNotBlank()) {
                    val targetMod = ModuleManager.getInstance(project).findModuleByName(current.moduleName)
                    if (targetMod != null) {
                        psiClass = facade.findClass(current.classQualifiedName, GlobalSearchScope.moduleScope(targetMod))
                    }
                }
                if (psiClass == null) {
                    val projectCandidates = facade.findClasses(current.classQualifiedName, GlobalSearchScope.projectScope(project))
                    psiClass = if (current.sourceFile.isNotBlank()) {
                        projectCandidates.firstOrNull { it.containingFile?.name == current.sourceFile }
                            ?: projectCandidates.firstOrNull()
                    } else {
                        projectCandidates.firstOrNull()
                    }
                }
                if (psiClass == null) {
                    psiClass = facade.findClass(current.classQualifiedName, GlobalSearchScope.allScope(project))
                }
                val resolvedClass = psiClass ?: return@parseMethodWhenSmart null
                val psiMethod = resolvedClass.findMethodsByName(current.methodName, false).firstOrNull() ?: return@parseMethodWhenSmart null
                psiMethod.toUElement(UMethod::class.java)
            },
            onCompleteUi = onComplete
        )
    }

    private fun refreshEnvPill() {
        envPill.updateData(settings.envProfiles, settings.getCurrentEnv())
    }

    private fun refreshCookieCount() {
        val cnt = settings.getEnvCookies().count { it.enabled }
        cookieBtn.badgeCount = cnt
        cookieBtn.toolTipText = "Cookies / Session 会话池（当前 $cnt 条有效）"
    }

    private fun refreshGlobalAuthSummary() {
        val mode = settings.globalAuth.mode
        val enabled = mode != AuthMode.NONE
        globalAuthBtn.statusDotColor = if (enabled) UiPalette.successGreen else null
        globalAuthBtn.toolTipText = if (enabled) {
            "项目全局 Auth：${mode.label}（已启用，点击配置）"
        } else {
            "项目全局 Auth：未配置（点击全局统一配置）"
        }
    }

    private fun showMoreMenuPopup() {
        lateinit var popup: JBPopup
        val panel = JPanel(GridBagLayout()).apply {
            isOpaque = true
            background = UiPalette.popupBg
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(UiPalette.popupBorder, 1),
                JBUI.Borders.empty(4)
            )
        }
        val gbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(1, 0)
        }

        fun addMenuRow(icon: Icon, label: String, action: () -> Unit) {
            val row = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(6))).apply {
                isOpaque = true
                background = UiPalette.popupBg
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                add(JBLabel(icon))
                add(JBLabel(label).apply {
                    foreground = JBColor.foreground()
                    font = font.deriveFont(JBUI.scaleFontSize(12f).toFloat())
                })
                addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        background = UiPalette.popupHoverBg
                        repaint()
                    }

                    override fun mouseExited(e: MouseEvent) {
                        background = UiPalette.popupBg
                        repaint()
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        popup.cancel()
                        action()
                    }
                })
            }
            panel.add(row, gbc)
            gbc.gridy++
        }

        if (currentTier == WidthTier.NARROW) {
            addMenuRow(ApiFoxIcons.history(14), "本地请求历史记录 (${settings.historyRecords.size})") {
                showHistoryDialog()
            }
            gbc.insets = JBUI.insets(3, 0)
            panel.add(JSeparator(), gbc)
            gbc.gridy++
            gbc.insets = JBUI.insets(1, 0)
        }
        addMenuRow(ApiFoxIcons.settingsGear(14), "离线内网与代理设置...") {
            showOfflineNetworkDialog()
        }
        addMenuRow(ApiFoxIcons.exportUp(14), "导入 / 导出离线 JSON 配置...") {
            showExportImportDialog()
        }

        val prefH = panel.preferredSize.height
        panel.preferredSize = Dimension(JBUI.scale(232), prefH)
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, null)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        val xOffset = (moreBtn.width - JBUI.scale(232)).coerceAtMost(0)
        popup.show(RelativePoint(moreBtn, Point(xOffset, moreBtn.height + JBUI.scale(4))))
    }

    // ==================== 弹窗群 ====================

    private fun showGlobalAuthDialog() {
        val holderModel = ApiEndpointModel(
            endpointId = "__global_auth__",
            title = "项目全局 Auth",
            framework = "Global",
            authConfig = settings.globalAuth.deepCopy().apply { scope = AuthScope.SINGLE_OVERRIDE }
        )
        val globalPanel = AuthConfigPanel(
            project = project,
            modelProvider = { holderModel },
            isGlobalEditor = true
        ).apply {
            loadFromModel(holderModel.authConfig)
        }
        val syncUnconfiguredCheck = JBCheckBox("将所有未单独配置鉴权的接口自动设为「继承全局 Auth」", true)
        val forceAllCheck = JBCheckBox("强制覆盖所有已单独配置鉴权的接口", false)

        val dialog = object : DialogWrapper(project) {
            init {
                title = "项目全局鉴权配置 (所有继承接口共用)"
                init()
            }

            override fun createCenterPanel(): JComponent {
                val root = JPanel(BorderLayout(6, 6)).apply { preferredSize = Dimension(680, 420) }
                root.add(JBScrollPane(globalPanel).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)
                val optionsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 10, 4)).apply {
                    add(syncUnconfiguredCheck)
                    add(forceAllCheck)
                }
                root.add(optionsPanel, BorderLayout.SOUTH)
                return root
            }

            override fun doOKAction() {
                globalPanel.saveToModel(holderModel.authConfig)
                holderModel.authConfig.scope = AuthScope.SINGLE_OVERRIDE
                settings.globalAuth = holderModel.authConfig.deepCopy()
                val forceAll = forceAllCheck.isSelected
                if (syncUnconfiguredCheck.isSelected || forceAll) {
                    settings.applyGlobalAuthInheritance(forceAll = forceAll)
                    for (panel in tabPanels.values) {
                        val m = panel.model
                        if (forceAll || (m.authConfig.scope != AuthScope.INHERIT_GLOBAL && m.authConfig.mode == AuthMode.NONE)) {
                            m.authConfig.scope = AuthScope.INHERIT_GLOBAL
                        }
                    }
                }
                settings.persistSecretsToVault()
                refreshGlobalAuthSummary()
                tabPanels.values.forEach { it.refreshAuthView() }
                super.doOKAction()
            }
        }
        dialog.show()
    }

    private fun showEnvDialog() {
        val env = settings.getCurrentEnv()
        val tableModel = DefaultTableModel(arrayOf("变量名", "当前值"), 0)
        env.variables.forEach { (k, v) -> tableModel.addRow(arrayOf<Any>(k, v)) }
        val table = JBTable(tableModel)

        val dialog = object : DialogWrapper(project) {
            init {
                title = "环境变量管理 (${env.name})"
                init()
            }

            override fun createCenterPanel(): JComponent {
                val p = JPanel(BorderLayout(6, 6)).apply { preferredSize = Dimension(560, 320) }
                val addBtn = FlatIconButton(ApiFoxIcons.plus(13), "新增环境变量", boxSize = 24, outlined = true).apply {
                    addActionListener { tableModel.addRow(arrayOf<Any>("new_var", "")) }
                }
                p.add(JPanel(BorderLayout()).apply {
                    add(JBLabel("使用 {{变量名}} 引用；当前环境 ID: ${env.id}").apply { foreground = UiPalette.mutedFg }, BorderLayout.WEST)
                    add(addBtn, BorderLayout.EAST)
                }, BorderLayout.NORTH)
                p.add(JBScrollPane(table), BorderLayout.CENTER)
                return p
            }

            override fun doOKAction() {
                if (table.isEditing) {
                    table.cellEditor?.stopCellEditing()
                }
                env.variables.clear()
                for (r in 0 until tableModel.rowCount) {
                    val k = tableModel.getValueAt(r, 0)?.toString()?.trim().orEmpty()
                    val v = tableModel.getValueAt(r, 1)?.toString().orEmpty()
                    if (k.isNotEmpty()) env.variables[k] = v
                }
                settings.persistSecretsToVault()
                refreshEnvPill()
                tabPanels.values.forEach { it.refreshOriginBanner() }
                super.doOKAction()
            }
        }
        dialog.show()
    }

    private fun showCookiesDialog() {
        val cookies = settings.getEnvCookies()
        val tableModel = object : DefaultTableModel(arrayOf("启", "Cookie 名", "Cookie 值", "Domain", "Path"), 0) {
            override fun getColumnClass(col: Int): Class<*> = if (col == 0) java.lang.Boolean::class.java else String::class.java
        }
        cookies.forEach { c -> tableModel.addRow(arrayOf<Any>(c.enabled, c.name, c.value, c.domain, c.path)) }
        val table = JBTable(tableModel)

        val dialog = object : DialogWrapper(project) {
            init {
                title = "Cookies / Session 会话池"
                init()
            }

            override fun createCenterPanel(): JComponent {
                val p = JPanel(BorderLayout(6, 6)).apply { preferredSize = Dimension(600, 320) }
                val addBtn = FlatIconButton(ApiFoxIcons.plus(13), "手动添加 Cookie", boxSize = 24, outlined = true).apply {
                    addActionListener { tableModel.addRow(arrayOf<Any>(true, "JSESSIONID", "", "127.0.0.1", "/")) }
                }
                val clearBtn = FlatIconButton(ApiFoxIcons.trash(13), "一键清空 Cookies", boxSize = 24, outlined = true).apply {
                    addActionListener { tableModel.rowCount = 0 }
                }
                p.add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    add(addBtn)
                    add(clearBtn)
                }, BorderLayout.NORTH)
                p.add(JBScrollPane(table), BorderLayout.CENTER)
                return p
            }

            override fun doOKAction() {
                if (table.isEditing) {
                    table.cellEditor?.stopCellEditing()
                }
                cookies.clear()
                for (r in 0 until tableModel.rowCount) {
                    val n = tableModel.getValueAt(r, 1)?.toString()?.trim().orEmpty()
                    if (n.isEmpty()) continue
                    cookies.add(
                        CookieItem(
                            enabled = (tableModel.getValueAt(r, 0) as? Boolean) ?: true,
                            name = n,
                            value = tableModel.getValueAt(r, 2)?.toString().orEmpty(),
                            domain = tableModel.getValueAt(r, 3)?.toString().orEmpty().ifEmpty { "127.0.0.1" },
                            path = tableModel.getValueAt(r, 4)?.toString().orEmpty().ifEmpty { "/" }
                        )
                    )
                }
                refreshCookieCount()
                super.doOKAction()
            }
        }
        dialog.show()
    }

    private fun showEndpointsTreeDialog() {
        ReadAction.nonBlocking<List<ApiEndpointModel>> {
            FrameworkEndpointDispatcher.scanProjectEndpoints(project)
        }.inSmartMode(project)
            .finishOnUiThread(ModalityState.defaultModalityState()) { list ->
                val tableModel = object : DefaultTableModel(arrayOf("框架", "方法", "路径 / URL", "源文件"), 0) {
                    override fun isCellEditable(row: Int, column: Int): Boolean = false
                }
                list.forEach { ep -> tableModel.addRow(arrayOf<Any>(ep.framework, ep.method.name, ep.url, ep.sourceFile)) }
                val table = JBTable(tableModel)

                val dialog = object : DialogWrapper(project) {
                    init {
                        title = "全局扫描到的接口列表 (${list.size})"
                        init()
                    }

                    override fun createCenterPanel(): JComponent {
                        return JPanel(BorderLayout()).apply {
                            preferredSize = Dimension(680, 380)
                            add(JBLabel("选中接口后点击确定，即可打开至调试面板：").apply { border = JBUI.Borders.emptyBottom(6) }, BorderLayout.NORTH)
                            add(JBScrollPane(table), BorderLayout.CENTER)
                        }
                    }

                    override fun doOKAction() {
                        val row = table.selectedRow
                        if (row in list.indices) {
                            openOrFocusEndpoint(list[row])
                        }
                        super.doOKAction()
                    }
                }
                dialog.show()
            }.submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun showHistoryDialog() {
        val records = settings.historyRecords
        val tableModel = object : DefaultTableModel(arrayOf("时间", "环境", "方法", "请求 URL", "状态", "耗时 (ms)"), 0) {
            override fun isCellEditable(row: Int, column: Int): Boolean = false
        }
        records.forEach { h ->
            tableModel.addRow(
                arrayOf<Any>(
                    h.timestamp,
                    h.envName ?: h.activeEnvId ?: "当前",
                    h.method,
                    h.url,
                    h.statusText,
                    String.format("%.2f", h.totalMs)
                )
            )
        }

        val table = JBTable(tableModel).apply {
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        }
        if (records.isNotEmpty()) {
            table.setRowSelectionInterval(0, 0)
        }

        val previewArea = JBTextArea().apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(11.5f))
        }

        fun formatHistoryPreview(rec: HistoryRecord?): String {
            if (rec == null) return "暂无请求历史记录。发送一次请求后即可在此查看与全量回溯。"
            val sb = StringBuilder()
            sb.append("时间: ${rec.timestamp}  |  环境: ${rec.envName ?: rec.activeEnvId ?: "未知"}  |  状态: ${rec.statusText} (${String.format("%.2f", rec.totalMs)} ms)\n")
            sb.append("模板 URL: ${rec.method} ${rec.url}\n")
            rec.resolvedUrl?.takeIf { it.isNotBlank() && it != rec.url }?.let {
                sb.append("实际发包: $it\n")
            }
            val req = rec.requestSnapshot
            if (req == null) {
                sb.append("\n[提示] 该条目为旧版本基础记录，仅支持回溯方法与 URL。")
            } else {
                val activeParams = (req.pathParams + req.queryParams).filter { it.enabled }
                if (activeParams.isNotEmpty()) {
                    sb.append("\n[请求参数 (${activeParams.size})]\n")
                    activeParams.forEach { sb.append("  • (${it.location.name}) ${it.name} = ${it.value}\n") }
                }
                val activeHeaders = req.headers.filter { it.enabled }
                if (activeHeaders.isNotEmpty()) {
                    sb.append("\n[请求 Headers (${activeHeaders.size})]\n")
                    activeHeaders.forEach { sb.append("  • ${it.name}: ${it.value}\n") }
                }
                sb.append("\n[请求 Body (${req.bodyMode.label})]\n")
                when (req.bodyMode) {
                    BodyMode.NONE -> sb.append("  (无请求体)\n")
                    BodyMode.JSON -> sb.append(req.jsonBody.take(1600).ifBlank { "(空 JSON)" }).append("\n")
                    BodyMode.RAW -> sb.append(req.rawBody.take(1600).ifBlank { "(空 Raw)" }).append("\n")
                    BodyMode.FORM_DATA, BodyMode.URL_ENCODED -> {
                        req.formData.filter { it.enabled }.forEach {
                            sb.append("  • [${it.fieldType.label}] ${it.name} = ${it.value}\n")
                        }
                    }
                }
                val resp = rec.responseSnapshot
                if (resp != null) {
                    sb.append("\n[响应结果快照 (${resp.statusCode} ${resp.statusText}, ${resp.sizeBytes} bytes)]\n")
                    sb.append(resp.bodyText.take(1600).ifBlank { "(空响应体)" })
                }
            }
            return sb.toString()
        }

        fun refreshPreview() {
            val row = table.selectedRow
            val rec = if (row in records.indices) records[row] else null
            previewArea.text = formatHistoryPreview(rec)
            previewArea.caretPosition = 0
        }
        refreshPreview()

        val openInNewTabCheck = JBCheckBox("在新页签中打开回溯快照", false)
        val syncEnvCheck = JBCheckBox("同步切换至当时的运行环境", false)

        val dialog = object : DialogWrapper(project) {
            init {
                title = "本地请求历史记录 (${records.size})"
                setOKButtonText("回溯到调试面板")
                table.selectionModel.addListSelectionListener { e ->
                    if (!e.valueIsAdjusting) {
                        refreshPreview()
                    }
                }
                table.addMouseListener(object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (e.clickCount == 2 && table.selectedRow in records.indices) {
                            doOKAction()
                        }
                    }
                })
                init()
            }

            override fun createCenterPanel(): JComponent {
                val root = JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(6))).apply {
                    preferredSize = Dimension(JBUI.scale(760), JBUI.scale(480))
                }
                val clearBtn = FlatIconButton(ApiFoxIcons.trash(13), "清空全部历史记录", boxSize = 24, outlined = true).apply {
                    addActionListener {
                        settings.historyRecords.clear()
                        tableModel.rowCount = 0
                        refreshPreview()
                    }
                }
                val topHint = JPanel(BorderLayout()).apply {
                    add(JBLabel("选中条目可实时预览；双击某行或点击「回溯到调试面板」即可完整还原请求参数与响应结果：").apply {
                        foreground = UiPalette.mutedFg
                    }, BorderLayout.WEST)
                    add(clearBtn, BorderLayout.EAST)
                }

                val splitter = com.intellij.ui.JBSplitter(true, 0.50f).apply {
                    firstComponent = JBScrollPane(table).apply { verticalScrollBar.unitIncrement = 16 }
                    secondComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                        add(JBLabel("历史快照详情预览").apply {
                            foreground = UiPalette.mutedFg
                            font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(11.5f).toFloat())
                        }, BorderLayout.NORTH)
                        add(JBScrollPane(previewArea).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)
                    }
                }

                val bottomOpts = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(12), JBUI.scale(2))).apply {
                    add(openInNewTabCheck)
                    add(syncEnvCheck)
                }

                root.add(topHint, BorderLayout.NORTH)
                root.add(splitter, BorderLayout.CENTER)
                root.add(bottomOpts, BorderLayout.SOUTH)
                return root
            }

            override fun doOKAction() {
                val row = table.selectedRow
                if (row in records.indices) {
                    restoreHistoryRecordToUi(
                        record = records[row],
                        openInNewTab = openInNewTabCheck.isSelected,
                        syncEnv = syncEnvCheck.isSelected
                    )
                }
                super.doOKAction()
            }
        }

        dialog.show()
    }

    internal fun restoreHistoryRecordToUi(
        record: HistoryRecord,
        openInNewTab: Boolean = false,
        syncEnv: Boolean = false
    ) {
        if (syncEnv && !record.activeEnvId.isNullOrBlank()) {
            val matchedEnv = settings.envProfiles.firstOrNull { it.id == record.activeEnvId }
            if (matchedEnv != null && settings.activeEnvId != matchedEnv.id) {
                settings.activeEnvId = matchedEnv.id
                refreshEnvPill()
                refreshCookieCount()
                tabPanels.values.forEach {
                    it.refreshOriginBanner()
                    it.refreshAuthView()
                }
            }
        }

        val reqSnap = record.requestSnapshot
        val origEpId = record.endpointId ?: reqSnap?.endpointId
        val targetPanel: EndpointTabPanel? = if (!openInNewTab && !origEpId.isNullOrBlank()) {
            val existing = tabPanels[origEpId]
            if (existing != null) {
                selectTab(origEpId)
                existing
            } else {
                val epModel = reqSnap?.deepCopy() ?: ApiEndpointModel(
                    endpointId = origEpId,
                    title = "${record.method} ${record.url}",
                    framework = "History",
                    method = HttpMethodType.fromString(record.method),
                    url = record.url
                )
                openOrFocusEndpoint(epModel)
                tabPanels[epModel.endpointId]
            }
        } else {
            val newId = "history-${System.currentTimeMillis()}"
            val baseModel = (reqSnap?.deepCopy()?.copy(endpointId = newId) ?: ApiEndpointModel(
                endpointId = newId,
                title = "${record.method} ${record.url}",
                framework = "History",
                method = HttpMethodType.fromString(record.method),
                url = record.url
            ))
            openOrFocusEndpoint(baseModel)
            tabPanels[newId]
        }

        targetPanel?.let { panel ->
            panel.restoreFromHistory(record)
            settings.savedEndpoints[panel.model.endpointId] = panel.model.deepCopy()
            syncEndpointTabBar()
        }
    }

    private fun showOfflineNetworkDialog() {
        val net = settings.networkSettings
        val proxyCombo = ComboBox(ProxyMode.entries.toTypedArray()).apply {
            selectedItem = net.proxyMode
            renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                    super.getListCellRendererComponent(list, (value as? ProxyMode)?.label ?: value, index, isSelected, cellHasFocus)
            }
        }
        val hostField = JBTextField(net.proxyHost)
        val portField = JBTextField(net.proxyPort.toString())
        val connectTimeoutField = JBTextField(net.connectTimeoutMs.toString())
        val readTimeoutField = JBTextField(net.readTimeoutMs.toString())
        val debugDisableTimeoutCheck = JBCheckBox("Debug 调试模式自动禁用读取超时（防进断点触发 Read timed out）", net.disableReadTimeoutInDebug)
        val sslCheck = JBCheckBox("忽略内网自签名 SSL 证书与域名校验", net.ignoreSslVerify)
        val dnsCheck = JBCheckBox("禁用远程反向 DNS 查找 (纯 IP 直连防阻塞)", net.disableReverseDns)

        val dialog = object : DialogWrapper(project) {
            init {
                title = "纯离线内网与代理设置"
                init()
            }

            override fun createCenterPanel(): JComponent {
                val p = JPanel(GridBagLayout()).apply { preferredSize = Dimension(520, 310) }
                val gbc = GridBagConstraints().apply {
                    fill = GridBagConstraints.HORIZONTAL
                    insets = JBUI.insets(4, 6)
                }
                gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0.0; p.add(JBLabel("代理模式:"), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0; p.add(proxyCombo, gbc)
                gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0.0; p.add(JBLabel("代理主机:"), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0; p.add(hostField, gbc)
                gbc.gridx = 0; gbc.gridy = 2; gbc.weightx = 0.0; p.add(JBLabel("代理端口:"), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0; p.add(portField, gbc)
                gbc.gridx = 0; gbc.gridy = 3; gbc.weightx = 0.0; p.add(JBLabel("连接超时 (ms):"), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0; p.add(connectTimeoutField, gbc)
                gbc.gridx = 0; gbc.gridy = 4; gbc.weightx = 0.0; p.add(JBLabel("读取超时 (ms, 0=不限):"), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0; p.add(readTimeoutField, gbc)
                gbc.gridx = 0; gbc.gridy = 5; gbc.gridwidth = 2; p.add(debugDisableTimeoutCheck, gbc)
                gbc.gridx = 0; gbc.gridy = 6; gbc.gridwidth = 2; p.add(sslCheck, gbc)
                gbc.gridx = 0; gbc.gridy = 7; gbc.gridwidth = 2; p.add(dnsCheck, gbc)
                return p
            }

            override fun doOKAction() {
                net.proxyMode = proxyCombo.selectedItem as ProxyMode
                net.proxyHost = hostField.text.trim().ifEmpty { "127.0.0.1" }
                net.proxyPort = portField.text.trim().toIntOrNull() ?: 8888
                net.connectTimeoutMs = (connectTimeoutField.text.trim().toLongOrNull() ?: net.connectTimeoutMs).coerceAtLeast(0L)
                net.readTimeoutMs = (readTimeoutField.text.trim().toLongOrNull() ?: net.readTimeoutMs).coerceAtLeast(0L)
                net.disableReadTimeoutInDebug = debugDisableTimeoutCheck.isSelected
                net.ignoreSslVerify = sslCheck.isSelected
                net.disableReverseDns = dnsCheck.isSelected
                super.doOKAction()
            }
        }
        dialog.show()
    }

    private fun showExportImportDialog() {
        val currentEndpoints = tabPanels.values.map { it.syncModelFromUi() }
        val textArea = JBTextArea(ExportAndCurlUtils.exportToJson(settings, currentEndpoints), 16, 60).apply {
            font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
        }
        val dialog = object : DialogWrapper(project) {
            init {
                title = "离线 JSON 配置导入 / 导出"
                init()
            }

            override fun createCenterPanel(): JComponent {
                val p = JPanel(BorderLayout(6, 6)).apply { preferredSize = Dimension(620, 380) }
                p.add(JBLabel("可复制下方 JSON 离线共享给内网同事，或粘贴他人 JSON 后点击确定导入覆盖："), BorderLayout.NORTH)
                p.add(JBScrollPane(textArea), BorderLayout.CENTER)
                return p
            }

            override fun doOKAction() {
                runCatching {
                    val imported = ExportAndCurlUtils.importFromJson(textArea.text, settings)
                    settings.persistSecretsToVault()
                    refreshEnvPill()
                    refreshGlobalAuthSummary()
                    imported.forEach { openOrFocusEndpoint(it) }
                }.onFailure {
                    Messages.showErrorDialog(project, "JSON 解析失败: ${it.message}", "导入错误")
                }
                super.doOKAction()
            }
        }
        dialog.show()
    }

    companion object {
        private val instances = java.util.WeakHashMap<Project, ApiFoxMainPanel>()

        fun getOrCreate(project: Project): ApiFoxMainPanel {
            return synchronized(instances) {
                instances.getOrPut(project) { ApiFoxMainPanel(project) }
            }
        }
    }
}
