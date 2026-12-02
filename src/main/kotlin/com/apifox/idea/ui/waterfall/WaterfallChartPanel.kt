package com.apifox.idea.ui.waterfall

import com.apifox.idea.model.RequestTimingSnapshot
import com.apifox.idea.model.WaterfallStage
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.BoxLayout
import javax.swing.JPanel

/**
 * 7 阶段高精度耗时瀑布图渲染面板：
 * 按真实时间轴起止偏移绘制彩色耗时条，重点突出 TTFB 服务端耗时，并在窄面板下自动隐藏说明列保留工具提示。
 */
class WaterfallChartPanel : JBPanel<WaterfallChartPanel>(BorderLayout()) {

    private val headerInfoLabel = JBLabel("暂无请求耗时采样（发送请求后将自动采集 7 阶段耗时）")
    private val rowsContainer = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    private val noteLabels = mutableListOf<JBLabel>()
    private var narrowMode = false

    init {
        border = JBUI.Borders.empty(8)
        headerInfoLabel.foreground = JBColor.GRAY
        headerInfoLabel.border = JBUI.Borders.emptyBottom(8)
        add(headerInfoLabel, BorderLayout.NORTH)
        add(rowsContainer, BorderLayout.CENTER)

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val shouldBeNarrow = width > 0 && width < JBUI.scale(440)
                if (shouldBeNarrow != narrowMode) {
                    narrowMode = shouldBeNarrow
                    noteLabels.forEach { it.isVisible = !narrowMode }
                    rowsContainer.revalidate()
                    rowsContainer.repaint()
                }
            }
        })
    }

    fun updateTiming(snapshot: RequestTimingSnapshot?) {
        rowsContainer.removeAll()
        noteLabels.clear()
        if (snapshot == null) {
            headerInfoLabel.text = "暂无请求耗时采样（发送请求后将自动采集 7 阶段耗时）"
            revalidate()
            repaint()
            return
        }

        val summaryParts = mutableListOf(
            "总耗时: ${String.format("%.2f", snapshot.totalMs)} ms",
            if (snapshot.connectionReused) "连接复用 (Keep-Alive)" else "新建连接"
        )
        snapshot.tlsProtocol?.let { summaryParts.add("$it (${snapshot.cipherSuite ?: ""})") }
        snapshot.remoteAddress?.let { summaryParts.add("对端: $it") }
        snapshot.failedStage?.let { summaryParts.add("异常断点: $it") }
        headerInfoLabel.text = summaryParts.joinToString("  |  ")
        headerInfoLabel.foreground = if (snapshot.failedStage != null) JBColor.RED else JBColor.foreground()

        val total = snapshot.totalMs.coerceAtLeast(0.01)
        for (stage in snapshot.stages) {
            rowsContainer.add(buildStageRow(stage, total))
        }
        revalidate()
        repaint()
    }

    private fun buildStageRow(stage: WaterfallStage, totalMs: Double): JPanel {
        val row = JPanel(GridBagLayout()).apply {
            isOpaque = stage.highlight
            if (stage.highlight) {
                background = JBColor(Color(245, 158, 11, 24), Color(245, 158, 11, 28))
            }
            border = JBUI.Borders.empty(4, 6)
            maximumSize = Dimension(Int.MAX_VALUE, 32)
        }

        val gbc = GridBagConstraints().apply {
            fill = GridBagConstraints.HORIZONTAL
            gridy = 0
            insets = JBUI.insets(0, 4)
        }

        val nameLabel = JBLabel(stage.name).apply {
            preferredSize = Dimension(200, 20)
            if (stage.highlight) font = font.deriveFont(Font.BOLD)
        }
        gbc.gridx = 0
        gbc.weightx = 0.28
        row.add(nameLabel, gbc)

        val barPanel = WaterfallBarCell(stage, totalMs)
        gbc.gridx = 1
        gbc.weightx = 0.36
        row.add(barPanel, gbc)

        val pct = (stage.durationMs / totalMs) * 100.0
        val metricLabel = JBLabel(
            String.format("%.2f ms (%.1f%%)", stage.durationMs, pct)
        ).apply {
            horizontalAlignment = JBLabel.RIGHT
            preferredSize = Dimension(125, 20)
            font = Font(Font.MONOSPACED, if (stage.highlight) Font.BOLD else Font.PLAIN, font.size)
        }
        gbc.gridx = 2
        gbc.weightx = 0.16
        row.add(metricLabel, gbc)

        val noteLabel = JBLabel(stage.note).apply {
            foreground = JBColor.GRAY
            preferredSize = Dimension(180, 20)
            toolTipText = stage.note
            isVisible = !narrowMode
        }
        noteLabels.add(noteLabel)
        row.toolTipText = "${stage.name}: ${String.format("%.2f ms (%.1f%%)", stage.durationMs, pct)} · ${stage.note}"
        gbc.gridx = 3
        gbc.weightx = 0.20
        row.add(noteLabel, gbc)

        return row
    }

    private class WaterfallBarCell(
        private val stage: WaterfallStage,
        private val totalMs: Double
    ) : JPanel() {
        init {
            preferredSize = Dimension(180, 14)
            minimumSize = Dimension(100, 14)
            isOpaque = false
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

            val w = width - 2
            val h = height - 2
            g2.color = JBColor(Color(225, 229, 235), Color(55, 58, 65))
            g2.fillRoundRect(1, 1, w, h, 4, 4)

            if (stage.durationMs > 0.0) {
                val startX = 1 + ((stage.offsetMs / totalMs) * w).toInt().coerceIn(0, w - 4)
                val barW = ((stage.durationMs / totalMs) * w).toInt().coerceAtLeast(4).coerceAtMost(w - startX + 1)
                g2.color = runCatching { Color.decode(stage.colorHex) }.getOrDefault(Color(53, 116, 240))
                g2.fillRoundRect(startX, 2, barW, (h - 2).coerceAtLeast(4), 3, 3)
            }
            g2.dispose()
        }
    }
}
