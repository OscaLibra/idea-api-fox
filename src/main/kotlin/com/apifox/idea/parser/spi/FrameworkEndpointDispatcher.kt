package com.apifox.idea.parser.spi

import com.apifox.idea.model.ApiEndpointModel
import com.apifox.idea.model.EndpointQuickSummary
import com.apifox.idea.parser.jaxrs.JaxRsEndpointScanner
import com.apifox.idea.parser.solon.SolonEndpointScanner
import com.apifox.idea.parser.spring.OpenFeignEndpointScanner
import com.apifox.idea.parser.spring.SpringMvcEndpointScanner
import com.apifox.idea.parser.type.PendingEndpointDetection
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElement

/**
 * 多框架解析调度中心：串联 Spring MVC、OpenFeign、JAX-RS、Solon 四个解析器。
 */
object FrameworkEndpointDispatcher {

    private val scanners: List<FrameworkEndpointScanner> = listOf(
        OpenFeignEndpointScanner(),
        SpringMvcEndpointScanner(),
        JaxRsEndpointScanner(),
        SolonEndpointScanner()
    )

    fun quickSummary(uMethod: UMethod): EndpointQuickSummary? {
        for (scanner in scanners) {
            if (scanner.supports(uMethod)) {
                scanner.quickSummary(uMethod)?.let { return it }
            }
        }
        return null
    }

    fun parse(uMethod: UMethod, project: Project, forceRefresh: Boolean = false): ApiEndpointModel? {
        for (scanner in scanners) {
            if (scanner.supports(uMethod)) {
                scanner.parse(uMethod, project, forceRefresh)?.let { return it }
            }
        }
        return null
    }

    fun parsePsiPhase(
        uMethod: UMethod,
        project: Project,
        forceRefresh: Boolean = false
    ): Pair<ApiEndpointModel, PendingEndpointDetection?>? {
        for (scanner in scanners) {
            if (scanner.supports(uMethod)) {
                scanner.parsePsiPhase(uMethod, project, forceRefresh)?.let { return it }
            }
        }
        return null
    }

    /**
     * 扫描当前项目源码模块下的全部 RESTful / Feign 接口（需在 ReadAction 中调用）。
     */
    fun scanProjectEndpoints(project: Project): List<ApiEndpointModel> {
        val result = mutableListOf<ApiEndpointModel>()
        val scope = GlobalSearchScope.projectScope(project)
        val psiManager = PsiManager.getInstance(project)
        val fileIndex = ProjectFileIndex.getInstance(project)

        val candidateFiles = FilenameIndex.getAllFilesByExt(project, "java", scope) +
            FilenameIndex.getAllFilesByExt(project, "kt", scope)

        for (vFile in candidateFiles) {
            if (!fileIndex.isInSourceContent(vFile)) continue
            val psiFile = psiManager.findFile(vFile) as? PsiClassOwner ?: continue
            val uFile = psiFile.toUElement(UFile::class.java) ?: continue
            for (uClass in uFile.classes) {
                for (uMethod in uClass.methods) {
                    parse(uMethod, project)?.let { result.add(it) }
                }
            }
        }
        return result.sortedWith(compareBy({ it.framework }, { it.url }))
    }
}
