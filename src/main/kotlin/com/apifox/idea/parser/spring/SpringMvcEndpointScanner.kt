package com.apifox.idea.parser.spring

import com.apifox.idea.model.*
import com.apifox.idea.parser.spi.FrameworkEndpointScanner
import com.apifox.idea.parser.type.PendingEndpointDetection
import com.apifox.idea.parser.type.ProjectPortDetector
import com.apifox.idea.parser.type.PsiTypePayloadResolver
import com.apifox.idea.parser.type.ServerBaseConfig
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import org.jetbrains.uast.*

/**
 * Spring MVC / Spring Boot 控制器解析器（支持 Java 与 Kotlin）。
 */
open class SpringMvcEndpointScanner : FrameworkEndpointScanner {

    override val frameworkName: String = "Spring MVC"

    protected open val mappingAnnotations = mapOf(
        "org.springframework.web.bind.annotation.GetMapping" to HttpMethodType.GET,
        "org.springframework.web.bind.annotation.PostMapping" to HttpMethodType.POST,
        "org.springframework.web.bind.annotation.PutMapping" to HttpMethodType.PUT,
        "org.springframework.web.bind.annotation.DeleteMapping" to HttpMethodType.DELETE,
        "org.springframework.web.bind.annotation.PatchMapping" to HttpMethodType.PATCH,
        "org.springframework.web.bind.annotation.RequestMapping" to null
    )

    override fun supports(uMethod: UMethod): Boolean {
        val uClass = uMethod.getContainingUClass() ?: return false
        if (!isSpringControllerClass(uClass)) return false
        return findMappingAnnotation(uMethod) != null
    }

    override fun quickSummary(uMethod: UMethod): EndpointQuickSummary? {
        val uClass = uMethod.getContainingUClass() ?: return null
        if (!isSpringControllerClass(uClass)) return null
        val (ann, defaultMethod) = findMappingAnnotation(uMethod) ?: return null
        val httpMethod = defaultMethod ?: extractMethodFromRequestMapping(ann) ?: HttpMethodType.GET
        val classPath = extractClassBasePath(uClass)
        val methodPath = extractAnnotationPath(ann)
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
            applyBaseConfigToModel(model, baseCfg)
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
        val classQName = uClass.qualifiedName ?: uClass.name ?: "Controller"
        val moduleName = uMethod.sourcePsi?.let { ModuleUtilCore.findModuleForPsiElement(it)?.name }.orEmpty()
        val pending = uMethod.sourcePsi?.let { ProjectPortDetector.detectPsiPhase(it, forceRefresh) }

        val endpointId = "${frameworkName}:$classQName#${uMethod.name}"
        val model = ApiEndpointModel(
            endpointId = endpointId,
            title = "${summary.method.name} ${summary.path}",
            framework = frameworkName,
            sourceFile = sourceFile,
            classQualifiedName = classQName,
            methodName = uMethod.name,
            moduleName = moduleName,
            method = summary.method,
            url = "{{baseUrl}}${summary.path}"
        )
        pending?.immediateConfig?.let { applyBaseConfigToModel(model, it) }
        parseParameters(uMethod, model)
        return model to pending
    }

