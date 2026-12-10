package com.apifox.idea.ui.response

import com.apifox.idea.model.ApiResponseModel
import com.apifox.idea.ui.common.*
import com.apifox.idea.ui.waterfall.WaterfallChartPanel
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.*
import javax.swing.table.DefaultTableModel

/**
 * 合一式响应洞察面板（UI 2.0 极简图标化 + 响应式）：
 * 统一采用 UnderlineTabStrip 扁平下划线页签栏，与请求编排区视觉对齐；
 * 宽屏时响应页签与状态/耗时指标合于单行；紧凑屏隐藏体积后缀；极窄屏折为双行防止任何裁切遮挡。
 */
class ResponseViewerPanel(private val project: Project) : JBPanel<ResponseViewerPanel>(BorderLayout()) {

    private enum class RespTabKey { BODY, HEADERS, COOKIES, WATERFALL }

    private var currentTier: WidthTier = WidthTier.WIDE

    private val cardLayout = CardLayout()
    private val cardsContainer = JPanel(cardLayout)

    private val respTabStrip: UnderlineTabStrip<RespTabKey> = UnderlineTabStrip(
        specs = listOf(
            UnderlineTabStrip.TabSpec(RespTabKey.BODY, "响应 Body"),
            UnderlineTabStrip.TabSpec(RespTabKey.HEADERS, "Headers"),
            UnderlineTabStrip.TabSpec(RespTabKey.COOKIES, "Cookies"),
            UnderlineTabStrip.TabSpec(RespTabKey.WATERFALL, "耗时分析")
        ),
        initialSelected = RespTabKey.BODY,
        withBottomLine = false
    ) { tab ->
        cardLayout.show(cardsContainer, tab.name)
    }

