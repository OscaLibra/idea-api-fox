package com.apifox.idea.ui.request

import com.apifox.idea.auth.VariableInterpolator
import com.apifox.idea.model.ApiEndpointModel
import com.apifox.idea.model.UrlOriginType
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.apifox.idea.ui.common.ApiFoxIcons
import com.apifox.idea.ui.common.FlatIconButton
import com.apifox.idea.ui.common.UiPalette
import com.apifox.idea.ui.common.WidthTier
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.*
import java.net.URI
import javax.swing.Icon
import javax.swing.JComponent

/**
 * 24px 极简 URL 来源溯源与端口/上下文微条（UI 2.0）：
 * 以高对比 6 色圆角胶囊区分当前 URL 来源，端口与上下文附闪电/文件夹线性微标并省略冗长前缀，
 * 右侧仅保留「重新探测 ↻」与「探测诊断日志 📈」两个 22×22 线性图标按钮。
 */
class UrlOriginBannerPanel(
    private val project: Project,
    private val onReDetectClick: () -> Unit
) : JBPanel<UrlOriginBannerPanel>(BorderLayout()) {

    internal val originBadge = RoundedBadgeLabel("默认 · {{baseUrl}}", withDot = true)
    internal val portBadge = RoundedBadgeLabel("--", mono = true, leadingIcon = ApiFoxIcons.boltPort(11) { it?.foreground ?: UiPalette.primaryBlue })
    internal val contextPathBadge = RoundedBadgeLabel("/", mono = true, leadingIcon = ApiFoxIcons.folderCtx(11) { it?.foreground ?: UiPalette.mutedFg })

    private val reDetectBtn = FlatIconButton(
        ApiFoxIcons.refresh(13),
        "清空缓存并重新探测运行态进程、远程 Nacos 或本地配置",
        boxSize = 22
    )
    private val traceLogBtn = FlatIconButton(
        ApiFoxIcons.pulseLog(13),
        "查看本次 URL 探测诊断轨迹日志",
        boxSize = 22
    )
    private var latestTraceLog: String = ""
    private var lastModel: ApiEndpointModel? = null
    private var currentTier: WidthTier = WidthTier.WIDE

    init {
        isOpaque = false
        border = JBUI.Borders.empty(4, 10, 6, 10)

        val leftChips = JBPanel<JBPanel<*>>().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            isOpaque = false
            add(originBadge)
            add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6)))
            add(portBadge)
            add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6)))
            add(contextPathBadge)
        }
        val rightBox = JBPanel<JBPanel<*>>().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            isOpaque = false
            add(reDetectBtn)
            add(javax.swing.Box.createHorizontalStrut(JBUI.scale(2)))
            add(traceLogBtn)
        }

        add(leftChips, BorderLayout.CENTER)
        add(rightBox, BorderLayout.EAST)

        reDetectBtn.addActionListener { onReDetectClick() }
        traceLogBtn.addActionListener { showTraceDialog() }
    }

    private fun showTraceDialog() {
        val logText = latestTraceLog.ifBlank { "暂无探测轨迹记录，请点击 [重新探测] 触发一次完整扫描。" }
        val area = JBTextArea(logText, 16, 68).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        }
        object : DialogWrapper(project) {
            init {
                title = "IdeaApiFox URL 探测诊断日志"
                init()
            }

            override fun createCenterPanel(): JComponent {
                return JBScrollPane(area).apply { preferredSize = Dimension(680, 340) }
            }
        }.show()
    }

    fun setDetectingState() {
        reDetectBtn.isEnabled = false
        reDetectBtn.toolTipText = "正在探测中..."
    }

    fun applyWidthTier(tier: WidthTier) {
        if (currentTier == tier) return
        currentTier = tier
        lastModel?.let { updateFromModel(it) }
    }

    fun updateFromModel(model: ApiEndpointModel) {
        lastModel = model
        reDetectBtn.isEnabled = true
        reDetectBtn.toolTipText = "清空缓存并重新探测运行态进程、远程 Nacos 或本地配置"
        latestTraceLog = model.originTraceLog.orEmpty()

        val type = model.originType ?: UrlOriginType.FALLBACK_ENV
        val sourceName = model.originSourceName?.takeIf { it.isNotBlank() } ?: "{{baseUrl}}"
        val iconPrefix = when (type) {
            UrlOriginType.RUNTIME_PROCESS -> "运行态"
            UrlOriginType.REMOTE_NACOS -> "Nacos"
            UrlOriginType.RUN_CONFIG_ARGS -> "启动参数"
            UrlOriginType.LOCAL_CONFIG_FILE -> "本地"
            UrlOriginType.OPEN_FEIGN -> "Feign"
            UrlOriginType.FALLBACK_ENV -> "默认"
        }

        val maxSrcLen = when (currentTier) {
            WidthTier.WIDE -> 26
            WidthTier.COMPACT -> 18
            WidthTier.NARROW -> 12
        }
        val shortSource = if (sourceName.length > maxSrcLen) sourceName.take(maxSrcLen - 1) + "…" else sourceName
        originBadge.text = "$iconPrefix · $shortSource"
        originBadge.toolTipText = model.originDetailTooltip ?: "${type.label}: $sourceName"
        applyOriginPalette(type)

        val envVars = IdeaApiFoxSettingsState.getInstance(project).getCurrentEnv().variables
        val resolvedUrl = VariableInterpolator.interpolate(model.url, envVars)
        val envExplicitPort = runCatching {
            val u = URI(resolvedUrl)
            if (u.port > 0) u.port else null
        }.getOrNull()

        val displayPort = model.detectedServerPort
        if (displayPort != null) {
            portBadge.text = "$displayPort"
            portBadge.toolTipText = "server.port: $displayPort（由 ${type.label} 识别）"
        } else if (envExplicitPort != null) {
            portBadge.text = "$envExplicitPort"
            portBadge.toolTipText = "server.port: $envExplicitPort（来自环境变量 $resolvedUrl）"
        } else {
            portBadge.text = "--"
            portBadge.toolTipText = "未能识别端口号（点击右侧波形图标查看探测日志）"
        }

        val ctx = model.detectedContextPath.orEmpty()
        if (ctx.isNotBlank() && ctx != "/") {
            contextPathBadge.text = ctx
            contextPathBadge.toolTipText = "context-path: $ctx"
        } else {
            contextPathBadge.text = "/"
            contextPathBadge.toolTipText = "context-path: / (根路径)"
        }

        portBadge.setPalette(
            bg = JBColor(Color(0xF0, 0xF7, 0xFF), Color(0x1D, 0x29, 0x3A)),
            bd = JBColor(Color(0x93, 0xC5, 0xFD), Color(0x2B, 0x4C, 0x7E)),
            fg = JBColor(Color(0x03, 0x69, 0xA1), Color(0x93, 0xC5, 0xFD)),
            dot = null
        )
        contextPathBadge.setPalette(
            bg = JBColor(Color(0xF4, 0xF5, 0xF7), Color(0x26, 0x28, 0x2E)),
            bd = JBColor(Color(0xD1, 0xD5, 0xDB), Color(0x43, 0x46, 0x4E)),
            fg = JBColor(Color(0x4B, 0x55, 0x63), Color(0xD1, 0xD5, 0xDB)),
            dot = null
        )

        revalidate()
        repaint()
    }

    private fun applyOriginPalette(type: UrlOriginType) {
        when (type) {
            UrlOriginType.RUNTIME_PROCESS -> originBadge.setPalette(
                bg = JBColor(Color(0xDC, 0xFC, 0xE7), Color(0x14, 0x43, 0x27)),
                bd = JBColor(Color(0x22, 0xC5, 0x5E), Color(0x22, 0xC5, 0x5E)),
                fg = JBColor(Color(0x16, 0x65, 0x34), Color(0x86, 0xEF, 0xAC)),
                dot = JBColor(Color(0x16, 0xA3, 0x4A), Color(0x4A, 0xDE, 0x80))
            )
            UrlOriginType.REMOTE_NACOS -> originBadge.setPalette(
                bg = JBColor(Color(0xDB, 0xEA, 0xFE), Color(0x1E, 0x3A, 0x8A)),
                bd = JBColor(Color(0x3B, 0x82, 0xF6), Color(0x3B, 0x82, 0xF6)),
                fg = JBColor(Color(0x1E, 0x40, 0xAF), Color(0x93, 0xC5, 0xFD)),
                dot = JBColor(Color(0x25, 0x63, 0xEB), Color(0x60, 0xA5, 0xFA))
            )
            UrlOriginType.RUN_CONFIG_ARGS -> originBadge.setPalette(
                bg = JBColor(Color(0xF3, 0xE8, 0xFF), Color(0x3B, 0x1D, 0x6E)),
                bd = JBColor(Color(0xA8, 0x55, 0xF7), Color(0xA8, 0x55, 0xF7)),
                fg = JBColor(Color(0x6B, 0x21, 0xA8), Color(0xDD, 0xD6, 0xFE)),
                dot = JBColor(Color(0x93, 0x33, 0xEA), Color(0xC0, 0x84, 0xFC))
            )
            UrlOriginType.LOCAL_CONFIG_FILE -> originBadge.setPalette(
                bg = JBColor(Color(0xFE, 0xF3, 0xC7), Color(0x5B, 0x2E, 0x0F)),
                bd = JBColor(Color(0xF5, 0x9E, 0x0B), Color(0xF5, 0x9E, 0x0B)),
                fg = JBColor(Color(0x92, 0x40, 0x0E), Color(0xFD, 0xE6, 0x8A)),
                dot = JBColor(Color(0xD9, 0x77, 0x06), Color(0xFB, 0xBF, 0x24))
            )
            UrlOriginType.OPEN_FEIGN -> originBadge.setPalette(
                bg = JBColor(Color(0xCF, 0xFA, 0xFE), Color(0x16, 0x4E, 0x63)),
                bd = JBColor(Color(0x06, 0xB6, 0xD4), Color(0x06, 0xB6, 0xD4)),
                fg = JBColor(Color(0x15, 0x5E, 0x75), Color(0xA5, 0xF3, 0xFC)),
                dot = JBColor(Color(0x08, 0x91, 0xB2), Color(0x22, 0xD3, 0xEE))
            )
            UrlOriginType.FALLBACK_ENV -> originBadge.setPalette(
                bg = JBColor(Color(0xE5, 0xE7, 0xEB), Color(0x37, 0x41, 0x51)),
                bd = JBColor(Color(0x9C, 0xA3, 0xAF), Color(0x6B, 0x72, 0x80)),
                fg = JBColor(Color(0x37, 0x41, 0x51), Color(0xE5, 0xE7, 0xEB)),
                dot = JBColor(Color(0x6B, 0x72, 0x80), Color(0x9C, 0xA3, 0xAF))
            )
        }
    }

    internal class RoundedBadgeLabel(
        initialText: String,
        mono: Boolean = false,
        private val withDot: Boolean = false,
        leadingIcon: Icon? = null
    ) : JBLabel(initialText) {

        var badgeBg: Color = JBColor(Color(0xE5, 0xE7, 0xEB), Color(0x37, 0x41, 0x51))
            private set
        var badgeBorder: Color = JBColor(Color(0x9C, 0xA3, 0xAF), Color(0x6B, 0x72, 0x80))
            private set
        var badgeFg: Color? = JBColor(Color(0x37, 0x41, 0x51), Color(0xE5, 0xE7, 0xEB))
            private set
        var dotColor: Color? = JBColor(Color(0x6B, 0x72, 0x80), Color(0x9C, 0xA3, 0xAF))
            private set

        init {
            isOpaque = false
            if (leadingIcon != null) {
                icon = leadingIcon
                iconTextGap = JBUI.scale(4)
            }
            val leftPad = if (withDot) 16 else 8
            border = JBUI.Borders.empty(2, leftPad, 2, 8)
            font = if (mono) {
                Font(Font.MONOSPACED, Font.BOLD, (font.size - 1).coerceAtLeast(11))
            } else {
                font.deriveFont(Font.BOLD, (font.size - 1).coerceAtLeast(11).toFloat())
            }
        }

        // 防止 Swing DarculaLabelUI 在 updateUI() 时覆盖自定义高对比前景色（父类构造期间子类字段未初始化需判空）
        override fun getForeground(): Color? {
            return badgeFg ?: super.getForeground()
        }

        fun setPalette(bg: Color, bd: Color, fg: Color, dot: Color?) {
            badgeBg = bg
            badgeBorder = bd
            badgeFg = fg
            dotColor = dot
            super.setForeground(fg)
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = height - 1
            g2.color = badgeBg
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.stroke = BasicStroke(1.1f)
            g2.color = badgeBorder
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)

            val dc = dotColor
            if (withDot && dc != null) {
                g2.color = dc
                val d = JBUI.scale(6)
                val y = (height - d) / 2
                g2.fillOval(JBUI.scale(6), y, d, d)
            }
            g2.dispose()
            super.paintComponent(g)
        }
    }
}
