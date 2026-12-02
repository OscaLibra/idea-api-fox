package com.apifox.idea.ui.common

import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.JBUI
import java.awt.Dimension

/**
 * 通用多行代码编辑器：
 * 显式开启垂直与水平滚动条以及滚轮滚动支持，并限定合理的首选尺寸，
 * 避免长 JSON 报文撑开外层布局导致鼠标滚轮失效。
 */
class MultiLineCodeEditorField(
    project: Project,
    fileType: FileType,
    private val viewerMode: Boolean = false,
    initialSoftWrap: Boolean = false
) : EditorTextField("", project, fileType) {

    @Volatile
    private var softWrapEnabled: Boolean = initialSoftWrap

    init {
        setOneLineMode(false)
        isViewer = viewerMode
        preferredSize = Dimension(320, 180)
        minimumSize = Dimension(120, 80)
    }

    override fun createEditor(): EditorEx {
        return super.createEditor().apply {
            setVerticalScrollbarVisible(true)
            setHorizontalScrollbarVisible(true)
            scrollPane.isWheelScrollingEnabled = true
            setBorder(JBUI.Borders.empty())
            settings.apply {
                isLineNumbersShown = true
                isFoldingOutlineShown = true
                isAutoCodeFoldingEnabled = true
                isIndentGuidesShown = true
                isUseSoftWraps = softWrapEnabled
                additionalLinesCount = 2
            }
        }
    }

    fun setSoftWrapEnabled(enabled: Boolean) {
        softWrapEnabled = enabled
        (editor as? EditorEx)?.settings?.isUseSoftWraps = enabled
    }

    fun scrollToTop() {
        val currentEditor = editor ?: return
        if (document.textLength > 0) {
            setCaretPosition(0)
        }
        currentEditor.scrollingModel.scrollVertically(0)
    }
}
