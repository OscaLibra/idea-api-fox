package com.apifox.idea.parser.jaxrs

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
import org.jetbrains.uast.UAnnotated
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.getContainingUClass

/**
 * JAX-RS (Jakarta RESTful Web Services) 解析器：
 * 同时支持 javax.ws.rs.* (JDK 1.8 老项目) 与 jakarta.ws.rs.* (现代项目)。
 */
class JaxRsEndpointScanner : FrameworkEndpointScanner {

    override val frameworkName: String = "JAX-RS"

    private val namespaces = listOf("javax.ws.rs", "jakarta.ws.rs")

    private val httpMethodSuffixes = listOf(
        "GET" to HttpMethodType.GET,
        "POST" to HttpMethodType.POST,
        "PUT" to HttpMethodType.PUT,
        "DELETE" to HttpMethodType.DELETE,
        "PATCH" to HttpMethodType.PATCH,
        "HEAD" to HttpMethodType.HEAD,
        "OPTIONS" to HttpMethodType.OPTIONS
    )

    override fun supports(uMethod: UMethod): Boolean {
        return detectHttpMethod(uMethod) != null &&
            (findJaxRsAnnotation(uMethod, "Path") != null ||
                uMethod.getContainingUClass()?.let { findJaxRsAnnotation(it, "Path") } != null)
    }

