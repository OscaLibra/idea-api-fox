package com.apifox.idea.ui.common

import com.apifox.idea.model.EnvProfile
import com.apifox.idea.model.HttpMethodType
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

enum class WidthTier {
    WIDE,
    COMPACT,
    NARROW
}

fun resolveWidthTier(widthPx: Int): WidthTier {
    if (widthPx <= 0) return WidthTier.WIDE
    return when {
        widthPx < JBUI.scale(420) -> WidthTier.NARROW
        widthPx < JBUI.scale(540) -> WidthTier.COMPACT
        else -> WidthTier.WIDE
    }
}

object UiPalette {
    val primaryBlue: Color = JBColor(Color(0x35, 0x74, 0xF0), Color(0x4C, 0x8B, 0xF5))
    val primarySoftBg: Color = JBColor(Color(53, 116, 240, 36), Color(76, 139, 245, 48))
    val successGreen: Color = JBColor(Color(0x16, 0xA3, 0x4A), Color(0x4A, 0xDE, 0x80))
    val warningAmber: Color = JBColor(Color(0xD9, 0x77, 0x06), Color(0xFB, 0xBF, 0x24))
    val dangerRed: Color = JBColor(Color(0xDC, 0x26, 0x26), Color(0xF8, 0x71, 0x71))
    val purpleViolet: Color = JBColor(Color(0x93, 0x33, 0xEA), Color(0xC0, 0x84, 0xFC))

    val surfaceBg: Color = JBColor(Color(0xF7, 0xF8, 0xFA), Color(0x2B, 0x2D, 0x30))
    val cardBg: Color = JBColor(Color(0xFF, 0xFF, 0xFF), Color(0x1E, 0x1F, 0x22))
    val borderColor: Color = JBColor(Color(0xDF, 0xE1, 0xE5), Color(0x39, 0x3B, 0x40))
    val mutedFg: Color = JBColor(Color(0x6C, 0x70, 0x7E), Color(0x86, 0x8A, 0x91))

    // 纯实色调色板（alpha = 255）：严禁 isOpaque = true 组件使用半透明颜色，避免 Swing 重影透底
    val popupBg: Color = JBColor(Color(0xFF, 0xFF, 0xFF), Color(0x25, 0x27, 0x2B))
    val popupBorder: Color = JBColor(Color(0xD8, 0xDB, 0xE2), Color(0x43, 0x46, 0x4E))
    val popupHoverBg: Color = JBColor(Color(0xF0, 0xF3, 0xF8), Color(0x32, 0x36, 0x3E))
    val popupActiveBg: Color = JBColor(Color(0xE8, 0xF0, 0xFE), Color(0x23, 0x34, 0x4E))
    val pillTrackBg: Color = JBColor(Color(0xEC, 0xEF, 0xF3), Color(0x1E, 0x1F, 0x22))
    val badgeBg: Color = JBColor(Color(0xE5, 0xE8, 0xEF), Color(0x35, 0x38, 0x40))
    val tabTrackBg: Color = JBColor(Color(0xEB, 0xEE, 0xF4), Color(0x18, 0x19, 0x1C))
    val tabIdleBg: Color = JBColor(Color(0xF4, 0xF6, 0xFA), Color(0x23, 0x25, 0x2A))
    val tabHoverBg: Color = JBColor(Color(0xFA, 0xFB, 0xFD), Color(0x2C, 0x2F, 0x36))

    fun hoverOverlay(baseFg: Color = JBColor.foreground()): Color =
        Color(baseFg.red, baseFg.green, baseFg.blue, 24)

    fun methodColor(method: HttpMethodType): Color = when (method) {
        HttpMethodType.GET, HttpMethodType.HEAD -> successGreen
        HttpMethodType.POST -> warningAmber
        HttpMethodType.PUT, HttpMethodType.OPTIONS -> primaryBlue
        HttpMethodType.DELETE -> dangerRed
        HttpMethodType.PATCH -> purpleViolet
    }
}

/**
 * 响应式自动折行流式布局：根据父容器当前宽度计算折行后的真实首选高度。
 */
class ResponsiveWrapLayout(
    align: Int = LEFT,
    hgap: Int = JBUI.scale(6),
    vgap: Int = JBUI.scale(4)
) : FlowLayout(align, hgap, vgap) {

    override fun preferredLayoutSize(target: Container): Dimension = layoutSize(target, true)

    override fun minimumLayoutSize(target: Container): Dimension = Dimension(JBUI.scale(60), JBUI.scale(26))

    private fun layoutSize(target: Container, preferred: Boolean): Dimension {
        synchronized(target.treeLock) {
            val targetWidth = target.width.takeIf { it > 0 } ?: Int.MAX_VALUE
            val insets = target.insets
            val maxWidth = (targetWidth - insets.left - insets.right - hgap * 2).coerceAtLeast(JBUI.scale(80))
            val dim = Dimension(0, 0)
            var rowWidth = 0
            var rowHeight = 0
            for (i in 0 until target.componentCount) {
                val m = target.getComponent(i)
                if (!m.isVisible) continue
                val d = if (preferred) m.preferredSize else m.minimumSize
                if (rowWidth + d.width > maxWidth && rowWidth > 0) {
                    dim.width = maxOf(dim.width, rowWidth)
                    dim.height += rowHeight + vgap
                    rowWidth = 0
                    rowHeight = 0
                }
                if (rowWidth != 0) rowWidth += hgap
                rowWidth += d.width
                rowHeight = maxOf(rowHeight, d.height)
            }
            dim.width = maxOf(dim.width, rowWidth) + insets.left + insets.right + hgap * 2
            dim.height += rowHeight + insets.top + insets.bottom + vgap * 2
            return dim
        }
    }
}

/**
 * 扁平矢量图标按钮：无默认边框、柔和悬停高光底，支持右上角状态圆点或高分离度数字微标。
 */
class FlatIconButton(
    icon: Icon,
    tooltip: String,
    private val boxSize: Int = 26,
    private val outlined: Boolean = false
) : JButton(icon) {

    var statusDotColor: Color? = null
        set(value) {
            field = value
            repaint()
        }

    var badgeCount: Int = 0
        set(value) {
            field = value
            repaint()
        }

    private var hovered = false

    init {
        toolTipText = tooltip
        isOpaque = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        margin = JBUI.emptyInsets()
        val dim = Dimension(JBUI.scale(boxSize), JBUI.scale(boxSize))
        preferredSize = dim
        minimumSize = dim
        maximumSize = dim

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
            val arc = JBUI.scale(7).toFloat()
            val w = width - 1f
            val h = height - 1f
            if (outlined) {
                g2.color = if (hovered) UiPalette.popupHoverBg else UiPalette.surfaceBg
                g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, w - 0.5f, h - 0.5f, arc, arc))
                g2.color = UiPalette.borderColor
                g2.stroke = BasicStroke(1f)
                g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, w - 0.5f, h - 0.5f, arc, arc))
            } else if (hovered && isEnabled) {
                g2.color = UiPalette.hoverOverlay()
                g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, w - 0.5f, h - 0.5f, arc, arc))
            }
        } finally {
            g2.dispose()
        }

        super.paintComponent(g)

        val dot = statusDotColor
        if (dot != null) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val d = JBUI.scale(7)
                val x = width - d - JBUI.scale(2)
                val y = JBUI.scale(2)
                g2.color = UiPalette.cardBg
                g2.fillOval(x - 1, y - 1, d + 2, d + 2)
                g2.color = dot
                g2.fillOval(x, y, d, d)
            } finally {
                g2.dispose()
            }
        }

        if (badgeCount > 0) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val label = if (badgeCount > 99) "99+" else badgeCount.toString()
                g2.font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(8.5f).toFloat())
                val fm = g2.fontMetrics
                val bh = JBUI.scale(12)
                val bw = (fm.stringWidth(label) + JBUI.scale(6)).coerceAtLeast(bh)
                val bx = (width - bw).coerceAtLeast(0)
                val by = 0
                val ring = JBUI.scale(1)
                g2.color = UiPalette.cardBg
                g2.fillRoundRect(bx - ring, by, bw + ring * 2, bh + ring, bh + ring, bh + ring)
                g2.color = UiPalette.primaryBlue
                g2.fillRoundRect(bx, by, bw, bh, bh, bh)
                g2.color = Color.WHITE
                val tx = bx + (bw - fm.stringWidth(label)) / 2
                val ty = by + (bh + fm.ascent - fm.descent) / 2
                g2.drawString(label, tx, ty)
            } finally {
                g2.dispose()
            }
        }
    }
}

