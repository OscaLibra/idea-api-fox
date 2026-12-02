package com.apifox.idea.parser.solon

import com.apifox.idea.model.*
import com.apifox.idea.parser.spi.FrameworkEndpointScanner
import com.apifox.idea.parser.type.PendingEndpointDetection
import com.apifox.idea.parser.type.ProjectPortDetector
import com.apifox.idea.parser.type.PsiTypePayloadResolver
import com.apifox.idea.parser.type.ServerBaseConfig
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiParameter
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.getContainingUClass

/**
 * Solon 框架控制器解析器（org.noear.solon.annotation.*）。
 */
class SolonEndpointScanner : FrameworkEndpointScanner {

    override val frameworkName: String = "Solon"

    private val methodAnnotations = listOf(
        "org.noear.solon.annotation.Get" to HttpMethodType.GET,
        "org.noear.solon.annotation.Post" to HttpMethodType.POST,
        "org.noear.solon.annotation.Put" to HttpMethodType.PUT,
        "org.noear.solon.annotation.Delete" to HttpMethodType.DELETE,
        "org.noear.solon.annotation.Patch" to HttpMethodType.PATCH
    )

    override fun supports(uMethod: UMethod): Boolean {
        val uClass = uMethod.getContainingUClass() ?: return false
        if (!isSolonController(uClass)) return false
        return findMappingAnnotation(uMethod) != null
    }

    override fun quickSummary(uMethod: UMethod): EndpointQuickSummary? {
        val uClass = uMethod.getContainingUClass() ?: return null
        if (!isSolonController(uClass)) return null
        val mappingAnn = findMappingAnnotation(uMethod) ?: return null

        val httpMethod = detectHttpMethod(uMethod, mappingAnn)
        val classPath = findMappingAnnotation(uClass)?.let {
            PsiTypePayloadResolver.getAnnotationStringAttr(it, "value", "path")
        }.orEmpty()
        val methodPath = PsiTypePayloadResolver.getAnnotationStringAttr(mappingAnn, "value", "path").orEmpty()
        val fullPath = PsiTypePayloadResolver.joinUrlPaths(classPath, methodPath)

        return EndpointQuickSummary(
            framework = frameworkName,
            method = httpMethod,
            path = fullPath,
            displayTitle = "${httpMethod.name} $fullPath"
        )
    }

    override fun parse(uMethod: UMethod, project: Project, forceRefresh: Boolean): ApiEndpointModel? {
        val pair = parsePsiPhase(uMethod, project, forceRefresh) ?: return null
        val model = pair.first
        val pending = pair.second
        if (pending != null) {
            val baseCfg = ProjectPortDetector.resolvePendingNetworkPhase(pending, forceRefresh)
            applyBaseConfig(model, baseCfg)
        }
        return model
    }

    override fun parsePsiPhase(
        uMethod: UMethod,
        project: Project,
        forceRefresh: Boolean
    ): Pair<ApiEndpointModel, PendingEndpointDetection?>? {
        val summary = quickSummary(uMethod) ?: return null
        val uClass = uMethod.getContainingUClass() ?: return null
        val sourceFile = uMethod.sourcePsi?.containingFile?.name ?: ""
        val classQName = uClass.qualifiedName ?: uClass.name ?: "SolonController"
        val moduleName = uMethod.sourcePsi?.let { ModuleUtilCore.findModuleForPsiElement(it)?.name }.orEmpty()
        val pending = uMethod.sourcePsi?.let { ProjectPortDetector.detectPsiPhase(it, forceRefresh) }

        val model = ApiEndpointModel(
            endpointId = "$frameworkName:$classQName#${uMethod.name}",
            title = "${summary.method.name} ${summary.path}",
            framework = frameworkName,
            sourceFile = sourceFile,
            classQualifiedName = classQName,
            methodName = uMethod.name,
            moduleName = moduleName,
            method = summary.method,
            url = "{{baseUrl}}${summary.path}"
        )
        pending?.immediateConfig?.let { applyBaseConfig(model, it) }
        parseParameters(uMethod, summary.path, model)
        return model to pending
    }

    private fun applyBaseConfig(model: ApiEndpointModel, baseCfg: ServerBaseConfig) {
        val rawPath = model.url.substringAfter("{{baseUrl}}", "").ifEmpty {
            model.title.substringAfter(' ').substringBefore(" [")
        }
        val normalizedPath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        model.url = if (baseCfg.detected) "${baseCfg.toServerRootUrl()}$normalizedPath" else "{{baseUrl}}$normalizedPath"
        val titleSuffix = baseCfg.appName?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
        model.title = "${model.method.name} $normalizedPath$titleSuffix"
        model.originType = baseCfg.originType
        model.originSourceName = baseCfg.originSourceName
        model.originDetailTooltip = baseCfg.originDetailTooltip
        model.originTraceLog = baseCfg.traceLines.joinToString("\n")
        model.detectedServerPort = if (baseCfg.detected) baseCfg.port else null
        model.detectedContextPath = if (baseCfg.detected) baseCfg.contextPath else ""
    }

    private fun isSolonController(uClass: UClass): Boolean {
        return PsiTypePayloadResolver.findAnnotationRecursive(uClass, "org.noear.solon.annotation.Controller") != null ||
            PsiTypePayloadResolver.findAnnotationRecursive(uClass, "org.noear.solon.annotation.Remoting") != null
    }

    private fun findMappingAnnotation(annotated: org.jetbrains.uast.UAnnotated): UAnnotation? {
        return PsiTypePayloadResolver.findAnnotationRecursive(annotated, "org.noear.solon.annotation.Mapping")
    }

