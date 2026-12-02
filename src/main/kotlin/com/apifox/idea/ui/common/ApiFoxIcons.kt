package com.apifox.idea.ui.common

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.geom.*
import javax.swing.Icon

/**
 * UI 2.0 高清矢量线性图标工厂：
 * 严格遵循 IntelliJ New UI 风格，使用 Graphics2D 抗锯齿矢量路径与 JBUI.scale 自适应缩放，
 * 支持动态颜色回调以自动响应浅色/深色主题及悬停/激活状态。
 */
object ApiFoxIcons {

    private class VectorIcon(
        private val baseSize: Int,
        private val colorProvider: (Component?) -> Color,
        private val drawer: (Graphics2D, Float) -> Unit
    ) : Icon {
        override fun getIconWidth(): Int = JBUI.scale(baseSize)
        override fun getIconHeight(): Int = JBUI.scale(baseSize)

        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                g2.translate(x, y)
                val scale = JBUI.scale(baseSize).toFloat() / 16f
                g2.color = colorProvider(c)
                drawer(g2, scale)
            } finally {
                g2.dispose()
            }
        }
    }

    private val defaultFg: (Component?) -> Color = { c ->
        c?.foreground ?: JBColor.foreground()
    }

    private fun stroke(scale: Float, width: Float = 1.45f): BasicStroke {
        return BasicStroke(width * scale, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    }

    /** 几何曲线花括号夹圆点 {·} — 环境变量管理按钮 */
    fun envBraceChip(size: Int = 14, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            val left = Path2D.Float().apply {
                moveTo(5.6 * s, 3.0 * s)
                curveTo(4.3 * s, 3.0 * s, 4.0 * s, 3.6 * s, 4.0 * s, 4.8 * s)
                lineTo(4.0 * s, 6.4 * s)
                curveTo(4.0 * s, 7.2 * s, 3.5 * s, 7.7 * s, 2.7 * s, 8.0 * s)
                curveTo(3.5 * s, 8.3 * s, 4.0 * s, 8.8 * s, 4.0 * s, 9.6 * s)
                lineTo(4.0 * s, 11.2 * s)
                curveTo(4.0 * s, 12.4 * s, 4.3 * s, 13.0 * s, 5.6 * s, 13.0 * s)
            }
            val right = Path2D.Float().apply {
                moveTo(10.4 * s, 3.0 * s)
                curveTo(11.7 * s, 3.0 * s, 12.0 * s, 3.6 * s, 12.0 * s, 4.8 * s)
                lineTo(12.0 * s, 6.4 * s)
                curveTo(12.0 * s, 7.2 * s, 12.5 * s, 7.7 * s, 13.3 * s, 8.0 * s)
                curveTo(12.5 * s, 8.3 * s, 12.0 * s, 8.8 * s, 12.0 * s, 9.6 * s)
                lineTo(12.0 * s, 11.2 * s)
                curveTo(12.0 * s, 12.4 * s, 11.7 * s, 13.0 * s, 10.4 * s, 13.0 * s)
            }
            g2.draw(left)
            g2.draw(right)
            g2.fill(Ellipse2D.Float(6.8f * s, 6.8f * s, 2.4f * s, 2.4f * s))
        }

    /** 盾牌对勾 — 全局 Auth */
    fun shieldCheck(size: Int = 14, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            val p = Path2D.Float().apply {
                moveTo(8.0 * s, 1.6 * s)
                lineTo(13.4 * s, 3.8 * s)
                lineTo(13.4 * s, 7.8 * s)
                curveTo(13.4 * s, 11.0 * s, 11.2 * s, 13.3 * s, 8.0 * s, 14.4 * s)
                curveTo(4.8 * s, 13.3 * s, 2.6 * s, 11.0 * s, 2.6 * s, 7.8 * s)
                lineTo(2.6 * s, 3.8 * s)
                closePath()
            }
            g2.draw(p)
            val chk = Path2D.Float().apply {
                moveTo(5.8 * s, 8.1 * s)
                lineTo(7.4 * s, 9.7 * s)
                lineTo(10.5 * s, 6.4 * s)
            }
            g2.draw(chk)
        }

    /** 放大镜 — 扫描全部接口 */
    fun search(size: Int = 15, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            g2.draw(Ellipse2D.Float(2.4f * s, 2.4f * s, 8.6f * s, 8.6f * s))
            g2.draw(Line2D.Float(10.0f * s, 10.0f * s, 13.7f * s, 13.7f * s))
        }

    /** 缺口饼干 — Cookie 会话池 */
    fun cookie(size: Int = 15, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            val arc = Arc2D.Float(2.2f * s, 2.2f * s, 11.6f * s, 11.6f * s, 15f, 285f, Arc2D.OPEN)
            g2.draw(arc)
            val bite = Path2D.Float().apply {
                moveTo(8.5 * s, 2.2 * s)
                curveTo(8.3 * s, 4.4 * s, 9.8 * s, 5.4 * s, 11.3 * s, 5.3 * s)
                curveTo(11.3 * s, 6.8 * s, 12.6 * s, 7.9 * s, 13.7 * s, 7.7 * s)
            }
            g2.draw(bite)
            g2.fill(Ellipse2D.Float(5.2f * s, 6.1f * s, 1.6f * s, 1.6f * s))
            g2.fill(Ellipse2D.Float(8.1f * s, 9.5f * s, 1.6f * s, 1.6f * s))
            g2.fill(Ellipse2D.Float(5.0f * s, 9.9f * s, 1.4f * s, 1.4f * s))
        }

    /** 时钟 — 本地请求历史 */
    fun history(size: Int = 15, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            g2.draw(Ellipse2D.Float(2.2f * s, 2.2f * s, 11.6f * s, 11.6f * s))
            val hand = Path2D.Float().apply {
                moveTo(8.0 * s, 4.6 * s)
                lineTo(8.0 * s, 8.2 * s)
                lineTo(10.6 * s, 9.7 * s)
            }
            g2.draw(hand)
        }

    /** 竖排三圆点 — 更多低频菜单 */
    fun moreVertical(size: Int = 15, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            val r = 2.4f * s
            val cx = 6.8f * s
            g2.fill(Ellipse2D.Float(cx, 2.4f * s, r, r))
            g2.fill(Ellipse2D.Float(cx, 6.8f * s, r, r))
            g2.fill(Ellipse2D.Float(cx, 11.2f * s, r, r))
        }

    /** 加号 + */
    fun plus(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.6f)
            g2.draw(Line2D.Float(8.0f * s, 3.0f * s, 8.0f * s, 13.0f * s))
            g2.draw(Line2D.Float(3.0f * s, 8.0f * s, 13.0f * s, 8.0f * s))
        }

    /** 减号 - */
    fun minus(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.6f)
            g2.draw(Line2D.Float(3.2f * s, 8.0f * s, 12.8f * s, 8.0f * s))
        }

    /** 关闭叉号 × */
    fun close(size: Int = 11, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.5f)
            g2.draw(Line2D.Float(4.2f * s, 4.2f * s, 11.8f * s, 11.8f * s))
            g2.draw(Line2D.Float(11.8f * s, 4.2f * s, 4.2f * s, 11.8f * s))
        }

    /** 纸飞机 — 发送主按钮 */
    fun sendPlane(size: Int = 14, colorProvider: (Component?) -> Color = { Color.WHITE }): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.5f)
            val plane = Path2D.Float().apply {
                moveTo(14.0 * s, 2.0 * s)
                lineTo(9.8 * s, 14.0 * s)
                lineTo(7.2 * s, 8.8 * s)
                lineTo(2.0 * s, 6.2 * s)
                closePath()
            }
            g2.draw(plane)
            g2.draw(Line2D.Float(14.0f * s, 2.0f * s, 7.2f * s, 8.8f * s))
        }

    /** 代码折括号 </> — 从源码同步 */
    fun codeSync(size: Int = 14, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            val left = Path2D.Float().apply {
                moveTo(5.0 * s, 4.2 * s); lineTo(2.0 * s, 8.0 * s); lineTo(5.0 * s, 11.8 * s)
            }
            val right = Path2D.Float().apply {
                moveTo(11.0 * s, 4.2 * s); lineTo(14.0 * s, 8.0 * s); lineTo(11.0 * s, 11.8 * s)
            }
            g2.draw(left)
            g2.draw(right)
            g2.draw(Line2D.Float(9.2f * s, 3.2f * s, 6.8f * s, 12.8f * s))
        }

    /** 终端框 >_ — 复制 cURL */
    fun terminalCurl(size: Int = 14, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            g2.draw(RoundRectangle2D.Float(2.0f * s, 2.6f * s, 12.0f * s, 10.8f * s, 2.2f * s, 2.2f * s))
            val prompt = Path2D.Float().apply {
                moveTo(4.8 * s, 6.4 * s); lineTo(7.0 * s, 8.2 * s); lineTo(4.8 * s, 10.0 * s)
            }
            g2.draw(prompt)
            g2.draw(Line2D.Float(8.4f * s, 10.2f * s, 11.2f * s, 10.2f * s))
        }

    /** 环形箭头 ↻ — 重新探测 */
    fun refresh(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.5f)
            g2.draw(Arc2D.Float(2.5f * s, 2.5f * s, 11.0f * s, 11.0f * s, 30f, 300f, Arc2D.OPEN))
            val arrow = Path2D.Float().apply {
                moveTo(13.5 * s, 2.6 * s)
                lineTo(13.5 * s, 5.6 * s)
                lineTo(10.5 * s, 5.6 * s)
            }
            g2.draw(arrow)
        }

    /** 脉冲折线 — 探测诊断日志 */
    fun pulseLog(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            val pulse = Path2D.Float().apply {
                moveTo(1.8 * s, 8.2 * s)
                lineTo(4.3 * s, 8.2 * s)
                lineTo(6.0 * s, 3.8 * s)
                lineTo(8.6 * s, 12.2 * s)
                lineTo(10.6 * s, 8.2 * s)
                lineTo(14.2 * s, 8.2 * s)
            }
            g2.draw(pulse)
        }

    /** 双花括号 {} — 格式化 JSON */
    fun formatBraces(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            val left = Path2D.Float().apply {
                moveTo(6.0 * s, 2.8 * s)
                curveTo(4.4 * s, 2.8 * s, 4.1 * s, 3.5 * s, 4.1 * s, 4.8 * s)
                lineTo(4.1 * s, 6.5 * s)
                lineTo(2.6 * s, 8.0 * s)
                lineTo(4.1 * s, 9.5 * s)
                lineTo(4.1 * s, 11.2 * s)
                curveTo(4.1 * s, 12.5 * s, 4.4 * s, 13.2 * s, 6.0 * s, 13.2 * s)
            }
            val right = Path2D.Float().apply {
                moveTo(10.0 * s, 2.8 * s)
                curveTo(11.6 * s, 2.8 * s, 11.9 * s, 3.5 * s, 11.9 * s, 4.8 * s)
                lineTo(11.9 * s, 6.5 * s)
                lineTo(13.4 * s, 8.0 * s)
                lineTo(11.9 * s, 9.5 * s)
                lineTo(11.9 * s, 11.2 * s)
                curveTo(11.9 * s, 12.5 * s, 11.6 * s, 13.2 * s, 10.0 * s, 13.2 * s)
            }
            g2.draw(left)
            g2.draw(right)
        }

    /** 软换行回折箭头 ↵ — 自动换行开关 */
    fun softWrap(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.5f)
            g2.draw(Line2D.Float(2.0f * s, 3.8f * s, 14.0f * s, 3.8f * s))
            val wrap = Path2D.Float().apply {
                moveTo(2.0 * s, 8.0 * s)
                lineTo(11.4 * s, 8.0 * s)
                curveTo(13.2 * s, 8.0 * s, 13.8 * s, 9.0 * s, 13.8 * s, 10.2 * s)
                curveTo(13.8 * s, 11.4 * s, 13.2 * s, 12.4 * s, 11.4 * s, 12.4 * s)
                lineTo(8.5 * s, 12.4 * s)
            }
            g2.draw(wrap)
            val arrow = Path2D.Float().apply {
                moveTo(10.4 * s, 10.5 * s); lineTo(8.4 * s, 12.4 * s); lineTo(10.4 * s, 14.3 * s)
            }
            g2.draw(arrow)
            g2.draw(Line2D.Float(2.0f * s, 12.4f * s, 5.8f * s, 12.4f * s))
        }

    /** 垃圾桶 — 清空 */
    fun trash(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            g2.draw(Line2D.Float(2.8f * s, 4.4f * s, 13.2f * s, 4.4f * s))
            g2.draw(Line2D.Float(6.0f * s, 2.4f * s, 10.0f * s, 2.4f * s))
            val body = Path2D.Float().apply {
                moveTo(4.6 * s, 4.4 * s)
                lineTo(5.3 * s, 13.4 * s)
                lineTo(10.7 * s, 13.4 * s)
                lineTo(11.4 * s, 4.4 * s)
            }
            g2.draw(body)
        }

    /** 复制双页 — 复制响应 */
    fun copy(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            g2.draw(RoundRectangle2D.Float(5.2f * s, 5.2f * s, 8.4f * s, 8.4f * s, 1.6f * s, 1.6f * s))
            val back = Path2D.Float().apply {
                moveTo(10.8 * s, 5.2 * s)
                lineTo(10.8 * s, 3.4 * s)
                curveTo(10.8 * s, 2.6 * s, 10.3 * s, 2.2 * s, 9.5 * s, 2.2 * s)
                lineTo(3.4 * s, 2.2 * s)
                curveTo(2.6 * s, 2.2 * s, 2.2 * s, 2.6 * s, 2.2 * s, 3.4 * s)
                lineTo(2.2 * s, 9.5 * s)
                curveTo(2.2 * s, 10.3 * s, 2.6 * s, 10.8 * s, 3.4 * s, 10.8 * s)
                lineTo(5.2 * s, 10.8 * s)
            }
            g2.draw(back)
        }

    /** 下载保存托盘 */
    fun downloadSave(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            g2.draw(Line2D.Float(8.0f * s, 2.4f * s, 8.0f * s, 10.0f * s))
            val arrow = Path2D.Float().apply {
                moveTo(5.0 * s, 7.2 * s); lineTo(8.0 * s, 10.2 * s); lineTo(11.0 * s, 7.2 * s)
            }
            g2.draw(arrow)
            val tray = Path2D.Float().apply {
                moveTo(2.4 * s, 10.8 * s); lineTo(2.4 * s, 13.0 * s); lineTo(13.6 * s, 13.0 * s); lineTo(13.6 * s, 10.8 * s)
            }
            g2.draw(tray)
        }

    /** 导出向上 */
    fun exportUp(size: Int = 14, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            g2.draw(Line2D.Float(8.0f * s, 10.2f * s, 8.0f * s, 2.6f * s))
            val arrow = Path2D.Float().apply {
                moveTo(5.0 * s, 5.4 * s); lineTo(8.0 * s, 2.4 * s); lineTo(11.0 * s, 5.4 * s)
            }
            g2.draw(arrow)
            val tray = Path2D.Float().apply {
                moveTo(2.4 * s, 10.8 * s); lineTo(2.4 * s, 13.0 * s); lineTo(13.6 * s, 13.0 * s); lineTo(13.6 * s, 10.8 * s)
            }
            g2.draw(tray)
        }

    /** 齿轮 — 设置 */
    fun settingsGear(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            g2.draw(Ellipse2D.Float(5.2f * s, 5.2f * s, 5.6f * s, 5.6f * s))
            g2.draw(Line2D.Float(8.0f * s, 1.8f * s, 8.0f * s, 3.6f * s))
            g2.draw(Line2D.Float(8.0f * s, 12.4f * s, 8.0f * s, 14.2f * s))
            g2.draw(Line2D.Float(1.8f * s, 8.0f * s, 3.6f * s, 8.0f * s))
            g2.draw(Line2D.Float(12.4f * s, 8.0f * s, 14.2f * s, 8.0f * s))
            g2.draw(Line2D.Float(3.6f * s, 3.6f * s, 4.9f * s, 4.9f * s))
            g2.draw(Line2D.Float(11.1f * s, 11.1f * s, 12.4f * s, 12.4f * s))
            g2.draw(Line2D.Float(12.4f * s, 3.6f * s, 11.1f * s, 4.9f * s))
            g2.draw(Line2D.Float(4.9f * s, 11.1f * s, 3.6f * s, 12.4f * s))
        }

    /** 向上箭头 ↑ — 提升为全局 */
    fun arrowUp(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.55f)
            g2.draw(Line2D.Float(8.0f * s, 13.0f * s, 8.0f * s, 3.0f * s))
            val arrow = Path2D.Float().apply {
                moveTo(4.4 * s, 6.6 * s); lineTo(8.0 * s, 3.0 * s); lineTo(11.6 * s, 6.6 * s)
            }
            g2.draw(arrow)
        }

    /** 文件夹 — 选文件 / 上下文微标 */
    fun folder(size: Int = 13, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.45f)
            val p = Path2D.Float().apply {
                moveTo(2.0 * s, 4.4 * s)
                curveTo(2.0 * s, 3.4 * s, 2.6 * s, 3.0 * s, 3.6 * s, 3.0 * s)
                lineTo(6.2 * s, 3.0 * s)
                lineTo(7.6 * s, 4.6 * s)
                lineTo(12.6 * s, 4.6 * s)
                curveTo(13.5 * s, 4.6 * s, 14.0 * s, 5.1 * s, 14.0 * s, 6.0 * s)
                lineTo(14.0 * s, 11.6 * s)
                curveTo(14.0 * s, 12.5 * s, 13.5 * s, 13.0 * s, 12.6 * s, 13.0 * s)
                lineTo(3.4 * s, 13.0 * s)
                curveTo(2.5 * s, 13.0 * s, 2.0 * s, 12.5 * s, 2.0 * s, 11.6 * s)
                closePath()
            }
            g2.draw(p)
        }

    /** 下拉小箭头 ▾ */
    fun chevronDown(size: Int = 11, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.7f)
            val p = Path2D.Float().apply {
                moveTo(4.0 * s, 6.2 * s); lineTo(8.0 * s, 10.2 * s); lineTo(12.0 * s, 6.2 * s)
            }
            g2.draw(p)
        }

    /** 对勾 ✓ */
    fun checkMark(size: Int = 12, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.8f)
            val p = Path2D.Float().apply {
                moveTo(3.2 * s, 8.4 * s); lineTo(6.4 * s, 11.6 * s); lineTo(12.8 * s, 4.6 * s)
            }
            g2.draw(p)
        }

    /** 闪电微标 ⚡ — server.port 徽标 */
    fun boltPort(size: Int = 11, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.6f)
            val p = Path2D.Float().apply {
                moveTo(9.2 * s, 1.6 * s)
                lineTo(3.6 * s, 9.0 * s)
                lineTo(8.0 * s, 9.0 * s)
                lineTo(6.8 * s, 14.4 * s)
                lineTo(12.4 * s, 7.0 * s)
                lineTo(8.0 * s, 7.0 * s)
                closePath()
            }
            g2.draw(p)
        }

    /** 小号时钟微标 — 耗时按钮 */
    fun clockTiny(size: Int = 11, colorProvider: (Component?) -> Color = defaultFg): Icon =
        history(size, colorProvider)

    /** 小号文件夹微标 — context-path 徽标 */
    fun folderCtx(size: Int = 11, colorProvider: (Component?) -> Color = defaultFg): Icon =
        folder(size, colorProvider)

    /** 十字靶心准星 — 反向定位跳转到对应 Controller 接口源码位置 */
    fun locateSource(size: Int = 14, colorProvider: (Component?) -> Color = defaultFg): Icon =
        VectorIcon(size, colorProvider) { g2, s ->
            g2.stroke = stroke(s, 1.4f)
            g2.draw(Ellipse2D.Float(3.6f * s, 3.6f * s, 8.8f * s, 8.8f * s))
            g2.fill(Ellipse2D.Float(6.8f * s, 6.8f * s, 2.4f * s, 2.4f * s))
            g2.draw(Line2D.Float(8.0f * s, 1.4f * s, 8.0f * s, 3.6f * s))
            g2.draw(Line2D.Float(8.0f * s, 12.4f * s, 8.0f * s, 14.6f * s))
            g2.draw(Line2D.Float(1.4f * s, 8.0f * s, 3.6f * s, 8.0f * s))
            g2.draw(Line2D.Float(12.4f * s, 8.0f * s, 14.6f * s, 8.0f * s))
        }
}
