package com.apifox.idea.navigation

import com.apifox.idea.model.ApiEndpointModel
import com.apifox.idea.model.HttpMethodType
import com.apifox.idea.parser.spi.FrameworkEndpointDispatcher
import com.intellij.ide.util.PsiNavigationSupport
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.WindowManager
import com.intellij.pom.Navigatable
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElement
import java.net.URI

/**
 * 调试面板 -> 源码 Controller 反向跳转导航器：
 * 1. 双通道智能寻址：优先按 moduleName/classQualifiedName/methodName 精确坐标直达（含重载方法消歧）；
 *    若为空白新建请求或坐标失效，自动从当前 URL 路径反查（兼容 context-path 剥离与 {pathVar} 模板匹配）；
 * 2. 严格基于 ReadAction.nonBlocking + inSmartMode + SmartPsiElementPointer，安全定位至 Java/Kotlin 源码行。
 */
object SourceCodeNavigator {

    fun navigateToEndpointSource(project: Project, endpoint: ApiEndpointModel) {
        if (DumbService.isDumb(project)) {
            WindowManager.getInstance().getStatusBar(project)?.info =
                "IdeaApiFox: 正在等待 IDEA 索引就绪后跳转到源码..."
        }

        val snapshot = endpoint.deepCopy()
        ReadAction.nonBlocking<SmartPsiElementPointer<PsiElement>?> {
            val target = resolveTargetNavigatableMethod(project, snapshot) ?: return@nonBlocking null
            SmartPointerManager.getInstance(project).createSmartPsiElementPointer(target)
        }.inSmartMode(project)
            .finishOnUiThread(ModalityState.defaultModalityState()) { pointer ->
                val target = pointer?.element
                if (target == null || !target.isValid) {
                    Messages.showInfoMessage(
                        project,
                        "未能在项目源码中定位到该接口对应的 Controller / 客户端方法。\n当前接口：${snapshot.method.name} ${snapshot.url}",
                        "IdeaApiFox 源码定位"
                    )
                    return@finishOnUiThread
                }

                val directNav = (target as? Navigatable)?.takeIf { it.canNavigate() }
                if (directNav != null) {
                    directNav.navigate(true)
                    return@finishOnUiThread
                }

                val vFile = target.containingFile?.virtualFile
                if (vFile != null) {
                    val nav = PsiNavigationSupport.getInstance().createNavigatable(project, vFile, target.textOffset)
                    if (nav.canNavigate()) {
                        nav.navigate(true)
                    } else {
                        OpenFileDescriptor(project, vFile, target.textOffset).navigate(true)
                    }
                }
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    /**
     * 在 ReadAction 内解析目标可导航 PSI 元素（Java PsiMethod 或 Kotlin KtNamedFunction 等原生源码元素）。
     */
    internal fun resolveTargetNavigatableMethod(project: Project, endpoint: ApiEndpointModel): PsiElement? {
        // 通道 1：精确类名 + 方法名定位（优先限定在所属模块与源文件）
        if (endpoint.classQualifiedName.isNotBlank() && endpoint.methodName.isNotBlank()) {
            val facade = JavaPsiFacade.getInstance(project)
            var psiClass: PsiClass? = null

            if (endpoint.moduleName.isNotBlank()) {
                val targetMod = runCatching {
                    ModuleManager.getInstance(project).findModuleByName(endpoint.moduleName)
                }.getOrNull()
                if (targetMod != null) {
                    psiClass = facade.findClass(endpoint.classQualifiedName, GlobalSearchScope.moduleScope(targetMod))
                }
            }
            if (psiClass == null) {
                val candidates = facade.findClasses(endpoint.classQualifiedName, GlobalSearchScope.projectScope(project))
                psiClass = if (endpoint.sourceFile.isNotBlank()) {
                    candidates.firstOrNull { it.containingFile?.name == endpoint.sourceFile }
                        ?: candidates.firstOrNull()
                } else {
                    candidates.firstOrNull()
                }
            }
            if (psiClass == null) {
                psiClass = facade.findClass(endpoint.classQualifiedName, GlobalSearchScope.allScope(project))
            }

            if (psiClass != null) {
                val methods = psiClass.findMethodsByName(endpoint.methodName, true)
                if (methods.size == 1) {
                    return methods[0].navigationElement
                }
                if (methods.size > 1) {
                    val titlePath = endpoint.title.substringAfter(' ', "").substringBefore(" [").trim()
                    val bestOverload = methods.maxByOrNull { m ->
                        val uMethod = m.toUElement(UMethod::class.java)
                        val summary = uMethod?.let { FrameworkEndpointDispatcher.quickSummary(it) }
                        var s = 0
                        if (summary != null) {
                            if (summary.method == endpoint.method) s += 50
                            if (titlePath.isNotBlank() && summary.path == titlePath) s += 100
                        }
                        s
                    }
                    if (bestOverload != null) {
                        return bestOverload.navigationElement
                    }
                }
            }
        }

        // 通道 2：从 URL 反查项目源码中映射路径匹配的控制器方法（适用于空白新建请求或旧记录）
        return resolveByUrlPath(project, endpoint)
    }

    private fun resolveByUrlPath(project: Project, endpoint: ApiEndpointModel): PsiElement? {
        val cleanPath = extractCleanUrlPath(endpoint.url)
        if (cleanPath.isBlank()) return null

        val ctx = endpoint.detectedContextPath.orEmpty().trim().trimEnd('/')
        val candidatePaths = linkedSetOf(cleanPath)
        if (ctx.isNotEmpty() && ctx != "/" && cleanPath.startsWith("$ctx/")) {
            candidatePaths.add(cleanPath.removePrefix(ctx).ifBlank { "/" })
        } else if (ctx.isNotEmpty() && ctx != "/" && cleanPath == ctx) {
            candidatePaths.add("/")
        }

        val scopesToTry = mutableListOf<GlobalSearchScope>()
        if (endpoint.moduleName.isNotBlank()) {
            val targetMod = runCatching { ModuleManager.getInstance(project).findModuleByName(endpoint.moduleName) }.getOrNull()
            if (targetMod != null) {
                scopesToTry.add(GlobalSearchScope.moduleScope(targetMod))
            }
        }
        scopesToTry.add(GlobalSearchScope.projectScope(project))

        val psiManager = PsiManager.getInstance(project)
        val fileIndex = ProjectFileIndex.getInstance(project)

        for (scope in scopesToTry) {
            val files = FilenameIndex.getAllFilesByExt(project, "java", scope) +
                FilenameIndex.getAllFilesByExt(project, "kt", scope)

            var bestScore = -1
            var bestTarget: PsiElement? = null

            for (vFile in files) {
                if (!fileIndex.isInSourceContent(vFile)) continue
                val psiFile = psiManager.findFile(vFile) as? PsiClassOwner ?: continue
                val uFile = psiFile.toUElement(UFile::class.java) ?: continue
                for (uClass in uFile.classes) {
                    for (uMethod in uClass.methods) {
                        val summary = FrameworkEndpointDispatcher.quickSummary(uMethod) ?: continue
                        val matchScore = scoreUrlMatch(
                            candidatePaths = candidatePaths,
                            targetMethod = endpoint.method,
                            summaryPath = summary.path,
                            summaryMethod = summary.method
                        )
                        if (matchScore > bestScore) {
                            bestScore = matchScore
                            bestTarget = uMethod.sourcePsi?.navigationElement ?: uMethod.javaPsi.navigationElement
                        }
                    }
                }
            }
            if (bestTarget != null && bestScore > 0) {
                return bestTarget
            }
        }
        return null
    }

    internal fun extractCleanUrlPath(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trim()
        if (withoutQuery.startsWith("{{")) {
            val afterVar = withoutQuery.substringAfter("}}", "")
            if (afterVar.isBlank()) return ""
            return if (afterVar.startsWith("/")) afterVar else "/$afterVar"
        }
        if (withoutQuery.startsWith("http://", true) || withoutQuery.startsWith("https://", true)) {
            val uriPath = runCatching { URI(withoutQuery).path }.getOrNull()
            if (!uriPath.isNullOrBlank()) return uriPath
            val afterScheme = withoutQuery.substringAfter("://")
            val slashIdx = afterScheme.indexOf('/')
            return if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"
        }
        return if (withoutQuery.startsWith("/")) withoutQuery else "/$withoutQuery"
    }

    private fun scoreUrlMatch(
        candidatePaths: Set<String>,
        targetMethod: HttpMethodType,
        summaryPath: String,
        summaryMethod: HttpMethodType
    ): Int {
        val normSummary = summaryPath.trim().let { if (it.startsWith("/")) it else "/$it" }
        var baseScore = -1
        for (target in candidatePaths) {
            when {
                target == normSummary -> baseScore = maxOf(baseScore, 200 + normSummary.length)
                normSummary.length > 1 && target.endsWith(normSummary) ->
                    baseScore = maxOf(baseScore, 140 + normSummary.length)
                normSummary.contains('{') && matchesPathTemplateSuffix(target, normSummary) ->
                    baseScore = maxOf(baseScore, 120 + normSummary.length)
            }
        }
        if (baseScore < 0) return -1
        return if (targetMethod == summaryMethod) baseScore + 100 else baseScore
    }

    private fun matchesPathTemplateSuffix(actualPath: String, templatePath: String): Boolean {
        val parts = templatePath.split('/')
        val regexStr = parts.joinToString("/") { seg ->
            if (seg.startsWith("{") && seg.endsWith("}")) "[^/]+" else Regex.escape(seg)
        }
        return Regex("(?:^|.+?)$regexStr$").matches(actualPath)
    }
}
