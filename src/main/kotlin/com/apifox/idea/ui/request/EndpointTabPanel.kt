package com.apifox.idea.ui.request

import com.apifox.idea.model.*
import com.apifox.idea.navigation.SourceCodeNavigator
import com.apifox.idea.network.HttpExecutorService
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.apifox.idea.ui.common.*
import com.apifox.idea.ui.response.ResponseViewerPanel
import com.apifox.idea.util.ExportAndCurlUtils
import com.apifox.idea.util.MimeTypeDetector
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ModalityUiUtil
import com.intellij.util.ui.JBUI
import okhttp3.Call
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.swing.*
import javax.swing.table.DefaultTableModel

/**
 * 单个接口调试页签面板（UI 2.0 极简图标化 + 响应式）：
 * 一体化组合地址栏 + 唯一实心蓝色发送主按钮 + 24px 极简溯源细条 +
 * 自定义 UnderlineTabStrip 子页签（Params/Body/Headers/Auth/后置提取）+ 合一式响应洞察区。
 */
class EndpointTabPanel(
    private val project: Project,
    initialModel: ApiEndpointModel,
    private val onSyncFromSourceAsyncRequest: (ApiEndpointModel, (ApiEndpointModel?) -> Unit) -> Unit,
    private val onReDetectAsyncRequest: (ApiEndpointModel, (ApiEndpointModel?) -> Unit) -> Unit,
    private val onEnvUpdatedCallback: () -> Unit,
    private val onOpenGlobalAuthRequest: () -> Unit = {},
    private val onGlobalAuthChangedCallback: () -> Unit = {},
    private val onRoutingHeaderChangedCallback: (ApiEndpointModel) -> Unit = {}
) : JBPanel<EndpointTabPanel>(BorderLayout()) {

    internal enum class ReqTabKey { PARAMS, BODY, HEADERS, AUTH, EXTRACT }

    var model: ApiEndpointModel = initialModel.deepCopy()
        private set

    private val sendBtn = PrimarySendButton()
    private val addressBar: UnifiedAddressBar = UnifiedAddressBar(
        onMethodChanged = { m ->
            model.method = m
            onRoutingHeaderChangedCallback(model)
        },
        onSyncFromSource = { triggerSyncFromSource() },
        onCopyCurl = { copyCurlToClipboard() },
        onSendTriggered = { triggerSendRequest() },
        onNavigateToSource = { triggerNavigateToSource() }
    )

    private val reqCardLayout = CardLayout()
    private val reqCardContainer = JPanel(reqCardLayout).apply {
        minimumSize = Dimension(JBUI.scale(200), JBUI.scale(90))
    }
    private val reqTabStrip: UnderlineTabStrip<ReqTabKey> = UnderlineTabStrip(
        specs = listOf(
            UnderlineTabStrip.TabSpec(ReqTabKey.PARAMS, "Params"),
            UnderlineTabStrip.TabSpec(ReqTabKey.BODY, "Body"),
            UnderlineTabStrip.TabSpec(ReqTabKey.HEADERS, "Headers"),
            UnderlineTabStrip.TabSpec(ReqTabKey.AUTH, "Auth", tooltip = "鉴权配置"),
            UnderlineTabStrip.TabSpec(ReqTabKey.EXTRACT, "后置提取", tooltip = "后置提取规则")
        ),
        initialSelected = ReqTabKey.BODY
    ) { tab ->
        reqCardLayout.show(reqCardContainer, tab.name)
    }

    // Params 表
    private val pathTableModel = object : DefaultTableModel(arrayOf("启", "路径变量", "参数值", "Java 类型", "说明"), 0) {
        override fun getColumnClass(col: Int): Class<*> = if (col == 0) java.lang.Boolean::class.java else String::class.java
    }
    private val pathTable = JBTable(pathTableModel).apply { setShowGrid(true) }

    private val queryTableModel = object : DefaultTableModel(arrayOf("启", "Query 参数名", "参数值", "Java 类型", "说明"), 0) {
        override fun getColumnClass(col: Int): Class<*> = if (col == 0) java.lang.Boolean::class.java else String::class.java
    }
    private val queryTable = JBTable(queryTableModel).apply { setShowGrid(true) }

    // Body 组件
    private val bodyModeBar = SegmentedPillBar(
        items = listOf(
            PillItem(BodyMode.NONE, "none", "none", "无请求体 (none)"),
            PillItem(BodyMode.FORM_DATA, "form-data", "form", "multipart/form-data 表单与文件上传"),
            PillItem(BodyMode.URL_ENCODED, "urlencoded", "urlenc", "application/x-www-form-urlencoded"),
            PillItem(BodyMode.JSON, "json", "json", "application/json 报文体"),
            PillItem(BodyMode.RAW, "raw", "raw", "纯文本 / 自定义 Raw 报文体")
        ),
        initialSelected = BodyMode.NONE
    ) { mode ->
        model.bodyMode = mode
        showBodyCard(mode)
        updateTabCounters()
    }
    private val bodyCardLayout = CardLayout()
    private val bodyCardPanel = JPanel(bodyCardLayout)
    private val jsonFileType = FileTypeManager.getInstance().getFileTypeByExtension("json")
    private val txtFileType = FileTypeManager.getInstance().getFileTypeByExtension("txt")
    private val jsonEditor = MultiLineCodeEditorField(project, jsonFileType, viewerMode = false, initialSoftWrap = false)
    private val rawEditor = MultiLineCodeEditorField(project, txtFileType, viewerMode = false, initialSoftWrap = true)
    private val formatJsonBtn = FlatIconButton(ApiFoxIcons.formatBraces(13), "美化格式化 JSON", boxSize = 24)
    private val wrapToggleBtn = FlatToggleIconButton(ApiFoxIcons.softWrap(13), "自动换行 (已关闭)", initialSelected = false, boxSize = 24)
    private val clearBodyBtn = FlatIconButton(ApiFoxIcons.trash(13), "清空当前请求体内容", boxSize = 24)
    private val bodyToolsGroup = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(3), 0)).apply {
        isOpaque = false
        add(formatJsonBtn)
        add(wrapToggleBtn)
        add(clearBodyBtn)
    }
    private val bodyTopBar = JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(4))).apply {
        isOpaque = true
        background = UiPalette.surfaceBg
        border = BorderFactory.createCompoundBorder(
            JBUI.Borders.customLineBottom(UiPalette.borderColor),
            JBUI.Borders.empty(4, 8)
        )
        add(bodyModeBar, BorderLayout.WEST)
        add(bodyToolsGroup, BorderLayout.EAST)
    }
    private var bodyToolbarStacked = false

    private val formTableModel = object : DefaultTableModel(arrayOf("启", "字段名", "类型 (Text/File)", "值 / 文件路径", "说明"), 0) {
        override fun getColumnClass(col: Int): Class<*> = if (col == 0) java.lang.Boolean::class.java else String::class.java
    }
    private val formTable = JBTable(formTableModel)

    // Headers 表
    private val headersTableModel = object : DefaultTableModel(arrayOf("启", "Header 名", "Header 值", "来源说明"), 0) {
        override fun getColumnClass(col: Int): Class<*> = if (col == 0) java.lang.Boolean::class.java else String::class.java
    }
    private val headersTable = JBTable(headersTableModel)

    // Auth 面板
    private val authPanel = AuthConfigPanel(
        project = project,
        modelProvider = { model },
        isGlobalEditor = false,
        onOpenGlobalAuthDialog = { onOpenGlobalAuthRequest() },
        onPromotedToGlobalAuth = { onGlobalAuthChangedCallback() },
        onAuthChanged = { updateTabCounters() }
    )

    // 后置提取表
    private val extractTableModel = object : DefaultTableModel(arrayOf("启", "提取来源 (JSON_BODY / HEADER)", "提取表达式", "目标环境变量名"), 0) {
        override fun getColumnClass(col: Int): Class<*> = if (col == 0) java.lang.Boolean::class.java else String::class.java
    }
    private val extractTable = JBTable(extractTableModel)

    private val responseViewer = ResponseViewerPanel(project)
    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val originBanner = UrlOriginBannerPanel(project) { triggerForceReDetect() }
    private var compactWidthActive = false
    private val activeCallRef = AtomicReference<Call?>(null)
    private var requestInFlight = false

    init {
        minimumSize = Dimension(JBUI.scale(220), JBUI.scale(120))

        val topAddressRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(8, 10, 2, 10)
            add(addressBar, BorderLayout.CENTER)
            add(sendBtn, BorderLayout.EAST)
        }

        val northHeaderPanel = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = UiPalette.cardBg
            border = JBUI.Borders.customLineBottom(UiPalette.borderColor)
            add(topAddressRow, BorderLayout.NORTH)
            add(originBanner, BorderLayout.CENTER)
        }

        reqCardContainer.add(buildParamsPanel(), ReqTabKey.PARAMS.name)
        reqCardContainer.add(buildBodyPanel(), ReqTabKey.BODY.name)
        reqCardContainer.add(buildHeadersPanel(), ReqTabKey.HEADERS.name)
        val authScroll = JBScrollPane(authPanel).apply { verticalScrollBar.unitIncrement = 16 }
        reqCardContainer.add(authScroll, ReqTabKey.AUTH.name)
        reqCardContainer.add(buildExtractPanel(), ReqTabKey.EXTRACT.name)

        val requestSection = JPanel(BorderLayout()).apply {
            isOpaque = false
            minimumSize = Dimension(JBUI.scale(200), JBUI.scale(120))
            add(reqTabStrip, BorderLayout.NORTH)
            add(reqCardContainer, BorderLayout.CENTER)
        }

        val splitter = JBSplitter(true, 0.52f).apply {
            firstComponent = requestSection
            secondComponent = responseViewer
        }

        add(northHeaderPanel, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                applyResponsiveWidth(width)
            }
        })

        wireEvents()
        loadModel(model)
    }

    fun applyResponsiveWidth(widthPx: Int) {
        if (widthPx <= 0) return
        val tier = resolveWidthTier(widthPx)
        val compact = widthPx < JBUI.scale(450)
        if (compactWidthActive != compact) {
            compactWidthActive = compact
            sendBtn.setCompactIconOnly(compact)
            bodyModeBar.setUseShortLabels(compact)
            reqTabStrip.setCompactGap(compact)
            reqTabStrip.updateTab(ReqTabKey.EXTRACT) {
                it.label = if (compact) "提取" else "后置提取"
            }
        }
        val shouldStackBodyToolbar = widthPx < JBUI.scale(380)
        if (bodyToolbarStacked != shouldStackBodyToolbar) {
            bodyToolbarStacked = shouldStackBodyToolbar
            bodyTopBar.removeAll()
            bodyTopBar.add(bodyModeBar, BorderLayout.WEST)
            if (shouldStackBodyToolbar) {
                bodyTopBar.add(bodyToolsGroup, BorderLayout.SOUTH)
            } else {
                bodyTopBar.add(bodyToolsGroup, BorderLayout.EAST)
            }
            bodyTopBar.revalidate()
            bodyTopBar.repaint()
        }
        originBanner.applyWidthTier(tier)
    }

    fun updateEndpointRouting(fresh: ApiEndpointModel) {
        model.method = fresh.method
        model.url = fresh.url
        model.title = fresh.title
        if (fresh.moduleName.isNotBlank()) {
            model.moduleName = fresh.moduleName
        }
        model.originType = fresh.originType
        model.originSourceName = fresh.originSourceName
        model.originDetailTooltip = fresh.originDetailTooltip
        model.originTraceLog = fresh.originTraceLog
        model.detectedServerPort = fresh.detectedServerPort
        model.detectedContextPath = fresh.detectedContextPath
        addressBar.setMethod(fresh.method)
        addressBar.urlField.text = fresh.url
        originBanner.updateFromModel(model)
        onRoutingHeaderChangedCallback(model)
    }

    fun refreshOriginBanner() {
        originBanner.updateFromModel(model)
    }

    fun refreshAuthView() {
        authPanel.refreshDisplay()
        updateTabCounters()
    }

    /**
     * 将历史请求记录（含请求参数/Body/Headers/Auth/Extract 及历史响应与 7 阶段耗时快照）完整回溯到界面中。
     */
    fun restoreFromHistory(record: HistoryRecord) {
        val reqSnap = record.requestSnapshot
        if (reqSnap != null) {
            loadModel(reqSnap.deepCopy())
        } else {
            model.method = HttpMethodType.fromString(record.method)
            model.url = record.url
            addressBar.setMethod(model.method)
            addressBar.urlField.text = model.url
            originBanner.updateFromModel(model)
            updateTabCounters()
        }

        val respSnap = record.responseSnapshot
        if (respSnap != null) {
            responseViewer.renderResponse(respSnap.toApiResponseModel())
        } else {
            responseViewer.resetToIdle()
        }
        onRoutingHeaderChangedCallback(model)
    }

    internal fun renderedResponseBodyText(): String = responseViewer.currentRenderedBodyText()

    internal fun activeReqTabKeyName(): String = reqTabStrip.getSelected().name

    private fun triggerForceReDetect() {
        originBanner.setDetectingState()
        onReDetectAsyncRequest(model) { fresh ->
            if (fresh != null) {
                updateEndpointRouting(fresh)
                IdeaApiFoxSettingsState.getInstance(project).savedEndpoints[model.endpointId] = model.deepCopy()
            } else {
                originBanner.updateFromModel(model)
            }
        }
    }

    fun loadModel(newModel: ApiEndpointModel) {
        model = newModel.deepCopy()
        addressBar.setMethod(model.method)
        addressBar.urlField.text = model.url
        originBanner.updateFromModel(model)

        pathTableModel.rowCount = 0
        for (p in model.pathParams) {
            pathTableModel.addRow(arrayOf<Any>(p.enabled, p.name, p.value, p.javaType, p.description))
        }

        queryTableModel.rowCount = 0
        for (q in model.queryParams) {
            queryTableModel.addRow(arrayOf<Any>(q.enabled, q.name, q.value, q.javaType, q.description))
        }

        bodyModeBar.setSelected(model.bodyMode, fireCallback = false)
        showBodyCard(model.bodyMode)
        jsonEditor.text = model.jsonBody
        jsonEditor.scrollToTop()
        rawEditor.text = model.rawBody
        rawEditor.scrollToTop()

        formTableModel.rowCount = 0
        for (f in model.formData) {
            formTableModel.addRow(arrayOf<Any>(f.enabled, f.name, f.fieldType.label, f.value, f.description))
        }

        headersTableModel.rowCount = 0
        for (h in model.headers) {
            headersTableModel.addRow(arrayOf<Any>(h.enabled, h.name, h.value, h.description))
        }

        authPanel.loadFromModel(model.authConfig)

        extractTableModel.rowCount = 0
        for (e in model.extractRules) {
            extractTableModel.addRow(arrayOf<Any>(e.enabled, e.source.name, e.expression, e.targetVar))
        }

        updateTabCounters()
        val targetTab = if (model.bodyMode == BodyMode.NONE && (model.pathParams.isNotEmpty() || model.queryParams.isNotEmpty())) {
            ReqTabKey.PARAMS
        } else {
            ReqTabKey.BODY
        }
        reqTabStrip.setSelected(targetTab, fireCallback = true)
    }

    private fun updateTabCounters() {
        val paramCount = pathTableModel.rowCount + queryTableModel.rowCount
        val headerCount = headersTableModel.rowCount
        val extractCount = extractTableModel.rowCount
        val effectiveAuth = IdeaApiFoxSettingsState.getInstance(project).resolveAuthForEndpoint(model.authConfig)
        val authActive = effectiveAuth.mode != AuthMode.NONE

        reqTabStrip.updateTab(ReqTabKey.PARAMS) { it.badgeCount = paramCount }
        reqTabStrip.updateTab(ReqTabKey.BODY) {
            it.dotColor = if (model.bodyMode != BodyMode.NONE) UiPalette.successGreen else null
        }
        reqTabStrip.updateTab(ReqTabKey.HEADERS) { it.badgeCount = headerCount }
        reqTabStrip.updateTab(ReqTabKey.AUTH) {
            it.trailingIcon = if (authActive) ApiFoxIcons.shieldCheck(12) { UiPalette.successGreen } else null
            it.tooltip = if (authActive) "鉴权配置：${effectiveAuth.mode.label}（生效中）" else "鉴权配置（免鉴权）"
        }
        reqTabStrip.updateTab(ReqTabKey.EXTRACT) { it.badgeCount = extractCount }
    }

    private fun stopEditingIfNeeded(table: JBTable) {
        if (table.isEditing) {
            table.cellEditor?.stopCellEditing()
        }
    }

    fun syncModelFromUi(): ApiEndpointModel {
        stopEditingIfNeeded(pathTable)
        stopEditingIfNeeded(queryTable)
        stopEditingIfNeeded(formTable)
        stopEditingIfNeeded(headersTable)
        stopEditingIfNeeded(extractTable)

        model.method = addressBar.selectedMethod
        model.url = addressBar.urlField.text.trim()

        model.pathParams.clear()
        for (r in 0 until pathTableModel.rowCount) {
            model.pathParams.add(
                ParamItem(
                    enabled = (pathTableModel.getValueAt(r, 0) as? Boolean) ?: true,
                    name = pathTableModel.getValueAt(r, 1)?.toString().orEmpty(),
                    value = pathTableModel.getValueAt(r, 2)?.toString().orEmpty(),
                    javaType = pathTableModel.getValueAt(r, 3)?.toString().orEmpty(),
                    description = pathTableModel.getValueAt(r, 4)?.toString().orEmpty(),
                    location = ParamLocation.PATH
                )
            )
        }

        model.queryParams.clear()
        for (r in 0 until queryTableModel.rowCount) {
            model.queryParams.add(
                ParamItem(
                    enabled = (queryTableModel.getValueAt(r, 0) as? Boolean) ?: true,
                    name = queryTableModel.getValueAt(r, 1)?.toString().orEmpty(),
                    value = queryTableModel.getValueAt(r, 2)?.toString().orEmpty(),
                    javaType = queryTableModel.getValueAt(r, 3)?.toString().orEmpty(),
                    description = queryTableModel.getValueAt(r, 4)?.toString().orEmpty(),
                    location = ParamLocation.QUERY
                )
            )
        }

        model.jsonBody = jsonEditor.text
        model.rawBody = rawEditor.text

        model.formData.clear()
        for (r in 0 until formTableModel.rowCount) {
            val typeStr = formTableModel.getValueAt(r, 2)?.toString().orEmpty()
            val fType = if (typeStr.equals("File", ignoreCase = true)) FormFieldType.FILE else FormFieldType.TEXT
            model.formData.add(
                FormFieldItem(
                    enabled = (formTableModel.getValueAt(r, 0) as? Boolean) ?: true,
                    name = formTableModel.getValueAt(r, 1)?.toString().orEmpty(),
                    fieldType = fType,
                    value = formTableModel.getValueAt(r, 3)?.toString().orEmpty(),
                    description = formTableModel.getValueAt(r, 4)?.toString().orEmpty()
                )
            )
        }

        model.headers.clear()
        for (r in 0 until headersTableModel.rowCount) {
            model.headers.add(
                HeaderItem(
                    enabled = (headersTableModel.getValueAt(r, 0) as? Boolean) ?: true,
                    name = headersTableModel.getValueAt(r, 1)?.toString().orEmpty(),
                    value = headersTableModel.getValueAt(r, 2)?.toString().orEmpty(),
                    description = headersTableModel.getValueAt(r, 3)?.toString().orEmpty()
                )
            )
        }

        authPanel.saveToModel(model.authConfig)

        model.extractRules.clear()
        for (r in 0 until extractTableModel.rowCount) {
            val srcStr = extractTableModel.getValueAt(r, 1)?.toString().orEmpty()
            val src = if (srcStr.contains("HEADER", ignoreCase = true)) ExtractSource.HEADER else ExtractSource.JSON_BODY
            model.extractRules.add(
                ExtractRule(
                    enabled = (extractTableModel.getValueAt(r, 0) as? Boolean) ?: true,
                    source = src,
                    expression = extractTableModel.getValueAt(r, 2)?.toString().orEmpty(),
                    targetVar = extractTableModel.getValueAt(r, 3)?.toString().orEmpty()
                )
            )
        }
        return model
    }

    private fun wireEvents() {
        sendBtn.addActionListener { triggerSendRequest() }
    }

    fun triggerNavigateToSource() {
        val current = syncModelFromUi()
        SourceCodeNavigator.navigateToEndpointSource(project, current)
    }

    fun resetStaleRuntimeOriginToFallback() {
        if (model.originType != UrlOriginType.RUNTIME_PROCESS) return
        model.originType = UrlOriginType.FALLBACK_ENV
        model.originSourceName = "{{baseUrl}}"
        model.originDetailTooltip = "运行态进程已停止，回退使用环境变量 {{baseUrl}}"
        originBanner.updateFromModel(model)
        onRoutingHeaderChangedCallback(model)
    }

    private fun triggerSendRequest() {
        if (requestInFlight) {
            activeCallRef.get()?.cancel()
            return
        }
        val current = syncModelFromUi()
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        settings.savedEndpoints[current.endpointId] = current.deepCopy()
        settings.persistSecretsToVault()
        onRoutingHeaderChangedCallback(current)

        val executor = HttpExecutorService.getInstance(project)
        val debugWaiting = settings.networkSettings.disableReadTimeoutInDebug && executor.isProjectInDebugMode()
        requestInFlight = true
        sendBtn.setSendingState(true)
        responseViewer.setLoading(debugWaiting)

        executor.executeAsync(current, activeCallRef).whenComplete { resp, err ->
            ModalityUiUtil.invokeLaterIfNeeded(ModalityState.defaultModalityState()) {
                requestInFlight = false
                sendBtn.setSendingState(false)
                if (err != null) {
                    Messages.showErrorDialog(project, "执行失败: ${err.message}", "IdeaApiFox")
                } else {
                    responseViewer.renderResponse(resp)
                    authPanel.refreshCookieSummary()
                    onEnvUpdatedCallback()
                }
            }
        }
    }

    private fun triggerSyncFromSource() {
        addressBar.syncBtn.isEnabled = false
        originBanner.setDetectingState()
        val preservedAuth = model.authConfig.deepCopy()
        onSyncFromSourceAsyncRequest(model) { synced ->
            addressBar.syncBtn.isEnabled = true
            if (synced == null) {
                originBanner.updateFromModel(model)
                Messages.showWarningDialog(project, "未能定位到源码方法或当前为空白手动请求", "IdeaApiFox")
            } else {
                if (preservedAuth.scope == AuthScope.SINGLE_OVERRIDE && preservedAuth.mode == AuthMode.NONE) {
                    preservedAuth.scope = AuthScope.INHERIT_GLOBAL
                }
                synced.authConfig = preservedAuth
                loadModel(synced)
                onRoutingHeaderChangedCallback(synced)
            }
        }
    }

    private fun copyCurlToClipboard() {
        val current = syncModelFromUi()
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val envVars = settings.getCurrentEnv().variables
        val resolvedAuth = settings.resolveAuthForEndpoint(current.authConfig)
        val curl = ExportAndCurlUtils.toCurlCommand(current, envVars, resolvedAuth)
        CopyPasteManager.getInstance().setContents(StringSelection(curl))
        Messages.showInfoMessage(project, "已复制 cURL 命令到剪贴板：\n\n$curl", "复制 cURL")
    }

    private fun buildParamsPanel(): JPanel {
        val addQueryBtn = FlatIconButton(ApiFoxIcons.plus(12), "添加 Query 参数", boxSize = 22, outlined = true)
        val delQueryBtn = FlatIconButton(ApiFoxIcons.minus(12), "删除选中参数行", boxSize = 22, outlined = true)
        addQueryBtn.addActionListener {
            queryTableModel.addRow(arrayOf<Any>(true, "param", "", "String", "手动新增"))
            updateTabCounters()
        }
        delQueryBtn.addActionListener {
            val sel = queryTable.selectedRow
            if (sel >= 0) {
                queryTableModel.removeRow(sel)
                updateTabCounters()
            }
        }

        val topPane = JPanel(BorderLayout()).apply {
            add(JBLabel("Path 路径变量").apply {
                foreground = UiPalette.mutedFg
                border = JBUI.Borders.empty(4, 6)
            }, BorderLayout.NORTH)
            add(JBScrollPane(pathTable).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)
        }
        val bottomPane = JPanel(BorderLayout()).apply {
            val bar = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(4, 6)
                add(JBLabel("Query 查询参数").apply { foreground = UiPalette.mutedFg }, BorderLayout.WEST)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(addQueryBtn)
                    add(delQueryBtn)
                }, BorderLayout.EAST)
            }
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(queryTable).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)
        }
        return JPanel(BorderLayout()).apply {
            add(JBSplitter(true, 0.35f).apply {
                firstComponent = topPane
                secondComponent = bottomPane
            }, BorderLayout.CENTER)
        }
    }

    private fun buildBodyPanel(): JPanel {
        val root = JPanel(BorderLayout())

        formatJsonBtn.addActionListener {
            runCatching {
                jsonEditor.text = prettyGson.toJson(JsonParser.parseString(jsonEditor.text))
                jsonEditor.scrollToTop()
            }.onFailure {
                Messages.showErrorDialog(project, "JSON 格式错误: ${it.message}", "格式化失败")
            }
        }
        wrapToggleBtn.addActionListener {
            val enabled = wrapToggleBtn.isSelected
            jsonEditor.setSoftWrapEnabled(enabled)
            rawEditor.setSoftWrapEnabled(enabled)
            wrapToggleBtn.toolTipText = if (enabled) "自动换行 (已启用)" else "自动换行 (已关闭)"
        }
        clearBodyBtn.addActionListener {
            when (model.bodyMode) {
                BodyMode.JSON -> jsonEditor.text = ""
                BodyMode.RAW -> rawEditor.text = ""
                else -> Unit
            }
        }

        val noneCard = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(16)
            add(JBLabel("当前请求无 Body 报文体").apply { foreground = JBColor.GRAY }, BorderLayout.NORTH)
        }

        // Form / Multipart 面板（纯图标微工具条）
        val formPanel = JPanel(BorderLayout())
        val formToolbar = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 8)
            add(JBLabel("Form / Multipart 字段").apply { foreground = UiPalette.mutedFg }, BorderLayout.WEST)
            val rightBtns = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                val addTextBtn = FlatIconButton(ApiFoxIcons.plus(12), "新增文本字段", boxSize = 22, outlined = true)
                val addFileBtn = FlatIconButton(ApiFoxIcons.folder(12), "新增文件字段并选择本地文件...", boxSize = 22, outlined = true)
                val pickFileBtn = FlatIconButton(ApiFoxIcons.exportUp(12), "为当前选中行选择本地文件...", boxSize = 22, outlined = true)
                val delFormBtn = FlatIconButton(ApiFoxIcons.minus(12), "删除选中字段", boxSize = 22, outlined = true)

                addTextBtn.addActionListener { formTableModel.addRow(arrayOf<Any>(true, "field", "Text", "", "")) }
                addFileBtn.addActionListener {
                    formTableModel.addRow(arrayOf<Any>(true, "file", "File", "", "Multipart 文件"))
                    chooseFileForFormRow(formTableModel.rowCount - 1)
                }
                pickFileBtn.addActionListener {
                    if (formTableModel.rowCount == 0) {
                        formTableModel.addRow(arrayOf<Any>(true, "file", "File", "", "Multipart 文件"))
                    }
                    val row = formTable.selectedRow.takeIf { it >= 0 } ?: 0
                    chooseFileForFormRow(row)
                }
                delFormBtn.addActionListener {
                    val row = formTable.selectedRow
                    if (row >= 0) formTableModel.removeRow(row)
                }
                add(addTextBtn)
                add(addFileBtn)
                add(pickFileBtn)
                add(delFormBtn)
            }
            add(rightBtns, BorderLayout.EAST)
        }
        formPanel.add(formToolbar, BorderLayout.NORTH)
        formPanel.add(JBScrollPane(formTable).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)

        bodyCardPanel.add(noneCard, "NONE")
        bodyCardPanel.add(formPanel, "FORM")
        bodyCardPanel.add(jsonEditor, "JSON")
        bodyCardPanel.add(rawEditor, "RAW")

        root.add(bodyTopBar, BorderLayout.NORTH)
        root.add(bodyCardPanel, BorderLayout.CENTER)
        return root
    }

    private fun chooseFileForFormRow(row: Int) {
        val desc = FileChooserDescriptorFactory.createSingleFileDescriptor()
        FileChooser.chooseFile(desc, project, null) { vFile ->
            formTableModel.setValueAt("File", row, 2)
            formTableModel.setValueAt(vFile.path, row, 3)
            val currentDesc = formTableModel.getValueAt(row, 4)?.toString().orEmpty().trim()
            if (currentDesc.isEmpty() || currentDesc == "Multipart 文件" || currentDesc.startsWith("Multipart (")) {
                val mime = MimeTypeDetector.detectContentType(File(vFile.path))
                formTableModel.setValueAt("Multipart ($mime)", row, 4)
            }
        }
    }

    private fun showBodyCard(mode: BodyMode) {
        val key = when (mode) {
            BodyMode.NONE -> "NONE"
            BodyMode.FORM_DATA, BodyMode.URL_ENCODED -> "FORM"
            BodyMode.JSON -> "JSON"
            BodyMode.RAW -> "RAW"
        }
        bodyCardLayout.show(bodyCardPanel, key)
        formatJsonBtn.isVisible = (mode == BodyMode.JSON)
        val hasTextEditor = (mode == BodyMode.JSON || mode == BodyMode.RAW)
        wrapToggleBtn.isVisible = hasTextEditor
        clearBodyBtn.isVisible = hasTextEditor
    }

    private fun buildHeadersPanel(): JPanel {
        val addBtn = FlatIconButton(ApiFoxIcons.plus(12), "添加 Header", boxSize = 22, outlined = true)
        val delBtn = FlatIconButton(ApiFoxIcons.minus(12), "删除选中 Header", boxSize = 22, outlined = true)
        addBtn.addActionListener {
            headersTableModel.addRow(arrayOf<Any>(true, "X-Custom", "", "手动新增"))
            updateTabCounters()
        }
        delBtn.addActionListener {
            val row = headersTable.selectedRow
            if (row >= 0) {
                headersTableModel.removeRow(row)
                updateTabCounters()
            }
        }
        return JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(4, 8)
                add(JBLabel("自定义请求头").apply { foreground = UiPalette.mutedFg }, BorderLayout.WEST)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(addBtn)
                    add(delBtn)
                }, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(JBScrollPane(headersTable).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)
        }
    }

    private fun buildExtractPanel(): JPanel {
        val addBtn = FlatIconButton(ApiFoxIcons.plus(12), "新增后置提取规则", boxSize = 22, outlined = true)
        val delBtn = FlatIconButton(ApiFoxIcons.minus(12), "删除选中规则", boxSize = 22, outlined = true)
        addBtn.addActionListener {
            extractTableModel.addRow(arrayOf<Any>(true, "JSON_BODY", "$.data.accessToken", "access_token"))
            updateTabCounters()
        }
        delBtn.addActionListener {
            val row = extractTable.selectedRow
            if (row >= 0) {
                extractTableModel.removeRow(row)
                updateTabCounters()
            }
        }
        return JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(4, 8)
                add(JBLabel("响应后自动提取字段写入环境变量").apply { foreground = UiPalette.mutedFg }, BorderLayout.WEST)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(addBtn)
                    add(delBtn)
                }, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(JBScrollPane(extractTable).apply { verticalScrollBar.unitIncrement = 16 }, BorderLayout.CENTER)
        }
    }
}