    protected fun applyBaseConfigToModel(model: ApiEndpointModel, baseCfg: ServerBaseConfig) {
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

    protected open fun isSpringControllerClass(uClass: UClass): Boolean {
        if (hasControllerAnnotation(uClass)) return true
        // 兼容 Controller 继承接口或父类定义注解的场景（仅检查直接声明的继承引用，避免解析 Object 触发非项目类加载）
        val psiClass = uClass.javaPsi
        return psiClass.extendsListTypes.any { it.resolve()?.let { sup -> hasControllerAnnotationOnPsi(sup) } == true } ||
            psiClass.implementsListTypes.any { it.resolve()?.let { sup -> hasControllerAnnotationOnPsi(sup) } == true }
    }

    private fun hasControllerAnnotation(uClass: UClass): Boolean {
        return PsiTypePayloadResolver.findAnnotationRecursive(uClass, "org.springframework.web.bind.annotation.RestController") != null ||
            PsiTypePayloadResolver.findAnnotationRecursive(uClass, "org.springframework.stereotype.Controller") != null ||
            PsiTypePayloadResolver.findAnnotationRecursive(uClass, "org.springframework.web.bind.annotation.RequestMapping") != null
    }

    private fun hasControllerAnnotationOnPsi(psiClass: PsiClass): Boolean {
        return psiClass.hasAnnotation("org.springframework.web.bind.annotation.RestController") ||
            psiClass.hasAnnotation("org.springframework.stereotype.Controller") ||
            psiClass.hasAnnotation("org.springframework.web.bind.annotation.RequestMapping")
    }

    private fun findMappingAnnotation(uMethod: UMethod): Pair<UAnnotation, HttpMethodType?>? {
        for ((fqName, fixedMethod) in mappingAnnotations) {
            val ann = PsiTypePayloadResolver.findAnnotationRecursive(uMethod, fqName)
            if (ann != null) return ann to fixedMethod
        }
        return null
    }

    protected fun extractMethodFromRequestMapping(ann: UAnnotation): HttpMethodType? {
        val rawText = ann.findDeclaredAttributeValue("method")?.sourcePsi?.text.orEmpty()
        return when {
            rawText.contains("POST", ignoreCase = true) -> HttpMethodType.POST
            rawText.contains("PUT", ignoreCase = true) -> HttpMethodType.PUT
            rawText.contains("DELETE", ignoreCase = true) -> HttpMethodType.DELETE
            rawText.contains("PATCH", ignoreCase = true) -> HttpMethodType.PATCH
            rawText.contains("GET", ignoreCase = true) -> HttpMethodType.GET
            else -> null
        }
    }

    protected open fun extractClassBasePath(uClass: UClass): String {
        val ann = PsiTypePayloadResolver.findAnnotationRecursive(uClass, "org.springframework.web.bind.annotation.RequestMapping")
        if (ann != null) return extractAnnotationPath(ann)
        val superWithMapping = uClass.javaPsi.supers.firstNotNullOfOrNull { superCls ->
            superCls.getAnnotation("org.springframework.web.bind.annotation.RequestMapping")
        }
        if (superWithMapping != null) {
            return PsiTypePayloadResolver.readPsiAnnotationString(superWithMapping, "value")
                ?: PsiTypePayloadResolver.readPsiAnnotationString(superWithMapping, "path")
                ?: ""
        }
        return ""
    }

    protected fun extractAnnotationPath(ann: UAnnotation): String {
        val paths = PsiTypePayloadResolver.getAnnotationStringListAttr(ann, "value", "path")
        return paths.firstOrNull().orEmpty()
    }

    protected open fun parseParameters(uMethod: UMethod, model: ApiEndpointModel) {
        var hasJsonBody = false
        var hasMultipart = false

        for (uParam in uMethod.uastParameters) {
            val psiParam = uParam.javaPsi as? com.intellij.psi.PsiParameter ?: continue
            val psiType = uParam.type
            if (PsiTypePayloadResolver.isIgnoredFrameworkParamType(psiType)) continue

            val paramName = uParam.name
            val typeName = psiType.presentableText
            val desc = PsiTypePayloadResolver.extractFieldDescription(psiParam)

            val pathVarAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.springframework.web.bind.annotation.PathVariable")
            if (pathVarAnn != null) {
                val pName = PsiTypePayloadResolver.getAnnotationStringAttr(pathVarAnn, "value", "name") ?: paramName
                val req = PsiTypePayloadResolver.getAnnotationBooleanAttr(pathVarAnn, "required") ?: true
                model.pathParams.add(
                    ParamItem(
                        name = pName,
                        value = "",
                        javaType = typeName,
                        required = req,
                        description = desc.ifBlank { "@PathVariable" },
                        location = ParamLocation.PATH
                    )
                )
                continue
            }

            val headerAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.springframework.web.bind.annotation.RequestHeader")
            if (headerAnn != null) {
                val hName = PsiTypePayloadResolver.getAnnotationStringAttr(headerAnn, "value", "name") ?: paramName
                val defVal = PsiTypePayloadResolver.getAnnotationStringAttr(headerAnn, "defaultValue") ?: ""
                model.headers.add(
                    HeaderItem(
                        name = hName,
                        value = defVal,
                        description = desc.ifBlank { "@RequestHeader" }
                    )
                )
                continue
            }

            val cookieAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.springframework.web.bind.annotation.CookieValue")
            if (cookieAnn != null) {
                val cName = PsiTypePayloadResolver.getAnnotationStringAttr(cookieAnn, "value", "name") ?: paramName
                model.headers.add(
                    HeaderItem(
                        enabled = false,
                        name = "Cookie",
                        value = "$cName=",
                        description = "@CookieValue($cName)"
                    )
                )
                continue
            }

            val requestBodyAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.springframework.web.bind.annotation.RequestBody")
            if (requestBodyAnn != null) {
                hasJsonBody = true
                model.bodyMode = BodyMode.JSON
                model.jsonBody = PsiTypePayloadResolver.buildPrettyJsonExample(psiType)
                continue
            }

            val requestPartAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.springframework.web.bind.annotation.RequestPart")
            if (requestPartAnn != null || PsiTypePayloadResolver.isMultipartFileType(psiType)) {
                hasMultipart = true
                model.bodyMode = BodyMode.FORM_DATA
                val partName = PsiTypePayloadResolver.getAnnotationStringAttr(requestPartAnn, "value", "name") ?: paramName
                val isFile = PsiTypePayloadResolver.isMultipartFileType(psiType)
                model.formData.add(
                    FormFieldItem(
                        name = partName,
                        fieldType = if (isFile) FormFieldType.FILE else FormFieldType.TEXT,
                        value = if (isFile) "" else PsiTypePayloadResolver.buildPrettyJsonExample(psiType),
                        description = if (isFile) "MultipartFile 上传字段" else "@RequestPart"
                    )
                )
                continue
            }

            val reqParamAnn = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "org.springframework.web.bind.annotation.RequestParam")
            if (reqParamAnn != null) {
                val qName = PsiTypePayloadResolver.getAnnotationStringAttr(reqParamAnn, "value", "name") ?: paramName
                val defVal = PsiTypePayloadResolver.getAnnotationStringAttr(reqParamAnn, "defaultValue") ?: ""
                val req = PsiTypePayloadResolver.getAnnotationBooleanAttr(reqParamAnn, "required") ?: true
                model.queryParams.add(
                    ParamItem(
                        name = qName,
                        value = cleanDefaultValue(defVal),
                        javaType = typeName,
                        required = req,
                        description = desc.ifBlank { "@RequestParam" },
                        location = ParamLocation.QUERY
                    )
                )
                continue
            }

            // 无注解参数：标量直接作为 Query，普通 POJO 拆解平铺为 Query 参数
            if (PsiTypePayloadResolver.isSimpleOrScalarType(psiType)) {
                model.queryParams.add(
                    ParamItem(
                        name = paramName,
                        value = "",
                        javaType = typeName,
                        required = PsiTypePayloadResolver.hasAnyRequiredAnnotation(psiParam),
                        description = desc,
                        location = ParamLocation.QUERY
                    )
                )
            } else {
                val fields = PsiTypePayloadResolver.flattenPojoFields(psiType)
                for (f in fields) {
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
            // 将普通 Query 参数补充保留在 queryParams，仅设置 Content-Type 提示
            ensureHeader(model, "Content-Type", "multipart/form-data", "自动推导 (Multipart)")
        } else if (hasJsonBody) {
            ensureHeader(model, "Content-Type", "application/json", "自动推导 (@RequestBody)")
        }
    }

    protected fun ensureHeader(model: ApiEndpointModel, name: String, value: String, desc: String) {
        if (model.headers.none { it.name.equals(name, ignoreCase = true) }) {
            model.headers.add(HeaderItem(name = name, value = value, description = desc))
        }
    }

    protected fun cleanDefaultValue(raw: String): String {
        // Spring ValueConstants.DEFAULT_NONE 常量占位过滤
        if (raw.contains("\\n\\t\\t") || raw.contains("DEFAULT_NONE")) return ""
        return raw
    }
}
