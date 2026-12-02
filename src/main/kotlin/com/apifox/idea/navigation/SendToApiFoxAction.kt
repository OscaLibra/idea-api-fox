package com.apifox.idea.navigation

import com.apifox.idea.parser.spi.FrameworkEndpointDispatcher
import com.apifox.idea.ui.toolwindow.ApiFoxToolWindowFactory
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElementOfType

/**
 * 编辑器右键菜单 & 快捷键 (Alt + Shift + R) 跳转入口（已加固 Dumb Mode 防护）。
 */
class SendToApiFoxAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null || DumbService.isDumb(project)) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        val enabled = try {
            val method = findMethodAtCaret(e)
            method != null && FrameworkEndpointDispatcher.quickSummary(method) != null
        } catch (_: IndexNotReadyException) {
            false
        }
        e.presentation.isEnabledAndVisible = enabled
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return
        val offset = editor.caretModel.offset

        SafeEndpointParser.parseMethodWhenSmart(
            project = project,
            forceRefresh = false,
            psiProvider = {
                val elem = psiFile.findElementAt(offset) ?: return@parseMethodWhenSmart null
                generateSequence(elem) { it.parent }.firstNotNullOfOrNull { it.toUElementOfType<UMethod>() }
            }
        ) { model ->
            if (model != null) {
                ApiFoxToolWindowFactory.openEndpointInToolWindow(project, model)
            }
        }
    }

    private fun findMethodAtCaret(e: AnActionEvent): UMethod? {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val elem = psiFile.findElementAt(editor.caretModel.offset) ?: return null
        return generateSequence(elem) { it.parent }.firstNotNullOfOrNull { it.toUElementOfType<UMethod>() }
    }
}