/**
 * 扁平开关图标按钮（用于「自动换行」等双态工具）：
 * 选中时渲染半透明主题蓝柔光底 + 1px 主题蓝描边 + 高反差前景图标线稿，避免蓝底丢图案。
 */
class FlatToggleIconButton(
    icon: Icon,
    tooltip: String,
    initialSelected: Boolean = false,
    private val boxSize: Int = 24
) : JToggleButton(icon, initialSelected) {

    private var hovered = false

    init {
        toolTipText = tooltip
        isOpaque = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        margin = JBUI.emptyInsets()
        val dim = Dimension(JBUI.scale(boxSize), JBUI.scale(boxSize))
        preferredSize = dim
        minimumSize = dim
        maximumSize = dim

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

    override fun getForeground(): Color? {
        return if (isSelected || hovered) JBColor.foreground() else UiPalette.mutedFg
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6).toFloat()
            val w = width - 1f
            val h = height - 1f
            if (isSelected) {
                g2.color = UiPalette.primarySoftBg
                g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, w - 0.5f, h - 0.5f, arc, arc))
                g2.color = UiPalette.primaryBlue
                g2.stroke = BasicStroke(1.2f)
                g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, w - 0.5f, h - 0.5f, arc, arc))
            } else if (hovered) {
                g2.color = UiPalette.hoverOverlay()
                g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, w - 0.5f, h - 0.5f, arc, arc))
            }
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/**
 * 全界面唯一高饱和实心主操作按钮（▶ 发送）：
 * 极窄面板下支持收起「发送」二字仅保留纯白纸飞机图标。
 */
class PrimarySendButton : JButton("发送", ApiFoxIcons.sendPlane(14)) {

    private var hovered = false
    private var compactOnly = false
    private var sendingMode = false

    init {
        toolTipText = "发送请求 (Enter / Ctrl+Enter)"
        isOpaque = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        iconTextGap = JBUI.scale(6)
        font = font.deriveFont(Font.BOLD)
        margin = JBUI.insets(0, 12, 0, 12)
        updateSizing()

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

    override fun getForeground(): Color = Color.WHITE

    fun setSendingState(sending: Boolean) {
        if (sendingMode == sending) return
        sendingMode = sending
        text = if (compactOnly) "" else if (sending) "取消" else "发送"
        toolTipText = if (sending) "点击取消当前请求" else "发送请求 (Enter / Ctrl+Enter)"
        updateSizing()
        revalidate()
        repaint()
    }

    fun setCompactIconOnly(compact: Boolean) {
        if (compactOnly == compact) return
        compactOnly = compact
        text = if (compact) "" else if (sendingMode) "取消" else "发送"
        iconTextGap = if (compact) 0 else JBUI.scale(6)
        margin = if (compact) JBUI.insets(0, 8, 0, 8) else JBUI.insets(0, 12, 0, 12)
        updateSizing()
        revalidate()
        repaint()
    }

    private fun updateSizing() {
        val h = JBUI.scale(34)
        val w = if (compactOnly) JBUI.scale(36) else JBUI.scale(76)
        val d = Dimension(w, h)
        preferredSize = d
        minimumSize = d
        maximumSize = Dimension(JBUI.scale(96), h)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8).toFloat()
            val baseColor = if (sendingMode) UiPalette.dangerRed else UiPalette.primaryBlue
            g2.color = when {
                !isEnabled -> Color(baseColor.red, baseColor.green, baseColor.blue, 120)
                model.isPressed -> baseColor.darker()
                hovered -> Color(
                    (baseColor.red + 16).coerceAtMost(255),
                    (baseColor.green + 16).coerceAtMost(255),
                    (baseColor.blue + 16).coerceAtMost(255)
                )
                else -> baseColor
            }
            g2.fill(java.awt.geom.RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

data class PillItem<T>(
    val value: T,
    val fullLabel: String,
    val shortLabel: String = fullLabel,
    val tooltip: String = fullLabel
)

/**
 * 现代分段胶囊切换器：
 * 子段采用轻量 JComponent 自绘（脱离 JButton / DarculaButtonUI 的 72×30px 最小宽高强约束），
 * 实现与原型 1:1 一致的 26px 超紧凑圆角胶囊排布，绝不撑宽挤占工具窗口右边缘。
 */
class SegmentedPillBar<T>(
    private val items: List<PillItem<T>>,
    initialSelected: T,
    private val onSelected: (T) -> Unit
) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), JBUI.scale(2))) {

    private var selectedValue: T = initialSelected
    private var useShort = false
    private val itemChips = linkedMapOf<T, PillSegmentChip>()

    init {
        isOpaque = false
        border = JBUI.Borders.empty(1, 2)
        for (item in items) {
            val chip = PillSegmentChip(item) {
                setSelected(item.value, fireCallback = true)
            }
            itemChips[item.value] = chip
            add(chip)
        }
        refreshStyles()
    }

    fun setSelected(value: T, fireCallback: Boolean = false) {
        selectedValue = value
        refreshStyles()
        if (fireCallback) onSelected(value)
    }

    fun getSelected(): T = selectedValue

    fun setUseShortLabels(short: Boolean) {
        if (useShort == short) return
        useShort = short
        for (item in items) {
            itemChips[item.value]?.updateText(if (short) item.shortLabel else item.fullLabel)
        }
        revalidate()
        repaint()
    }

    private fun refreshStyles() {
        for (item in items) {
            itemChips[item.value]?.setActive(item.value == selectedValue)
        }
        repaint()
    }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(7).toFloat()
            g2.color = UiPalette.pillTrackBg
            g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
            g2.color = UiPalette.borderColor
            g2.stroke = BasicStroke(1f)
            g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }

    private inner class PillSegmentChip(
        item: PillItem<T>,
        private val onClick: () -> Unit
    ) : JComponent() {

        private var labelText: String = item.fullLabel
        private var active = false
        private var hovered = false

        init {
            toolTipText = item.tooltip
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val baseFont = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, 12)
            font = baseFont.deriveFont(Font.PLAIN, JBUI.scaleFontSize(11.5f).toFloat())

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    onClick()
                }
            })
        }

        fun updateText(next: String) {
            labelText = next
            revalidate()
            repaint()
        }

        fun setActive(isActive: Boolean) {
            active = isActive
            font = font.deriveFont(if (isActive) Font.BOLD else Font.PLAIN)
            revalidate()
            repaint()
        }

        override fun getPreferredSize(): Dimension {
            val activeFont = font.deriveFont(Font.BOLD)
            val fm = getFontMetrics(activeFont)
            val hPad = JBUI.scale(if (useShort) 12 else 16)
            val w = (fm?.stringWidth(labelText) ?: (labelText.length * 7)) + hPad
            return Dimension(w, JBUI.scale(22))
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val arc = JBUI.scale(5).toFloat()
                if (active) {
                    g2.color = UiPalette.primaryBlue
                    g2.fill(java.awt.geom.RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
                } else if (hovered) {
                    g2.color = UiPalette.hoverOverlay()
                    g2.fill(java.awt.geom.RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
                }

                g2.font = font
                g2.color = when {
                    active -> Color.WHITE
                    hovered -> JBColor.foreground()
                    else -> UiPalette.mutedFg
                }
                val fm = g2.fontMetrics
                val tx = (width - fm.stringWidth(labelText)) / 2
                val ty = (height + fm.ascent - fm.descent) / 2
                g2.drawString(labelText, tx, ty)
            } finally {
                g2.dispose()
            }
        }
    }
}