    private val statusBadge = StatusPillLabel("等待发送")
    private val timingChipBtn = TimingPillButton("-- ms") {
        respTabStrip.setSelected(RespTabKey.WATERFALL, fireCallback = true)
    }
    private val sizeAndConnLabel = JBLabel("").apply {
        foreground = UiPalette.mutedFg
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(11f))
    }

    private val statusArea = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), JBUI.scale(4))).apply {
        isOpaque = false
        add(statusBadge)
        add(timingChipBtn)
        add(sizeAndConnLabel)
    }

    private val headerHost = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.customLineBottom(UiPalette.borderColor)
    }

    private val jsonFileType = FileTypeManager.getInstance().getFileTypeByExtension("json")
    private val bodyEditor = MultiLineCodeEditorField(project, jsonFileType, viewerMode = true, initialSoftWrap = true)
    private val viewModeBar = SegmentedPillBar(
        items = listOf(
            PillItem(true, "Pretty", "Pretty", "格式化缩进显示"),
            PillItem(false, "Raw", "Raw", "原始报文内容")
        ),
        initialSelected = true
    ) { pretty ->
        prettyMode = pretty
        renderBodyContent()
    }
    private val wrapToggleBtn = FlatToggleIconButton(ApiFoxIcons.softWrap(13), "自动换行 (已启用)", initialSelected = true, boxSize = 24)
    private val copyBodyBtn = FlatIconButton(ApiFoxIcons.copy(13), "复制响应正文到剪贴板", boxSize = 24)
    private val saveBodyBtn = FlatIconButton(ApiFoxIcons.downloadSave(13), "保存响应内容或二进制文件...", boxSize = 24)

    private val imagePreviewLabel = JBLabel("", SwingConstants.CENTER)
    private val bodyCardPanel = JPanel(CardLayout())

    private val headersTableModel = object : DefaultTableModel(arrayOf("Header 名", "Header 值"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val cookiesTableModel = object : DefaultTableModel(arrayOf("Cookie 名", "Cookie 值", "Domain", "HttpOnly"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val waterfallPanel = WaterfallChartPanel()

    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private var currentResponse: ApiResponseModel? = null
    private var prettyMode: Boolean = true

    init {
        minimumSize = Dimension(JBUI.scale(220), JBUI.scale(100))
        rebuildHeaderLayout()

        val bodyWrapper = JPanel(BorderLayout())
        val bodyToolbar = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = true
            background = UiPalette.surfaceBg
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(UiPalette.borderColor),
                JBUI.Borders.empty(4, 10)
            )
            add(viewModeBar, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(3), 0)).apply {
                isOpaque = false
                add(wrapToggleBtn)
                add(copyBodyBtn)
                add(saveBodyBtn)
            }, BorderLayout.EAST)
        }
        bodyCardPanel.add(bodyEditor, "TEXT")
        bodyCardPanel.add(JBScrollPane(imagePreviewLabel).apply { verticalScrollBar.unitIncrement = 16 }, "IMAGE")
        bodyWrapper.add(bodyToolbar, BorderLayout.NORTH)
        bodyWrapper.add(bodyCardPanel, BorderLayout.CENTER)

        cardsContainer.add(bodyWrapper, RespTabKey.BODY.name)
        cardsContainer.add(JBScrollPane(JBTable(headersTableModel)).apply { verticalScrollBar.unitIncrement = 16 }, RespTabKey.HEADERS.name)
        cardsContainer.add(JBScrollPane(JBTable(cookiesTableModel)).apply { verticalScrollBar.unitIncrement = 16 }, RespTabKey.COOKIES.name)
        cardsContainer.add(JBScrollPane(waterfallPanel).apply { verticalScrollBar.unitIncrement = 16 }, RespTabKey.WATERFALL.name)

        add(headerHost, BorderLayout.NORTH)
        add(cardsContainer, BorderLayout.CENTER)

        wrapToggleBtn.addActionListener {
            val enabled = wrapToggleBtn.isSelected
            bodyEditor.setSoftWrapEnabled(enabled)
            wrapToggleBtn.toolTipText = if (enabled) "自动换行 (已启用)" else "自动换行 (已关闭)"
        }
        copyBodyBtn.addActionListener { copyResponseBody() }
        saveBodyBtn.addActionListener { saveResponseToDisk() }

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val tier = resolveWidthTier(width)
                if (tier != currentTier) {
                    currentTier = tier
                    respTabStrip.setCompactGap(tier != WidthTier.WIDE)
                    rebuildHeaderLayout()
                }
            }
        })
    }

    private fun rebuildHeaderLayout() {
        headerHost.removeAll()
        statusArea.border = JBUI.Borders.empty(0, 6, 0, 10)

        if (currentTier == WidthTier.NARROW) {
            val topRow = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.customLineBottom(UiPalette.borderColor)
                add(respTabStrip, BorderLayout.CENTER)
            }
            val bottomRow = JPanel(BorderLayout()).apply {
                isOpaque = true
                background = UiPalette.surfaceBg
                border = JBUI.Borders.empty(2, 6)
                add(statusArea, BorderLayout.CENTER)
            }
            statusArea.layout = FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))
            sizeAndConnLabel.isVisible = sizeAndConnLabel.text.isNotBlank()
            headerHost.add(topRow, BorderLayout.NORTH)
            headerHost.add(bottomRow, BorderLayout.SOUTH)
        } else {
            statusArea.layout = FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), JBUI.scale(4))
            sizeAndConnLabel.isVisible = (currentTier == WidthTier.WIDE && sizeAndConnLabel.text.isNotBlank())
            headerHost.add(respTabStrip, BorderLayout.CENTER)
            headerHost.add(statusArea, BorderLayout.EAST)
        }
        headerHost.revalidate()
        headerHost.repaint()
    }

    fun setLoading(debugWaiting: Boolean = false) {
        if (debugWaiting) {
            statusBadge.setStatus("调试等待中...", StatusPillLabel.Kind.LOADING)
            timingChipBtn.text = "断点不限时"
            timingChipBtn.toolTipText = "当前检测到 Debug 会话，已自动放开读取超时等待断点放行"
        } else {
            statusBadge.setStatus("发送中...", StatusPillLabel.Kind.LOADING)
            timingChipBtn.text = "采集中..."
            timingChipBtn.toolTipText = "请求发送中..."
        }
        sizeAndConnLabel.text = ""
        sizeAndConnLabel.isVisible = false
    }

    fun resetToIdle() {
        currentResponse = null
        statusBadge.setStatus("等待发送", StatusPillLabel.Kind.IDLE)
        timingChipBtn.text = "-- ms"
        sizeAndConnLabel.text = ""
        sizeAndConnLabel.isVisible = false
        headersTableModel.rowCount = 0
        cookiesTableModel.rowCount = 0
        respTabStrip.updateTab(RespTabKey.HEADERS) { it.badgeCount = 0 }
        respTabStrip.updateTab(RespTabKey.COOKIES) { it.badgeCount = 0 }
        bodyEditor.text = ""
        (bodyCardPanel.layout as CardLayout).show(bodyCardPanel, "TEXT")
        rebuildHeaderLayout()
    }

    fun renderResponse(resp: ApiResponseModel) {
        currentResponse = resp

        val ok = resp.statusCode in 200..299
        when {
            resp.statusCode > 0 -> {
                statusBadge.setStatus(
                    "${resp.statusCode} ${resp.statusText}",
                    if (ok) StatusPillLabel.Kind.SUCCESS else StatusPillLabel.Kind.ERROR
                )
            }
            resp.statusText == "已取消" -> {
                statusBadge.setStatus("已取消", StatusPillLabel.Kind.IDLE)
            }
            else -> {
                statusBadge.setStatus("请求异常", StatusPillLabel.Kind.ERROR)
            }
        }

        val msText = "${String.format("%.2f", resp.timing.totalMs)} ms"
        timingChipBtn.text = msText
        val connTag = if (resp.timing.connectionReused) "Keep-Alive" else "新建连接"
        val tlsTag = resp.timing.tlsProtocol?.let { " · $it" } ?: ""
        val metaText = "${formatBytes(resp.sizeBytes)} · $connTag$tlsTag"
        sizeAndConnLabel.text = metaText
        sizeAndConnLabel.isVisible = (currentTier != WidthTier.COMPACT)
        timingChipBtn.toolTipText = "总耗时 $msText ($metaText) — 点击查看 7 阶段耗时瀑布图"
        statusBadge.toolTipText = "${resp.statusCode} ${resp.statusText} · $metaText"

        headersTableModel.rowCount = 0
        for ((k, v) in resp.headers) {
            headersTableModel.addRow(arrayOf<Any>(k, v))
        }
        respTabStrip.updateTab(RespTabKey.HEADERS) { it.badgeCount = resp.headers.size }

        cookiesTableModel.rowCount = 0
        for (c in resp.capturedCookies) {
            cookiesTableModel.addRow(arrayOf<Any>(c.name, c.value, c.domain, if (c.httpOnly) "是" else "否"))
        }
        respTabStrip.updateTab(RespTabKey.COOKIES) { it.badgeCount = resp.capturedCookies.size }

        waterfallPanel.updateTiming(resp.timing)
        renderBodyContent()
        rebuildHeaderLayout()
    }

    internal fun currentRenderedBodyText(): String = bodyEditor.text

    private fun renderBodyContent() {
        val resp = currentResponse ?: return
        val cl = bodyCardPanel.layout as CardLayout
        if (resp.isImage() && resp.bodyBytes.isNotEmpty()) {
            imagePreviewLabel.icon = ImageIcon(resp.bodyBytes)
            imagePreviewLabel.text = ""
            cl.show(bodyCardPanel, "IMAGE")
            return
        }

        cl.show(bodyCardPanel, "TEXT")
        val display = if (prettyMode) formatJsonIfPossible(resp.bodyText) else resp.bodyText
        bodyEditor.text = display
        bodyEditor.scrollToTop()
    }

    private fun formatJsonIfPossible(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return raw
        return runCatching {
            prettyGson.toJson(JsonParser.parseString(trimmed))
        }.getOrDefault(raw)
    }

    private fun copyResponseBody() {
        val text = bodyEditor.text
        if (text.isBlank()) return
        CopyPasteManager.getInstance().setContents(StringSelection(text))
        val prev = sizeAndConnLabel.text
        sizeAndConnLabel.text = "已复制报文"
        sizeAndConnLabel.isVisible = true
        Timer(1400) {
            sizeAndConnLabel.text = prev
            sizeAndConnLabel.isVisible = (currentTier != WidthTier.COMPACT && prev.isNotBlank())
        }.apply {
            isRepeats = false
            start()
        }
    }

    private fun saveResponseToDisk() {
        val resp = currentResponse ?: return
        val defaultName = if (resp.isBinaryDownload()) "response.bin" else "response.json"
        val descriptor = FileSaverDescriptor("保存响应内容", "选择保存位置")
        val wrapper = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save(defaultName) ?: return
        runCatching {
            val bytes = if (resp.isBinaryDownload() || resp.isImage()) resp.bodyBytes else bodyEditor.text.toByteArray()
            File(wrapper.file.absolutePath).writeBytes(bytes)
            Messages.showInfoMessage(project, "已保存到: ${wrapper.file.absolutePath}", "IdeaApiFox")
        }.onFailure {
            Messages.showErrorDialog(project, "保存失败: ${it.message}", "IdeaApiFox")
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format("%.2f KB", bytes / 1024.0)
            else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }

    private class StatusPillLabel(initial: String) : JBLabel(initial) {
        enum class Kind { IDLE, LOADING, SUCCESS, ERROR }

        private var pillBg: Color = UiPalette.surfaceBg
        private var pillFg: Color = UiPalette.mutedFg

        init {
            isOpaque = false
            border = JBUI.Borders.empty(2, 7)
            font = Font(Font.MONOSPACED, Font.BOLD, JBUI.scaleFontSize(11f))
        }

        fun setStatus(text: String, kind: Kind) {
            this.text = text
            when (kind) {
                Kind.IDLE -> {
                    pillBg = UiPalette.surfaceBg
                    pillFg = UiPalette.mutedFg
                }
                Kind.LOADING -> {
                    pillBg = UiPalette.primarySoftBg
                    pillFg = UiPalette.primaryBlue
                }
                Kind.SUCCESS -> {
                    pillBg = JBColor(Color(22, 163, 74, 34), Color(74, 222, 128, 38))
                    pillFg = UiPalette.successGreen
                }
                Kind.ERROR -> {
                    pillBg = JBColor(Color(220, 38, 38, 34), Color(248, 113, 113, 38))
                    pillFg = UiPalette.dangerRed
                }
            }
            repaint()
        }

        override fun getForeground(): Color? = pillFg

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = pillBg
                val arc = JBUI.scale(6)
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    private class TimingPillButton(initial: String, onClick: () -> Unit) :
        JButton(initial, ApiFoxIcons.clockTiny(11) { UiPalette.primaryBlue }) {

        private var hovered = false

        init {
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            iconTextGap = JBUI.scale(4)
            border = JBUI.Borders.empty(2, 7)
            font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(11f))
            toolTipText = "点击切换至 7 阶段耗时瀑布图"
            addActionListener { onClick() }
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }
            })
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(6).toFloat()
                g2.color = if (hovered) UiPalette.hoverOverlay() else UiPalette.surfaceBg
                g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
                g2.color = if (hovered) UiPalette.primaryBlue else UiPalette.borderColor
                g2.stroke = BasicStroke(1f)
                g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }
}
