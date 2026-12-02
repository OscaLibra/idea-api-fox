package com.apifox.idea.parser.spring

import com.apifox.idea.model.ApiEndpointModel
import com.apifox.idea.model.EndpointQuickSummary
import com.apifox.idea.model.HttpMethodType
import com.apifox.idea.model.ParamItem
import com.apifox.idea.model.ParamLocation
import com.apifox.idea.model.UrlOriginType
import com.apifox.idea.parser.type.PendingEndpointDetection
import com.apifox.idea.parser.type.PsiTypePayloadResolver
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.getContainingUClass

/**
 * Spring Cloud OpenFeign 接口解析器：
 * 支持 @FeignClient(name/value/url/path) 与 Spring MVC 注解及 @SpringQueryMap。
 */
class OpenFeignEndpointScanner : SpringMvcEndpointScanner() {

    override val frameworkName: String = "OpenFeign"

    private val feignAnnotations = listOf(
        "org.springframework.cloud.openfeign.FeignClient",
        "org.springframework.cloud.netflix.feign.FeignClient"
    )

    override fun isSpringControllerClass(uClass: UClass): Boolean {
        return findFeignClientAnnotation(uClass) != null
    }

    override fun quickSummary(uMethod: UMethod): EndpointQuickSummary? {
        val uClass = uMethod.getContainingUClass() ?: return null
        val feignAnn = findFeignClientAnnotation(uClass) ?: return null

        // 查找标准 Spring 映射或 Feign @RequestLine
        val requestLine = PsiTypePayloadResolver.findAnnotationRecursive(uMethod, "feign.RequestLine")
        if (requestLine != null) {
            val lineText = PsiTypePayloadResolver.getAnnotationStringAttr(requestLine, "value").orEmpty().trim()
            val parts = lineText.split(Regex("\\s+"), limit = 2)
            val method = HttpMethodType.fromString(parts.getOrNull(0))
            val mPath = parts.getOrNull(1).orEmpty()
            val basePath = PsiTypePayloadResolver.getAnnotationStringAttr(feignAnn, "path").orEmpty()
            val fullPath = PsiTypePayloadResolver.joinUrlPaths(basePath, mPath)
            return EndpointQuickSummary(frameworkName, method, fullPath, "${method.name} $fullPath")
        }

        return super.quickSummary(uMethod)
    }

    override fun parsePsiPhase(
        uMethod: UMethod,
        project: Project,
        forceRefresh: Boolean
    ): Pair<ApiEndpointModel, PendingEndpointDetection?>? {
        return parse(uMethod, project, forceRefresh)?.let { it to null }
    }

    override fun parse(uMethod: UMethod, project: Project, forceRefresh: Boolean): ApiEndpointModel? {
        val summary = quickSummary(uMethod) ?: return null
        val uClass = uMethod.getContainingUClass() ?: return null
        val feignAnn = findFeignClientAnnotation(uClass) ?: return null

        val rawUrl = PsiTypePayloadResolver.getAnnotationStringAttr(feignAnn, "url").orEmpty().trim()
        val serviceName = PsiTypePayloadResolver.getAnnotationStringAttr(feignAnn, "name", "value")
            ?.takeIf { it.isNotBlank() } ?: "feign-service"
        val hostPrefix = if (rawUrl.isNotEmpty()) rawUrl.trimEnd('/') else "{{$serviceName}}"

        val sourceFile = uMethod.sourcePsi?.containingFile?.name ?: ""
        val classQName = uClass.qualifiedName ?: uClass.name ?: "FeignClient"
        val moduleName = uMethod.sourcePsi?.let { ModuleUtilCore.findModuleForPsiElement(it)?.name }.orEmpty()
        val model = ApiEndpointModel(
            endpointId = "$frameworkName:$classQName#${uMethod.name}",
            title = "${summary.method.name} ${summary.path}",
            framework = frameworkName,
            sourceFile = sourceFile,
            classQualifiedName = classQName,
            methodName = uMethod.name,
            moduleName = moduleName,
            method = summary.method,
            url = "$hostPrefix${summary.path}",
            originType = UrlOriginType.OPEN_FEIGN,
            originSourceName = if (rawUrl.isNotEmpty()) rawUrl else "{{$serviceName}}",
            originDetailTooltip = "OpenFeign 客户端声明服务: $serviceName",
            detectedContextPath = PsiTypePayloadResolver.getAnnotationStringAttr(feignAnn, "path").orEmpty()
        )

        parseParameters(uMethod, model)
        return model
    }

    override fun extractClassBasePath(uClass: UClass): String {
        val feignAnn = findFeignClientAnnotation(uClass)
        val feignPath = PsiTypePayloadResolver.getAnnotationStringAttr(feignAnn, "path").orEmpty()
        val reqMapping = super.extractClassBasePath(uClass)
        return PsiTypePayloadResolver.joinUrlPaths(feignPath, reqMapping).let { if (it == "/") "" else it }
    }

    override fun parseParameters(uMethod: UMethod, model: ApiEndpointModel) {
        // 先处理 Feign @SpringQueryMap 与 feign.Param
        val handledIndices = mutableSetOf<Int>()
        uMethod.uastParameters.forEachIndexed { idx, uParam ->
            val queryMapAnn = PsiTypePayloadResolver.findAnnotationRecursive(
                uParam,
                "org.springframework.cloud.openfeign.SpringQueryMap"
            )
            if (queryMapAnn != null) {
                handledIndices.add(idx)
                for (f in PsiTypePayloadResolver.flattenPojoFields(uParam.type)) {
                    model.queryParams.add(
                        ParamItem(
                            name = f.name,
                            value = f.defaultValue,
                            javaType = f.javaType,
                            required = f.required,
                            description = f.description.ifBlank { "@SpringQueryMap" },
                            location = ParamLocation.QUERY
                        )
                    )
                }
            } else {
                val feignParam = PsiTypePayloadResolver.findAnnotationRecursive(uParam, "feign.Param")
                if (feignParam != null) {
                    handledIndices.add(idx)
                    val name = PsiTypePayloadResolver.getAnnotationStringAttr(feignParam, "value") ?: uParam.name
                    val isPath = model.url.contains("{$name}")
                    val item = ParamItem(
                        name = name,
                        value = "",
                        javaType = uParam.type.presentableText,
                        required = isPath,
                        description = "feign.@Param",
                        location = if (isPath) ParamLocation.PATH else ParamLocation.QUERY
                    )
                    if (isPath) model.pathParams.add(item) else model.queryParams.add(item)
                }
            }
        }
        if (handledIndices.size < uMethod.uastParameters.size) {
            super.parseParameters(uMethod, model)
            // 剔除已经被 @SpringQueryMap 重复平铺的参数（若父类已平铺，则按名称去重）
            val seenQuery = linkedSetOf<String>()
            val deduped = model.queryParams.filter { seenQuery.add(it.name) }
            model.queryParams.clear()
            model.queryParams.addAll(deduped)
        }
    }

    private fun findFeignClientAnnotation(uClass: UClass) =
        feignAnnotations.firstNotNullOfOrNull { fq ->
            PsiTypePayloadResolver.findAnnotationRecursive(uClass, fq)
        }
}