/**
 * 扁平下划线标签栏（UI 2.0 核心子页签控件）：
 * 彻底取代在 IDEA 2026 Islands Dark 下存在裁剪黑框故障的 JBTabbedPane(SCROLL_TAB_LAYOUT)，
 * 支持数量圆角徽标、绿色状态圆点、矢量盾牌图标、底部 2px 蓝色激活条及窄屏鼠标滚轮横滑。
 */
class UnderlineTabStrip<T>(
    specs: List<TabSpec<T>>,
    initialSelected: T,
    withBottomLine: Boolean = true,
    private val onSelected: (T) -> Unit
) : JPanel(BorderLayout()) {

    data class TabSpec<T>(
        val key: T,
        var label: String,
        var badgeCount: Int = 0,
        var dotColor: Color? = null,
        var trailingIcon: Icon? = null,
        var tooltip: String? = null
    )

    private val orderedSpecs = mutableListOf<TabSpec<T>>()
    private val tabComponents = linkedMapOf<T, TabItemComponent>()
    private var selectedKey: T = initialSelected
    private var compactGap = false

    private val stripPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 8)
    }

    private val scrollPane = JBScrollPane(stripPanel).apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        preferredSize = Dimension(JBUI.scale(120), JBUI.scale(34))
        minimumSize = Dimension(JBUI.scale(80), JBUI.scale(34))
        addMouseWheelListener { e ->
            val hBar = horizontalScrollBar
            hBar.value += e.unitsToScroll * JBUI.scale(18)
        }
    }

    init {
        isOpaque = false
        if (withBottomLine) {
            border = JBUI.Borders.customLineBottom(UiPalette.borderColor)
        }
        orderedSpecs.addAll(specs)
        for (spec in orderedSpecs) {
            val comp = TabItemComponent(spec)
            tabComponents[spec.key] = comp
            stripPanel.add(comp)
        }
        add(scrollPane, BorderLayout.CENTER)
    }

    fun getSelected(): T = selectedKey

    fun setSelected(key: T, fireCallback: Boolean = false) {
        if (!tabComponents.containsKey(key)) return
        selectedKey = key
        tabComponents.values.forEach {
            it.revalidate()
            it.repaint()
        }
        if (fireCallback) {
            onSelected(key)
        }
    }

    fun updateTab(key: T, updater: (TabSpec<T>) -> Unit) {
        val spec = orderedSpecs.firstOrNull { it.key == key } ?: return
        updater(spec)
        tabComponents[key]?.let {
            it.toolTipText = spec.tooltip ?: spec.label
            it.revalidate()
            it.repaint()
        }
        stripPanel.revalidate()
        stripPanel.repaint()
    }

    fun setCompactGap(compact: Boolean) {
        if (compactGap == compact) return
        compactGap = compact
        val fl = stripPanel.layout as FlowLayout
        fl.hgap = JBUI.scale(if (compact) 6 else 10)
        stripPanel.revalidate()
        stripPanel.repaint()
    }

    private inner class TabItemComponent(private val spec: TabSpec<T>) : JComponent() {
        private var hovered = false

        init {
            isOpaque = false
            toolTipText = spec.tooltip ?: spec.label
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val baseFont = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, 12)
            font = baseFont.deriveFont(Font.PLAIN, JBUI.scaleFontSize(12f).toFloat())

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    setSelected(spec.key, fireCallback = true)
                }
            })
        }

        override fun getPreferredSize(): Dimension {
            val h = JBUI.scale(34)
            val boldFont = font.deriveFont(Font.BOLD)
            val fm = getFontMetrics(boldFont)
            var w = JBUI.scale(6) + (fm?.stringWidth(spec.label) ?: (spec.label.length * 7)) + JBUI.scale(6)
            if (spec.badgeCount > 0) {
                val badgeText = if (spec.badgeCount > 99) "99+" else spec.badgeCount.toString()
                val badgeFm = getFontMetrics(font.deriveFont(Font.BOLD, JBUI.scaleFontSize(10f).toFloat()))
                val bw = ((badgeFm?.stringWidth(badgeText) ?: 10) + JBUI.scale(8)).coerceAtLeast(JBUI.scale(15))
                w += JBUI.scale(4) + bw
            }
            if (spec.dotColor != null) {
                w += JBUI.scale(5) + JBUI.scale(6)
            }
            if (spec.trailingIcon != null) {
                w += JBUI.scale(4) + spec.trailingIcon!!.iconWidth
            }
            return Dimension(w, h)
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val active = (spec.key == selectedKey)
                val textFont = font.deriveFont(if (active) Font.BOLD else Font.PLAIN)
                g2.font = textFont
                val fm = g2.fontMetrics
                var cursorX = JBUI.scale(5)
                val textY = (height + fm.ascent - fm.descent) / 2

                g2.color = if (active || hovered) JBColor.foreground() else UiPalette.mutedFg
                g2.drawString(spec.label, cursorX, textY)
                cursorX += fm.stringWidth(spec.label)

                if (spec.badgeCount > 0) {
                    cursorX += JBUI.scale(4)
                    val badgeText = if (spec.badgeCount > 99) "99+" else spec.badgeCount.toString()
                    val bFont = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(10f).toFloat())
                    g2.font = bFont
                    val bfm = g2.fontMetrics
                    val bh = JBUI.scale(15)
                    val bw = (bfm.stringWidth(badgeText) + JBUI.scale(8)).coerceAtLeast(bh)
                    val by = (height - bh) / 2
                    g2.color = UiPalette.badgeBg
                    g2.fillRoundRect(cursorX, by, bw, bh, bh, bh)
                    g2.color = if (active) JBColor.foreground() else UiPalette.mutedFg
                    val btx = cursorX + (bw - bfm.stringWidth(badgeText)) / 2
                    val bty = by + (bh + bfm.ascent - bfm.descent) / 2
                    g2.drawString(badgeText, btx, bty)
                    cursorX += bw
                }

                val dot = spec.dotColor
                if (dot != null) {
                    cursorX += JBUI.scale(5)
                    val d = JBUI.scale(6)
                    val dy = (height - d) / 2
                    g2.color = dot
                    g2.fillOval(cursorX, dy, d, d)
                    cursorX += d
                }

                val icon = spec.trailingIcon
                if (icon != null) {
                    cursorX += JBUI.scale(4)
                    val iy = (height - icon.iconHeight) / 2
                    icon.paintIcon(this, g2, cursorX, iy)
                }

                if (active) {
                    g2.color = UiPalette.primaryBlue
                    val barH = JBUI.scale(2)
                    g2.fillRect(0, height - barH, width, barH)
                }
            } finally {
                g2.dispose()
            }
        }
    }
}

/**
 * 一体式双段环境胶囊（顶栏左区）：
 * 左半段采用纯实色 GridBagLayout JBPopup 彻底消除穿透重影与叠压；
 * 宽度由子组件真实首选尺寸决定，不再因硬编码偏移导致“本地开发 (直连)”被提前截断。
 */