    private fun detectHttpMethod(uMethod: UMethod, mappingAnn: UAnnotation): HttpMethodType {
        for ((fqName, method) in methodAnnotations) {
            if (PsiTypePayloadResolver.findAnnotationRecursive(uMethod, fqName) != null) return method
        }
        val methodAttr = mappingAnn.findDeclaredAttributeValue("method")?.sourcePsi?.text.orEmpty()
        return when {
            methodAttr.contains("POST", ignoreCase = true) -> HttpMethodType.POST
            methodAttr.contains("PUT", ignoreCase = true) -> HttpMethodType.PUT
            methodAttr.contains("DELETE", ignoreCase = true) -> HttpMethodType.DELETE
            methodAttr.contains("PATCH", ignoreCase = true) -> HttpMethodType.PATCH
            methodAttr.contains("GET", ignoreCase = true) -> HttpMethodType.GET
            else -> HttpMethodType.GET
        }
    }

    private fun parseParameters(uMethod: UMethod, fullPath: String, model: ApiEndpointModel) {
        var hasMultipart = false
        var hasJsonBody = false

        for (uParam in uMethod.uastParameters) {
            val psiParam = uParam.javaPsi as? PsiParameter ?: continue
            val psiType = uParam.type
            if (PsiTypePayloadResolver.isIgnoredFrameworkParamType(psiType)) continue

            val pName = uParam.name
            val typeName = psiType.presentableText
            val desc = PsiTypePayloadResolver.extractFieldDescription(psiParam)

            // 1. UploadedFile 文件上传
            if (PsiTypePayloadResolver.isMultipartFileType(psiType)) {
                hasMultipart = true
                model.bodyMode = BodyMode.FORM_DATA
                val paramAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.noear.solon.annotation.Param")
                val fName = PsiTypePayloadResolver.getAnnotationStringAttr(paramAnn, "value", "name") ?: pName
                model.formData.add(
                    FormFieldItem(
                        name = fName,
                        fieldType = FormFieldType.FILE,
                        description = desc.ifBlank { "Solon UploadedFile" }
                    )
                )
                continue
            }

            // 2. @Header / @Cookie
            val headerAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.noear.solon.annotation.Header")
            if (headerAnn != null) {
                val hName = PsiTypePayloadResolver.getAnnotationStringAttr(headerAnn, "value", "name") ?: pName
                val defVal = PsiTypePayloadResolver.getAnnotationStringAttr(headerAnn, "defaultValue") ?: ""
                model.headers.add(HeaderItem(name = hName, value = defVal, description = desc.ifBlank { "Solon @Header" }))
                continue
            }

            val cookieAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.noear.solon.annotation.Cookie")
            if (cookieAnn != null) {
                val cName = PsiTypePayloadResolver.getAnnotationStringAttr(cookieAnn, "value", "name") ?: pName
                model.headers.add(HeaderItem(enabled = false, name = "Cookie", value = "$cName=", description = "Solon @Cookie"))
                continue
            }

            // 3. @Body 请求体
            val bodyAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.noear.solon.annotation.Body")
            if (bodyAnn != null) {
                hasJsonBody = true
                model.bodyMode = BodyMode.JSON
                model.jsonBody = PsiTypePayloadResolver.buildPrettyJsonExample(psiType)
                continue
            }

            // 4. 显式 @Path 或同名路径占位符自动匹配
            val pathAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.noear.solon.annotation.Path")
            val explicitPathName = PsiTypePayloadResolver.getAnnotationStringAttr(pathAnn, "value", "name")
            if (pathAnn != null || fullPath.contains("{$pName}")) {
                val finalName = explicitPathName ?: pName
                model.pathParams.add(
                    ParamItem(
                        name = finalName,
                        javaType = typeName,
                        required = true,
                        description = if (pathAnn != null) "Solon @Path" else "同名形参命中路径占位符",
                        location = ParamLocation.PATH
                    )
                )
                continue
            }

            // 5. @Param 或普通标量/对象
            val paramAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.noear.solon.annotation.Param")
            val qName = PsiTypePayloadResolver.getAnnotationStringAttr(paramAnn, "value", "name") ?: pName
            val defVal = PsiTypePayloadResolver.getAnnotationStringAttr(paramAnn, "defaultValue") ?: ""
            val req = PsiTypePayloadResolver.getAnnotationBooleanAttr(paramAnn, "required") ?: false

            if (PsiTypePayloadResolver.isSimpleOrScalarType(psiType)) {
                model.queryParams.add(
                    ParamItem(
                        name = qName,
                        value = defVal,
                        javaType = typeName,
                        required = req,
                        description = desc.ifBlank { if (paramAnn != null) "Solon @Param" else "" },
                        location = ParamLocation.QUERY
                    )
                )
            } else if (model.method == HttpMethodType.POST || model.method == HttpMethodType.PUT) {
                hasJsonBody = true
                model.bodyMode = BodyMode.JSON
                model.jsonBody = PsiTypePayloadResolver.buildPrettyJsonExample(psiType)
            } else {
                for (f in PsiTypePayloadResolver.flattenPojoFields(psiType)) {
                    model.queryParams.add(
                        ParamItem(
                            name = f.name,
                            value = f.defaultValue,
                            javaType = f.javaType,
                            required = f.required,
                            description = f.description,
                            location = ParamLocation.QUERY
                        )
                    )
                }
            }
        }

        if (hasMultipart) {
            model.headers.add(HeaderItem(name = "Content-Type", value = "multipart/form-data", description = "检测到 UploadedFile"))
        } else if (hasJsonBody && model.headers.none { it.name.equals("Content-Type", ignoreCase = true) }) {
            model.headers.add(HeaderItem(name = "Content-Type", value = "application/json", description = "Solon @Body 推导"))
        }
    }
}
