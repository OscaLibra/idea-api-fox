package com.apifox.idea.navigation

import com.apifox.idea.parser.spi.FrameworkEndpointDispatcher
import com.apifox.idea.ui.toolwindow.ApiFoxToolWindowFactory
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.PsiElement
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElementOfType
import javax.swing.Icon

/**
 * 编辑器行号槽快捷跳转图标：
 * 严格遵循 IntelliJ 性能与索引安全规范，在 Dumb Mode 下静默跳过并配合 SafeEndpointParser 后台安全跳转。
 */
class ApiEndpointLineMarkerProvider : LineMarkerProvider {

    private val gutterIcon: Icon = IconLoader.getIcon("/icons/gutterPlay.svg", ApiEndpointLineMarkerProvider::class.java)

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null) return null
        val project = element.project
        if (DumbService.isDumb(project)) return null

        val uMethod = try {
            generateSequence(element.parent) { it.parent }
                .take(4)
                .firstNotNullOfOrNull { it.toUElementOfType<UMethod>() }
        } catch (_: IndexNotReadyException) {
            null
        } ?: return null

        val anchorPsi = try {
            uMethod.uastAnchor?.sourcePsi
        } catch (_: IndexNotReadyException) {
            null
        } ?: return null
        if (anchorPsi != element) return null

        val summary = try {
            FrameworkEndpointDispatcher.quickSummary(uMethod)
        } catch (_: IndexNotReadyException) {
            null
        } ?: return null

        return LineMarkerInfo(
            element,
            element.textRange,
            gutterIcon,
            { "在 IdeaApiFox 中调试 [${summary.framework}] ${summary.displayTitle}" },
            { _, elt ->
                val targetProject = elt.project
                SafeEndpointParser.parseMethodWhenSmart(
                    project = targetProject,
                    forceRefresh = false,
                    psiProvider = {
                        if (!elt.isValid) return@parseMethodWhenSmart null
                        generateSequence(elt.parent) { it.parent }
                            .take(4)
                            .firstNotNullOfOrNull { it.toUElementOfType<UMethod>() }
                    }
                ) { model ->
                    if (model != null) {
                        ApiFoxToolWindowFactory.openEndpointInToolWindow(targetProject, model)
                    }
                }
            },
            GutterIconRenderer.Alignment.RIGHT,
            { "IdeaApiFox 调试接口" }
        )
    }
}