class SegmentedEnvPill(
    private val onSelectEnv: (EnvProfile) -> Unit,
    private val onManageEnvVars: () -> Unit
) : JPanel(BorderLayout()) {

    private var profiles: List<EnvProfile> = emptyList()
    private var activeEnv: EnvProfile? = null
    private var currentTier: WidthTier = WidthTier.WIDE
    private var leftHovered = false
    private var rightHovered = false

    private val envDotLabel = object : JComponent() {
        init {
            val d = JBUI.scale(10)
            preferredSize = Dimension(d, d)
            minimumSize = Dimension(d, d)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val isLocal = activeEnv?.id == "local"
                g2.color = if (isLocal) UiPalette.successGreen else UiPalette.primaryBlue
                val d = JBUI.scale(7)
                g2.fillOval((width - d) / 2, (height - d) / 2, d, d)
            } finally {
                g2.dispose()
            }
        }
    }

    private val envNameLabel = JBLabel("本地开发 (直连)").apply {
        font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(11.5f).toFloat())
    }

    private val envArrowLabel = JBLabel(ApiFoxIcons.chevronDown(11) { UiPalette.mutedFg })

    private val varCountLabel = object : JBLabel("0") {
        init {
            isOpaque = false
            border = JBUI.Borders.empty(1, 5)
            font = Font(Font.MONOSPACED, Font.BOLD, JBUI.scaleFontSize(10f))
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = UiPalette.badgeBg
                g2.fillRoundRect(0, 0, width, height, JBUI.scale(6), JBUI.scale(6))
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    private val leftPart = JPanel(BorderLayout(JBUI.scale(5), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 8, 0, 7)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        add(envDotLabel, BorderLayout.WEST)
        add(envNameLabel, BorderLayout.CENTER)
        add(envArrowLabel, BorderLayout.EAST)
    }

    private val rightPart = JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(4), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(5, 7, 5, 7)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = "管理当前环境变量"
        add(JBLabel(ApiFoxIcons.envBraceChip(14) { if (rightHovered) UiPalette.primaryBlue else UiPalette.mutedFg }))
        add(varCountLabel)
    }

    private val divider = JPanel().apply {
        background = UiPalette.borderColor
        preferredSize = Dimension(1, JBUI.scale(16))
    }

    private val rightContainer = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(JPanel(GridBagLayout()).apply {
            isOpaque = false
            add(divider)
        }, BorderLayout.WEST)
        add(rightPart, BorderLayout.CENTER)
    }

    init {
        isOpaque = false
        val h = JBUI.scale(28)
        minimumSize = Dimension(JBUI.scale(116), h)

        add(leftPart, BorderLayout.CENTER)
        add(rightContainer, BorderLayout.EAST)

        leftPart.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                leftHovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                leftHovered = false
                repaint()
            }

            override fun mouseClicked(e: MouseEvent) {
                showEnvPopup()
            }
        })

        rightPart.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                rightHovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                rightHovered = false
                repaint()
            }

            override fun mouseClicked(e: MouseEvent) {
                onManageEnvVars()
            }
        })
    }

    fun updateData(allProfiles: List<EnvProfile>, current: EnvProfile) {
        profiles = allProfiles
        activeEnv = current
        applyDisplayEnvName()
        leftPart.toolTipText = "切换运行环境：${current.name} (${current.variables["baseUrl"].orEmpty()})"
        val count = current.variables.size
        varCountLabel.text = count.toString()
        rightPart.toolTipText = "管理当前环境变量 ($count 项)"
        revalidate()
        repaint()
    }

    fun setTier(tier: WidthTier) {
        if (currentTier == tier) return
        currentTier = tier
        applyDisplayEnvName()
        revalidate()
        repaint()
    }

    private fun applyDisplayEnvName() {
        val rawName = activeEnv?.name ?: "本地开发 (直连)"
        val maxChars = when (currentTier) {
            WidthTier.WIDE -> 18
            WidthTier.COMPACT -> 10
            WidthTier.NARROW -> 6
        }
        envNameLabel.text = if (rawName.length > maxChars) {
            rawName.take(maxChars - 1) + "…"
        } else {
            rawName
        }
    }

    override fun getPreferredSize(): Dimension {
        val leftW = leftPart.preferredSize.width
        val rightW = rightContainer.preferredSize.width
        return Dimension(leftW + rightW + JBUI.scale(2), JBUI.scale(28))
    }

    private fun showEnvPopup() {
        if (profiles.isEmpty()) return
        lateinit var popup: JBPopup

        val listPanel = JPanel(GridBagLayout()).apply {
            isOpaque = true
            background = UiPalette.popupBg
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(UiPalette.popupBorder, 1),
                JBUI.Borders.empty(6)
            )
        }

        val gbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.WEST
        }

        val header = JBLabel("选择运行环境").apply {
            foreground = UiPalette.mutedFg
            font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(10.5f).toFloat())
            border = JBUI.Borders.empty(2, 8, 6, 8)
        }
        listPanel.add(header, gbc)

        for (prof in profiles) {
            gbc.gridy++
            val isCurrent = prof.id == activeEnv?.id
            val idleBg = if (isCurrent) UiPalette.popupActiveBg else UiPalette.popupBg
            val row = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = true
                background = idleBg
                border = JBUI.Borders.empty(7, 8)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }

            val dot = object : JComponent() {
                init {
                    preferredSize = Dimension(JBUI.scale(10), JBUI.scale(14))
                    minimumSize = Dimension(JBUI.scale(10), JBUI.scale(14))
                }

                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        g2.color = if (prof.id == "local") UiPalette.successGreen else UiPalette.primaryBlue
                        val d = JBUI.scale(7)
                        g2.fillOval(1, JBUI.scale(3), d, d)
                    } finally {
                        g2.dispose()
                    }
                }
            }

            val textStack = JPanel(GridLayout(2, 1, 0, JBUI.scale(2))).apply {
                isOpaque = false
            }
            val titleLbl = JBLabel(prof.name).apply {
                foreground = JBColor.foreground()
                font = font.deriveFont(if (isCurrent) Font.BOLD else Font.PLAIN, JBUI.scaleFontSize(12f).toFloat())
            }
            val subText = prof.variables["baseUrl"]?.trim().orEmpty().ifBlank { "未配置 baseUrl" }
            val subLbl = JBLabel(subText).apply {
                foreground = UiPalette.mutedFg
                font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(10.5f))
            }
            textStack.add(titleLbl)
            textStack.add(subLbl)

            row.add(dot, BorderLayout.WEST)
            row.add(textStack, BorderLayout.CENTER)
            if (isCurrent) {
                row.add(JBLabel(ApiFoxIcons.checkMark(13) { UiPalette.primaryBlue }), BorderLayout.EAST)
            }

            row.addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    row.background = UiPalette.popupHoverBg
                    row.repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    row.background = idleBg
                    row.repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    popup.cancel()
                    onSelectEnv(prof)
                }
            })
            gbc.insets = JBUI.insets(1, 0)
            listPanel.add(row, gbc)
        }

        gbc.gridy++
        gbc.insets = JBUI.insets(4, 0, 4, 0)
        listPanel.add(JSeparator(), gbc)

        gbc.gridy++
        gbc.insets = JBUI.emptyInsets()
        val manageRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(5))).apply {
            isOpaque = true
            background = UiPalette.popupBg
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(JBLabel(ApiFoxIcons.envBraceChip(13) { UiPalette.primaryBlue }))
            add(JBLabel("管理当前环境变量...").apply {
                foreground = UiPalette.primaryBlue
                font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(11.5f).toFloat())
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
                    onManageEnvVars()
                }
            })
        }
        listPanel.add(manageRow, gbc)

        val prefSize = listPanel.preferredSize
        val safeW = prefSize.width.coerceIn(JBUI.scale(236), JBUI.scale(300))
        listPanel.preferredSize = Dimension(safeW, prefSize.height)

        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(listPanel, null)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        popup.show(RelativePoint(this, Point(0, height + JBUI.scale(4))))
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8).toFloat()
            g2.color = UiPalette.surfaceBg
            g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))

            val divX = (width - rightContainer.width - 1).toFloat().coerceAtLeast(0f)
            if (leftHovered) {
                g2.clip = java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, divX, height - 1f, arc, arc)
                g2.color = UiPalette.hoverOverlay()
                g2.fillRect(0, 0, width, height)
                g2.clip = null
            } else if (rightHovered) {
                g2.clip = java.awt.geom.RoundRectangle2D.Float(divX, 0.5f, width - divX - 1f, height - 1f, arc, arc)
                g2.color = UiPalette.hoverOverlay()
                g2.fillRect(0, 0, width, height)
                g2.clip = null
            }

            g2.color = UiPalette.borderColor
            g2.stroke = BasicStroke(1f)
            g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/**
 * 第二层 IDEA 原生风格连接式多接口标签页栏：
 * 1. 左/右严格对齐上下层 JBUI.scale(10) 垂直基准线；
 * 2. 独立上圆角实体边框卡片 + 3px 槽隙 + 激活态顶部 2.5px 蓝冠与下方 cardBg 无缝连通；
 * 3. 单行横向滚轮滑动 + 左右渐隐提示 + 右侧紧邻/停靠「+ 新建」与「▾ +N 全部页签」管理菜单 + 中键关闭 & 右键菜单。
 */