    override fun quickSummary(uMethod: UMethod): EndpointQuickSummary? {
        val httpMethod = detectHttpMethod(uMethod) ?: return null
        val uClass = uMethod.getContainingUClass() ?: return null
        val classPath = extractPath(uClass)
        val methodPath = extractPath(uMethod)
        if (classPath.isEmpty() && methodPath.isEmpty()) return null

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
        val classQName = uClass.qualifiedName ?: uClass.name ?: "Resource"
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
        parseParameters(uMethod, uClass, model)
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

    private fun parseParameters(uMethod: UMethod, uClass: UClass, model: ApiEndpointModel) {
        val consumes = findJaxRsAnnotation(uMethod, "Consumes") ?: findJaxRsAnnotation(uClass, "Consumes")
        val consumesVal = PsiTypePayloadResolver.getAnnotationStringListAttr(consumes, "value").joinToString(",")
        var hasBody = false
        var hasForm = false

        for (uParam in uMethod.uastParameters) {
            val psiParam = uParam.javaPsi as? PsiParameter ?: continue
            val psiType = uParam.type
            if (PsiTypePayloadResolver.isIgnoredFrameworkParamType(psiType)) continue
            if (findJaxRsAnnotation(uParam, "Context") != null) continue

            val pName = uParam.name
            val typeName = psiType.presentableText
            val desc = PsiTypePayloadResolver.extractFieldDescription(psiParam)

            val pathParam = findJaxRsAnnotation(uParam, "PathParam")
            if (pathParam != null) {
                val name = PsiTypePayloadResolver.getAnnotationStringAttr(pathParam, "value") ?: pName
                model.pathParams.add(
                    ParamItem(
                        name = name,
                        javaType = typeName,
                        required = true,
                        description = desc.ifBlank { "@PathParam" },
                        location = ParamLocation.PATH
                    )
                )
                continue
            }

            val queryParam = findJaxRsAnnotation(uParam, "QueryParam")
            if (queryParam != null) {
                val name = PsiTypePayloadResolver.getAnnotationStringAttr(queryParam, "value") ?: pName
                val defVal = PsiTypePayloadResolver.getAnnotationStringAttr(findJaxRsAnnotation(uParam, "DefaultValue"), "value") ?: ""
                model.queryParams.add(
                    ParamItem(
                        name = name,
                        value = defVal,
                        javaType = typeName,
                        required = PsiTypePayloadResolver.hasAnyRequiredAnnotation(psiParam),
                        description = desc.ifBlank { "@QueryParam" },
                        location = ParamLocation.QUERY
                    )
                )
                continue
            }

            val headerParam = findJaxRsAnnotation(uParam, "HeaderParam")
            if (headerParam != null) {
                val name = PsiTypePayloadResolver.getAnnotationStringAttr(headerParam, "value") ?: pName
                val defVal = PsiTypePayloadResolver.getAnnotationStringAttr(findJaxRsAnnotation(uParam, "DefaultValue"), "value") ?: ""
                model.headers.add(HeaderItem(name = name, value = defVal, description = desc.ifBlank { "@HeaderParam" }))
                continue
            }

            val cookieParam = findJaxRsAnnotation(uParam, "CookieParam")
            if (cookieParam != null) {
                val name = PsiTypePayloadResolver.getAnnotationStringAttr(cookieParam, "value") ?: pName
                model.headers.add(HeaderItem(enabled = false, name = "Cookie", value = "$name=", description = "@CookieParam($name)"))
                continue
            }

            val formParam = findJaxRsAnnotation(uParam, "FormParam")
            if (formParam != null) {
                hasForm = true
                val name = PsiTypePayloadResolver.getAnnotationStringAttr(formParam, "value") ?: pName
                model.bodyMode = BodyMode.URL_ENCODED
                model.formData.add(FormFieldItem(name = name, fieldType = FormFieldType.TEXT, description = desc.ifBlank { "@FormParam" }))
                continue
            }

            if (PsiTypePayloadResolver.isMultipartFileType(psiType) ||
                PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.glassfish.jersey.media.multipart.FormDataParam") != null
            ) {
                hasForm = true
                model.bodyMode = BodyMode.FORM_DATA
                val jerseyAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.glassfish.jersey.media.multipart.FormDataParam")
                val name = PsiTypePayloadResolver.getAnnotationStringAttr(jerseyAnn, "value") ?: pName
                val isFile = PsiTypePayloadResolver.isMultipartFileType(psiType)
                model.formData.add(
                    FormFieldItem(
                        name = name,
                        fieldType = if (isFile) FormFieldType.FILE else FormFieldType.TEXT,
                        description = if (isFile) "JAX-RS 文件上传" else "@FormDataParam"
                    )
                )
                continue
            }

            val beanParam = findJaxRsAnnotation(uParam, "BeanParam")
            if (beanParam != null) {
                for (f in PsiTypePayloadResolver.flattenPojoFields(psiType)) {
                    model.queryParams.add(
                        ParamItem(
                            name = f.name,
                            value = f.defaultValue,
                            javaType = f.javaType,
                            required = f.required,
                            description = f.description.ifBlank { "@BeanParam" },
                            location = ParamLocation.QUERY
                        )
                    )
                }
                continue
            }

            // JAX-RS 中无参数位置注解的参数默认为 Entity 请求体
            hasBody = true
            model.bodyMode = BodyMode.JSON
            model.jsonBody = PsiTypePayloadResolver.buildPrettyJsonExample(psiType)
        }

        if (hasBody && !hasForm && model.headers.none { it.name.equals("Content-Type", ignoreCase = true) }) {
            val ct = if (consumesVal.contains("xml", ignoreCase = true)) "application/xml" else "application/json"
            model.headers.add(HeaderItem(name = "Content-Type", value = ct, description = "@Consumes 推导"))
        }
    }

    private fun detectHttpMethod(uMethod: UMethod): HttpMethodType? {
        for ((suffix, httpMethod) in httpMethodSuffixes) {
            if (findJaxRsAnnotation(uMethod, suffix) != null) return httpMethod
        }
        return null
    }

    private fun extractPath(annotated: UAnnotated): String {
        val ann = findJaxRsAnnotation(annotated, "Path") ?: return ""
        return PsiTypePayloadResolver.getAnnotationStringAttr(ann, "value").orEmpty()
    }

    private fun findJaxRsAnnotation(annotated: UAnnotated, simpleName: String): UAnnotation? {
        return namespaces.firstNotNullOfOrNull { ns ->
            PsiTypePayloadResolver.findAnnotationRecursive(annotated, "$ns.$simpleName")
        }
    }
}