class ModernEndpointTabBar(
    private val onSelectTab: (String) -> Unit,
    private val onCloseTab: (String) -> Unit,
    private val onNewTab: () -> Unit,
    private val onCloseOthers: (String) -> Unit = {},
    private val onCloseLeft: (String) -> Unit = {},
    private val onCloseRight: (String) -> Unit = {},
    private val onCloseAll: () -> Unit = {},
    private val onNavigateToSource: (String) -> Unit = {}
) : JPanel(null) {

    data class TabEntry(
        val endpointId: String,
        val method: HttpMethodType,
        val title: String,
        val disambiguator: String = "",
        val fullUrl: String = ""
    )

    private val entries = mutableListOf<TabEntry>()
    private var selectedId: String? = null
    private var widthTier: WidthTier = WidthTier.WIDE
    private val cardList = mutableListOf<TabCard>()

    private val tabsStrip = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isOpaque = false
        border = JBUI.Borders.empty()
    }

    private val newTabBtn = FlatIconButton(ApiFoxIcons.plus(13), "新建空白请求", boxSize = 22).apply {
        addActionListener { onNewTab() }
    }

    private val overflowBtn = OverflowTabsButton()

    private val dockPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isOpaque = false
        border = JBUI.Borders.empty(0, 2, 0, 0)
        add(newTabBtn)
        add(Box.createHorizontalStrut(JBUI.scale(2)))
        add(overflowBtn)
    }

    private val scrollPane = JBScrollPane(tabsStrip).apply {
        border = JBUI.Borders.empty()
        viewportBorder = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        addMouseWheelListener { e ->
            val hBar = horizontalScrollBar
            hBar.value += e.unitsToScroll * JBUI.scale(20)
            repaint()
        }
        horizontalScrollBar.addAdjustmentListener {
            overflowBtn.refreshBadge()
            repaint()
        }
    }

    init {
        isOpaque = true
        background = UiPalette.tabTrackBg
        preferredSize = Dimension(JBUI.scale(200), JBUI.scale(36))
        minimumSize = Dimension(JBUI.scale(140), JBUI.scale(36))
        add(scrollPane)
        add(dockPanel)
        rebuildTabs()
    }

    override fun doLayout() {
        val h = height.takeIf { it > 0 } ?: JBUI.scale(36)
        val leftPad = JBUI.scale(10)
        val rightPad = JBUI.scale(10)
        val gapAfterTabs = JBUI.scale(4)
        val dockSize = dockPanel.preferredSize
        val dockW = dockSize.width
        val maxScrollW = (width - leftPad - rightPad - gapAfterTabs - dockW).coerceAtLeast(JBUI.scale(60))
        val stripPrefW = tabsStrip.preferredSize.width.coerceAtLeast(JBUI.scale(40))
        val actualScrollW = minOf(stripPrefW, maxScrollW)

        scrollPane.setBounds(leftPad, 0, actualScrollW, h)
        scrollPane.doLayout()
        tabsStrip.doLayout()

        val dockY = (JBUI.scale(4) + (h - JBUI.scale(4) - dockSize.height) / 2).coerceAtLeast(0)
        val dockX = (leftPad + actualScrollW + gapAfterTabs).coerceAtMost((width - rightPad - dockW).coerceAtLeast(leftPad))
        dockPanel.setBounds(dockX, dockY, dockW, dockSize.height)

        overflowBtn.refreshBadge()
    }

    fun setTabs(list: List<TabEntry>, activeId: String?) {
        entries.clear()
        entries.addAll(list)
        selectedId = activeId
        rebuildTabs()
        scrollActiveTabIntoView()
    }

    fun setActiveId(activeId: String?) {
        selectedId = activeId
        rebuildTabs()
        scrollActiveTabIntoView()
    }

    fun setTier(tier: WidthTier) {
        if (widthTier == tier) return
        widthTier = tier
        rebuildTabs()
        scrollActiveTabIntoView()
    }

    private fun scrollActiveTabIntoView() {
        val id = selectedId ?: return
        val card = cardList.firstOrNull { it.entry.endpointId == id } ?: return
        SwingUtilities.invokeLater {
            if (scrollPane.width > 0) {
                tabsStrip.scrollRectToVisible(card.bounds)
                overflowBtn.refreshBadge()
                repaint()
            }
        }
    }

    private fun rebuildTabs() {
        tabsStrip.removeAll()
        cardList.clear()
        val maxTitleChars = when (widthTier) {
            WidthTier.WIDE -> 24
            WidthTier.COMPACT -> 16
            WidthTier.NARROW -> 11
        }
        val cleanTitles = entries.map { sanitizeDisplayTitle(it.title, maxTitleChars) }
        val dupCounts = cleanTitles.groupingBy { it }.eachCount()

        for (i in entries.indices) {
            if (i > 0) {
                tabsStrip.add(Box.createHorizontalStrut(JBUI.scale(3)))
            }
            val entry = entries[i]
            val shortTitle = cleanTitles[i]
            val showDisambig = (dupCounts[shortTitle] ?: 0) > 1 && entry.disambiguator.isNotBlank()
            val card = TabCard(
                entry = entry,
                shortTitle = shortTitle,
                extraSuffix = if (showDisambig) entry.disambiguator else "",
                active = (entry.endpointId == selectedId)
            )
            cardList.add(card)
            tabsStrip.add(card)
        }
        revalidate()
        repaint()
    }

    internal fun cleanTabTitleForTest(raw: String, maxLen: Int = 24): String = sanitizeDisplayTitle(raw, maxLen)

    internal fun getHiddenTabCountForTest(): Int = computeHiddenTabCount()

    internal fun getFirstTabLeftXForTest(): Int {
        val first = cardList.firstOrNull() ?: return scrollPane.x
        return scrollPane.x + first.x
    }

    private fun computeHiddenTabCount(): Int {
        if (cardList.isEmpty() || scrollPane.viewport.width <= 0) return 0
        val viewRect = scrollPane.viewport.viewRect
        var hidden = 0
        for (card in cardList) {
            val b = card.bounds
            if (b.width <= 0) continue
            val visibleW = (minOf(b.x + b.width, viewRect.x + viewRect.width) - maxOf(b.x, viewRect.x)).coerceAtLeast(0)
            if (visibleW < b.width * 0.5) {
                hidden++
            }
        }
        return hidden
    }

    private fun sanitizeDisplayTitle(raw: String, maxLen: Int): String {
        val withoutClass = raw.trim().replace(Regex("""\s*\[[^]]+]$"""), "")
        val trimmed = withoutClass
            .removePrefix("GET ")
            .removePrefix("POST ")
            .removePrefix("PUT ")
            .removePrefix("DELETE ")
            .removePrefix("PATCH ")
            .removePrefix("HEAD ")
            .removePrefix("OPTIONS ")
            .trim()
        val tail = if (trimmed.contains('/')) {
            trimmed.substringAfterLast('/').ifBlank { trimmed }
        } else trimmed
        return if (tail.length > maxLen) tail.take(maxLen - 1) + "…" else tail
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = UiPalette.tabTrackBg
            g2.fillRect(0, 0, width, height)
            // 轨道底部分割线，激活标签卡片会在其上覆盖一层 cardBg 达成无缝物理连接
            g2.color = UiPalette.borderColor
            g2.fillRect(0, height - 1, width, 1)
        } finally {
            g2.dispose()
        }
    }

    override fun paint(g: Graphics) {
        super.paint(g)
        val vpW = scrollPane.viewport.width
        val viewW = tabsStrip.width
        if (vpW <= 0 || viewW <= vpW + 2) return

        val hBar = scrollPane.horizontalScrollBar
        val scrollX = hBar.value
        val maxScroll = (viewW - vpW).coerceAtLeast(0)
        val fadeW = JBUI.scale(14)
        val g2 = g.create() as Graphics2D
        try {
            val bgColor = UiPalette.tabTrackBg
            val transparent = Color(bgColor.red, bgColor.green, bgColor.blue, 0)
            val topY = JBUI.scale(4)
            val fadeH = (height - topY - 1).coerceAtLeast(1)
            if (scrollX > 3) {
                val x0 = scrollPane.x
                g2.paint = GradientPaint(x0.toFloat(), 0f, bgColor, (x0 + fadeW).toFloat(), 0f, transparent)
                g2.fillRect(x0, topY, fadeW, fadeH)
            }
            if (scrollX < maxScroll - 3) {
                val x1 = scrollPane.x + vpW
                g2.paint = GradientPaint((x1 - fadeW).toFloat(), 0f, transparent, x1.toFloat(), 0f, bgColor)
                g2.fillRect(x1 - fadeW, topY, fadeW, fadeH)
            }
        } finally {
            g2.dispose()
        }
    }

    private fun showAllTabsPopup() {
        if (entries.isEmpty()) return
        lateinit var popup: JBPopup

        val outer = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = UiPalette.popupBg
            border = BorderFactory.createLineBorder(UiPalette.popupBorder, 1)
        }

        val header = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = UiPalette.popupBg
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(UiPalette.borderColor),
                JBUI.Borders.empty(6, 10)
            )
            add(JBLabel("已打开的接口标签页 (${entries.size})").apply {
                foreground = UiPalette.mutedFg
                font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(11f).toFloat())
            }, BorderLayout.WEST)
            add(JBLabel("点击跳转").apply {
                foreground = UiPalette.mutedFg
                font = font.deriveFont(JBUI.scaleFontSize(10.5f).toFloat())
            }, BorderLayout.EAST)
        }

        val listPanel = JPanel(GridBagLayout()).apply {
            isOpaque = true
            background = UiPalette.popupBg
            border = JBUI.Borders.empty(4)
        }
        val gbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(1, 0)
        }

        val cleanTitles = entries.map { sanitizeDisplayTitle(it.title, 28) }
        for (i in entries.indices) {
            val entry = entries[i]
            val isCurrent = (entry.endpointId == selectedId)
            val idleBg = if (isCurrent) UiPalette.popupActiveBg else UiPalette.popupBg
            val row = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = true
                background = idleBg
                border = JBUI.Borders.empty(5, 8)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }

            val leftMeta = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.X_AXIS)
                isOpaque = false
                add(JBLabel("${i + 1}.").apply {
                    foreground = UiPalette.mutedFg
                    font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(10.5f))
                    preferredSize = Dimension(JBUI.scale(22), JBUI.scale(16))
                })
                add(JBLabel(entry.method.displayName).apply {
                    foreground = UiPalette.methodColor(entry.method)
                    font = Font(Font.MONOSPACED, Font.BOLD, JBUI.scaleFontSize(10.5f))
                    preferredSize = Dimension(JBUI.scale(48), JBUI.scale(16))
                })
            }

            val textStack = JPanel(GridLayout(if (entry.disambiguator.isNotBlank()) 2 else 1, 1)).apply {
                isOpaque = false
                add(JBLabel(cleanTitles[i]).apply {
                    foreground = JBColor.foreground()
                    font = font.deriveFont(if (isCurrent) Font.BOLD else Font.PLAIN, JBUI.scaleFontSize(11.5f).toFloat())
                })
                if (entry.disambiguator.isNotBlank()) {
                    add(JBLabel(entry.disambiguator).apply {
                        foreground = UiPalette.mutedFg
                        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(10f))
                    })
                }
            }

            val rowCloseBtn = FlatIconButton(ApiFoxIcons.close(10), "关闭标签", boxSize = 18).apply {
                addActionListener {
                    popup.cancel()
                    onCloseTab(entry.endpointId)
                }
            }

            val rightSlot = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                if (isCurrent) {
                    add(JBLabel(ApiFoxIcons.checkMark(11) { UiPalette.primaryBlue }))
                }
                add(rowCloseBtn)
            }

            row.add(leftMeta, BorderLayout.WEST)
            row.add(textStack, BorderLayout.CENTER)
            row.add(rightSlot, BorderLayout.EAST)

            row.addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    row.background = UiPalette.popupHoverBg
                    row.repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    row.background = idleBg
                    row.repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    popup.cancel()
                    onSelectTab(entry.endpointId)
                }
            })
            listPanel.add(row, gbc)
            gbc.gridy++
        }

        val listScroll = JBScrollPane(listPanel).apply {
            border = JBUI.Borders.empty()
            verticalScrollBar.unitIncrement = 16
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = Dimension(
                JBUI.scale(292),
                minOf(listPanel.preferredSize.height + JBUI.scale(4), JBUI.scale(260))
            )
        }

        val targetId = selectedId ?: entries.first().endpointId
        val footer = JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(8), JBUI.scale(5))).apply {
            isOpaque = true
            background = UiPalette.popupBg
            border = JBUI.Borders.customLineTop(UiPalette.borderColor)

            fun actionChip(label: String, fgColor: Color, onAct: () -> Unit): JBLabel {
                return JBLabel(label).apply {
                    foreground = fgColor
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    font = font.deriveFont(JBUI.scaleFontSize(11f).toFloat())
                    border = JBUI.Borders.empty(2, 6)
                    addMouseListener(object : MouseAdapter() {
                        override fun mouseClicked(e: MouseEvent) {
                            popup.cancel()
                            onAct()
                        }
                    })
                }
            }

            add(actionChip("关闭其他", UiPalette.mutedFg) { onCloseOthers(targetId) })
            add(actionChip("关闭右侧", UiPalette.mutedFg) { onCloseRight(targetId) })
            add(actionChip("全部关闭", UiPalette.dangerRed) { onCloseAll() })
        }

        outer.add(header, BorderLayout.NORTH)
        outer.add(listScroll, BorderLayout.CENTER)
        outer.add(footer, BorderLayout.SOUTH)

        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(outer, null)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        val xOff = (overflowBtn.width - outer.preferredSize.width).coerceAtMost(0)
        popup.show(RelativePoint(overflowBtn, Point(xOff, overflowBtn.height + JBUI.scale(4))))
    }

    private fun showTabContextMenu(tabId: String, invoker: Component, point: Point) {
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

        fun addItem(label: String, fgColor: Color = JBColor.foreground(), action: () -> Unit) {
            val row = JPanel(BorderLayout()).apply {
                isOpaque = true
                background = UiPalette.popupBg
                border = JBUI.Borders.empty(5, 10)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                add(JBLabel(label).apply {
                    foreground = fgColor
                    font = font.deriveFont(JBUI.scaleFontSize(11.5f).toFloat())
                }, BorderLayout.WEST)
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

        addItem("跳转到源码位置", UiPalette.primaryBlue) { onNavigateToSource(tabId) }
        gbc.insets = JBUI.insets(3, 0)
        panel.add(JSeparator(), gbc)
        gbc.gridy++
        gbc.insets = JBUI.insets(1, 0)
        addItem("关闭当前标签页") { onCloseTab(tabId) }
        addItem("关闭其他标签页") { onCloseOthers(tabId) }
        addItem("关闭左侧所有") { onCloseLeft(tabId) }
        addItem("关闭右侧所有") { onCloseRight(tabId) }
        gbc.insets = JBUI.insets(3, 0)
        panel.add(JSeparator(), gbc)
        gbc.gridy++
        gbc.insets = JBUI.insets(1, 0)
        addItem("+ 新建空白请求", UiPalette.primaryBlue) { onNewTab() }

        panel.preferredSize = Dimension(JBUI.scale(164), panel.preferredSize.height)
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, null)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        popup.show(RelativePoint(invoker, point))
    }

    private inner class OverflowTabsButton : JComponent() {
        private var hovered = false
        private var hiddenCount = 0

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = "查看全部已打开的接口标签页 (IDEA 溢出列表)"
            val baseFont = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, 12)
            font = baseFont.deriveFont(Font.BOLD, JBUI.scaleFontSize(10f).toFloat())

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    showAllTabsPopup()
                }
            })
        }

        fun refreshBadge() {
            val next = computeHiddenTabCount()
            if (hiddenCount != next) {
                hiddenCount = next
                revalidate()
                repaint()
            }
        }

        override fun getPreferredSize(): Dimension {
            val h = JBUI.scale(22)
            if (hiddenCount <= 0) return Dimension(JBUI.scale(20), h)
            val txt = "+$hiddenCount"
            val fm = getFontMetrics(font)
            val badgeW = ((fm?.stringWidth(txt) ?: (txt.length * 6)) + JBUI.scale(8)).coerceAtLeast(JBUI.scale(18))
            return Dimension(JBUI.scale(20) + badgeW + JBUI.scale(2), h)
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                if (hovered) {
                    val arc = JBUI.scale(5).toFloat()
                    g2.color = UiPalette.hoverOverlay()
                    g2.fill(java.awt.geom.RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
                }
                val arrow = ApiFoxIcons.chevronDown(11) { if (hovered) JBColor.foreground() else UiPalette.mutedFg }
                val ay = (height - arrow.iconHeight) / 2
                arrow.paintIcon(this, g2, JBUI.scale(4), ay)

                if (hiddenCount > 0) {
                    val txt = "+$hiddenCount"
                    g2.font = font
                    val fm = g2.fontMetrics
                    val bh = JBUI.scale(15)
                    val bw = (fm.stringWidth(txt) + JBUI.scale(8)).coerceAtLeast(JBUI.scale(18))
                    val bx = JBUI.scale(4) + arrow.iconWidth + JBUI.scale(3)
                    val by = (height - bh) / 2
                    g2.color = UiPalette.primaryBlue
                    g2.fillRoundRect(bx, by, bw, bh, bh, bh)
                    g2.color = Color.WHITE
                    val tx = bx + (bw - fm.stringWidth(txt)) / 2
                    val ty = by + (bh + fm.ascent - fm.descent) / 2
                    g2.drawString(txt, tx, ty)
                }
            } finally {
                g2.dispose()
            }
        }
    }

    private inner class TabCard(
        val entry: TabEntry,
        private val shortTitle: String,
        private val extraSuffix: String,
        private val active: Boolean
    ) : JComponent() {

        private var hovered = false
        private var closeHovered = false

        private val topTrackGap = JBUI.scale(4)
        private val leftPad = JBUI.scale(9)
        private val rightPad = JBUI.scale(6)
        private val gap = JBUI.scale(5)
        private val closeSize = JBUI.scale(16)

        private val methodFont = Font(Font.MONOSPACED, Font.BOLD, JBUI.scaleFontSize(10.5f))
        private val titleFont: Font
        private val suffixFont: Font

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val tipUrl = entry.fullUrl.ifBlank { entry.title }
            val tipService = entry.disambiguator.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            toolTipText = "${entry.method.name} · $tipUrl$tipService"

            val base = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, 12)
            titleFont = base.deriveFont(if (active) Font.BOLD else Font.PLAIN, JBUI.scaleFontSize(11.5f).toFloat())
            suffixFont = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(10f))

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    closeHovered = isInCloseArea(e.point)
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    closeHovered = false
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isMiddleMouseButton(e)) {
                        e.consume()
                        onCloseTab(entry.endpointId)
                    } else if (e.isPopupTrigger) {
                        showTabContextMenu(entry.endpointId, this@TabCard, e.point)
                    }
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (e.isPopupTrigger) {
                        showTabContextMenu(entry.endpointId, this@TabCard, e.point)
                    }
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    if (isInCloseArea(e.point)) {
                        onCloseTab(entry.endpointId)
                    } else if (e.clickCount >= 2) {
                        onNavigateToSource(entry.endpointId)
                    } else {
                        onSelectTab(entry.endpointId)
                    }
                }
            })

            addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val overClose = isInCloseArea(e.point)
                    if (closeHovered != overClose) {
                        closeHovered = overClose
                        repaint()
                    }
                }
            })
        }

        private fun isInCloseArea(p: Point): Boolean {
            val cx = width - rightPad - closeSize
            val cy = topTrackGap + (height - topTrackGap - closeSize) / 2
            return p.x in (cx - 2)..(cx + closeSize + 2) && p.y in (cy - 2)..(cy + closeSize + 2)
        }

        override fun getPreferredSize(): Dimension {
            val h = JBUI.scale(36)
            val mFm = getFontMetrics(methodFont)
            val tFm = getFontMetrics(titleFont)
            val sFm = getFontMetrics(suffixFont)
            var w = leftPad + (mFm?.stringWidth(entry.method.displayName) ?: 34) + gap +
                (tFm?.stringWidth(shortTitle) ?: (shortTitle.length * 7)) + gap + closeSize + rightPad
            if (extraSuffix.isNotBlank()) {
                val suffixStr = "· $extraSuffix"
                w += JBUI.scale(4) + (sFm?.stringWidth(suffixStr) ?: (suffixStr.length * 6))
            }
            return Dimension(w, h)
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

                val r = JBUI.scale(6).toFloat()
                val left = 0.5f
                val right = (width - 1).toFloat()
                val top = topTrackGap + 0.5f
                val bottom = if (active) height.toFloat() else (height - 1).toFloat()

                // 构造顶部左右圆角、底部平直的 IDEA 连接式标签轮廓
                val fillShape = java.awt.geom.Path2D.Float().apply {
                    moveTo(left, bottom)
                    lineTo(left, top + r)
                    quadTo(left, top, left + r, top)
                    lineTo(right - r, top)
                    quadTo(right, top, right, top + r)
                    lineTo(right, bottom)
                    closePath()
                }

                g2.color = when {
                    active -> UiPalette.cardBg
                    hovered -> UiPalette.tabHoverBg
                    else -> UiPalette.tabIdleBg
                }
                g2.fill(fillShape)

                // 激活标签顶部内嵌 2.5px 高亮主题蓝指示冠条
                if (active) {
                    val prevClip = g2.clip
                    g2.clip(fillShape)
                    g2.color = UiPalette.primaryBlue
                    g2.fillRect(0, topTrackGap, width, JBUI.scale(2).coerceAtLeast(2))
                    g2.clip = prevClip
                }

                // 仅绘制左、上、右实体边框；激活态底边不画线以直接与下方 cardBg 工作区无缝打通
                val strokePath = java.awt.geom.Path2D.Float().apply {
                    moveTo(left, bottom)
                    lineTo(left, top + r)
                    quadTo(left, top, left + r, top)
                    lineTo(right - r, top)
                    quadTo(right, top, right, top + r)
                    lineTo(right, bottom)
                }
                g2.color = UiPalette.borderColor
                g2.stroke = BasicStroke(1f)
                g2.draw(strokePath)

                // 文字与关闭图标垂直居中于标签卡区 (topTrackGap .. height)
                val bodyTop = topTrackGap
                val bodyH = height - bodyTop
                var cx = leftPad

                g2.font = methodFont
                val mFm = g2.fontMetrics
                val mTy = bodyTop + (bodyH + mFm.ascent - mFm.descent) / 2
                g2.color = UiPalette.methodColor(entry.method)
                g2.drawString(entry.method.displayName, cx, mTy)
                cx += mFm.stringWidth(entry.method.displayName) + gap

                g2.font = titleFont
                val tFm = g2.fontMetrics
                val tTy = bodyTop + (bodyH + tFm.ascent - tFm.descent) / 2
                g2.color = if (active || hovered) JBColor.foreground() else UiPalette.mutedFg
                g2.drawString(shortTitle, cx, tTy)
                cx += tFm.stringWidth(shortTitle)

                if (extraSuffix.isNotBlank()) {
                    cx += JBUI.scale(4)
                    val sStr = "· $extraSuffix"
                    g2.font = suffixFont
                    val sFm = g2.fontMetrics
                    val sTy = bodyTop + (bodyH + sFm.ascent - sFm.descent) / 2
                    g2.color = UiPalette.mutedFg
                    g2.drawString(sStr, cx, sTy)
                }

                // 关闭叉号
                val closeX = width - rightPad - closeSize
                val closeY = bodyTop + (bodyH - closeSize) / 2
                if (closeHovered) {
                    val arc = JBUI.scale(4).toFloat()
                    g2.color = UiPalette.hoverOverlay()
                    g2.fill(java.awt.geom.RoundRectangle2D.Float(closeX.toFloat(), closeY.toFloat(), closeSize.toFloat(), closeSize.toFloat(), arc, arc))
                }
                val iconAlpha = if (active || hovered || closeHovered) 230 else 130
                val fg = JBColor.foreground()
                val closeColor = Color(fg.red, fg.green, fg.blue, iconAlpha)
                val closeIcon = ApiFoxIcons.close(10) { closeColor }
                val ix = closeX + (closeSize - closeIcon.iconWidth) / 2
                val iy = closeY + (closeSize - closeIcon.iconHeight) / 2
                closeIcon.paintIcon(this, g2, ix, iy)
            } finally {
                g2.dispose()
            }
        }
    }
}

/**
 * 第三层一体化组合地址栏：
 * 左侧高对比彩色 HTTP 方法下拉（纯实色 JBPopup）+ 无边框 URL 输入框 + 尾槽内嵌 [源码同步 </>] & [复制 cURL >_] 图标按钮。
 */
class UnifiedAddressBar(
    private val onMethodChanged: (HttpMethodType) -> Unit,
    private val onSyncFromSource: () -> Unit,
    private val onCopyCurl: () -> Unit,
    private val onSendTriggered: () -> Unit,
    private val onNavigateToSource: () -> Unit = {}
) : JPanel(BorderLayout()) {

    var selectedMethod: HttpMethodType = HttpMethodType.POST
        private set

    val urlField = JBTextField().apply {
        border = JBUI.Borders.empty(0, 8)
        isOpaque = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f))
    }

    val locateBtn = FlatIconButton(ApiFoxIcons.locateSource(14), "定位跳转到对应 Controller / 接口源码位置（也可双击上方页签）", boxSize = 24)
    val syncBtn = FlatIconButton(ApiFoxIcons.codeSync(14), "从源码重新同步参数与路径", boxSize = 24)
    val curlBtn = FlatIconButton(ApiFoxIcons.terminalCurl(14), "复制可执行 cURL 命令（自动携带全局鉴权）", boxSize = 24)

    private var urlFocused = false
    private var methodHovered = false

    private val methodLabel = JBLabel("POST").apply {
        font = Font(Font.MONOSPACED, Font.BOLD, JBUI.scaleFontSize(11.5f))
        foreground = UiPalette.methodColor(HttpMethodType.POST)
    }

    private val methodSelector = JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(4), JBUI.scale(9))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 8, 0, 6)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = "切换 HTTP 请求方法"
        add(methodLabel)
        add(JBLabel(ApiFoxIcons.chevronDown(10) { UiPalette.mutedFg }))
    }

    init {
        isOpaque = false
        val h = JBUI.scale(34)
        preferredSize = Dimension(JBUI.scale(200), h)
        minimumSize = Dimension(JBUI.scale(130), h)

        val divider = JPanel().apply {
            background = UiPalette.borderColor
            preferredSize = Dimension(1, JBUI.scale(18))
        }
        val leftSlot = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(methodSelector, BorderLayout.CENTER)
            add(JPanel(GridBagLayout()).apply {
                isOpaque = false
                add(divider)
            }, BorderLayout.EAST)
        }

        val rightActions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), JBUI.scale(5))).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 2, 0, 5)
            add(locateBtn)
            add(syncBtn)
            add(curlBtn)
        }

        add(leftSlot, BorderLayout.WEST)
        add(urlField, BorderLayout.CENTER)
        add(rightActions, BorderLayout.EAST)

        locateBtn.addActionListener { onNavigateToSource() }
        syncBtn.addActionListener { onSyncFromSource() }
        curlBtn.addActionListener { onCopyCurl() }

        urlField.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                urlFocused = true
                repaint()
            }

            override fun focusLost(e: FocusEvent) {
                urlFocused = false
                repaint()
            }
        })
        urlField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    onSendTriggered()
                }
            }
        })

        methodSelector.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                methodHovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                methodHovered = false
                repaint()
            }

            override fun mouseClicked(e: MouseEvent) {
                showMethodPopup()
            }
        })
    }

    fun setMethod(method: HttpMethodType) {
        selectedMethod = method
        methodLabel.text = method.displayName
        methodLabel.foreground = UiPalette.methodColor(method)
        repaint()
    }

    private fun showMethodPopup() {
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

        for (m in HttpMethodType.entries) {
            val isCurrent = m == selectedMethod
            val idleBg = if (isCurrent) UiPalette.popupActiveBg else UiPalette.popupBg
            val row = JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
                isOpaque = true
                background = idleBg
                border = JBUI.Borders.empty(5, 10)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }
            row.add(JBLabel(m.displayName).apply {
                foreground = UiPalette.methodColor(m)
                font = Font(Font.MONOSPACED, Font.BOLD, JBUI.scaleFontSize(12f))
            }, BorderLayout.WEST)
            if (isCurrent) {
                row.add(JBLabel(ApiFoxIcons.checkMark(12) { UiPalette.primaryBlue }), BorderLayout.EAST)
            }
            row.addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    row.background = UiPalette.popupHoverBg
                    row.repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    row.background = idleBg
                    row.repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    popup.cancel()
                    setMethod(m)
                    onMethodChanged(m)
                }
            })
            panel.add(row, gbc)
            gbc.gridy++
        }
        panel.preferredSize = Dimension(JBUI.scale(132), panel.preferredSize.height)

        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, null)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        popup.show(RelativePoint(this, Point(0, height + JBUI.scale(4))))
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8).toFloat()
            g2.color = UiPalette.surfaceBg
            g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
            if (methodHovered) {
                val mw = methodSelector.width.toFloat()
                g2.clip = java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, mw, height - 1f, arc, arc)
                g2.color = UiPalette.hoverOverlay()
                g2.fillRect(0, 0, width, height)
                g2.clip = null
            }
            g2.color = if (urlFocused) UiPalette.primaryBlue else UiPalette.borderColor
            g2.stroke = BasicStroke(if (urlFocused) 1.4f else 1f)
            g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}
