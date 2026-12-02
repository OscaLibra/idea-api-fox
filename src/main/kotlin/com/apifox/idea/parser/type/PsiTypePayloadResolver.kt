package com.apifox.idea.parser.type

import com.google.gson.GsonBuilder
import com.intellij.psi.*
import com.intellij.psi.javadoc.PsiDocComment
import com.intellij.psi.util.PsiUtil
import org.jetbrains.uast.*

/**
 * PSI / UAST 静态类型与通用注解辅助工具：
 * 1. 兼容 Java 与 Kotlin 注解值读取
 * 2. 基于 PsiSubstitutor 展开深层泛型（如 Result<Page<OrderDTO>>）
 * 3. 通过访问栈 + 最大深度限制防循环引用栈溢出
 * 4. 兼容 JDK 1.8 (javax.*) 与 JDK 17/21 (jakarta.*)
 */
object PsiTypePayloadResolver {

    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    private val PRIMITIVE_DEFAULTS = mapOf(
        "boolean" to false,
        "java.lang.Boolean" to false,
        "byte" to 0,
        "java.lang.Byte" to 0,
        "short" to 0,
        "java.lang.Short" to 0,
        "int" to 1,
        "java.lang.Integer" to 1,
        "long" to 1L,
        "java.lang.Long" to 1L,
        "float" to 1.0,
        "java.lang.Float" to 1.0,
        "double" to 1.0,
        "java.lang.Double" to 1.0,
        "char" to "a",
        "java.lang.Character" to "a",
        "java.lang.String" to "",
        "java.lang.CharSequence" to "",
        "java.math.BigDecimal" to 0.00,
        "java.math.BigInteger" to 0
    )

    private val DATE_TYPES = setOf(
        "java.util.Date",
        "java.sql.Date",
        "java.sql.Timestamp",
        "java.time.LocalDate",
        "java.time.LocalDateTime",
        "java.time.Instant",
        "java.time.ZonedDateTime",
        "java.time.OffsetDateTime"
    )

    private val COLLECTION_TYPES = setOf(
        "java.util.List",
        "java.util.ArrayList",
        "java.util.LinkedList",
        "java.util.Set",
        "java.util.HashSet",
        "java.util.LinkedHashSet",
        "java.util.Collection",
        "java.lang.Iterable"
    )

    private val MAP_TYPES = setOf(
        "java.util.Map",
        "java.util.HashMap",
        "java.util.LinkedHashMap",
        "java.util.TreeMap",
        "java.util.concurrent.ConcurrentHashMap"
    )

    private val MULTIPART_TYPES = setOf(
        "org.springframework.web.multipart.MultipartFile",
        "org.noear.solon.core.handle.UploadedFile",
        "javax.servlet.http.Part",
        "jakarta.servlet.http.Part",
        "jakarta.ws.rs.core.EntityPart",
        "org.apache.cxf.jaxrs.ext.multipart.Attachment",
        "org.glassfish.jersey.media.multipart.FormDataBodyPart"
    )

    private val REQUIRED_ANNOTATIONS = setOf(
        "javax.validation.constraints.NotNull",
        "javax.validation.constraints.NotBlank",
        "javax.validation.constraints.NotEmpty",
        "jakarta.validation.constraints.NotNull",
        "jakarta.validation.constraints.NotBlank",
        "jakarta.validation.constraints.NotEmpty"
    )

    private val FRAMEWORK_IGNORE_TYPES = setOf(
        "javax.servlet.http.HttpServletRequest",
        "javax.servlet.http.HttpServletResponse",
        "javax.servlet.http.HttpSession",
        "jakarta.servlet.http.HttpServletRequest",
        "jakarta.servlet.http.HttpServletResponse",
        "jakarta.servlet.http.HttpSession",
        "org.springframework.ui.Model",
        "org.springframework.ui.ModelMap",
        "org.springframework.validation.BindingResult",
        "org.springframework.validation.Errors",
        "org.noear.solon.core.handle.Context",
        "javax.ws.rs.core.UriInfo",
        "javax.ws.rs.core.HttpHeaders",
        "javax.ws.rs.core.SecurityContext",
        "jakarta.ws.rs.core.UriInfo",
        "jakarta.ws.rs.core.HttpHeaders",
        "jakarta.ws.rs.core.SecurityContext",
        "java.security.Principal"
    )

    fun isIgnoredFrameworkParamType(psiType: PsiType): Boolean {
        val resolved = PsiUtil.resolveClassInType(psiType)
        val qName = resolved?.qualifiedName ?: psiType.canonicalText
        return FRAMEWORK_IGNORE_TYPES.contains(qName)
    }

    fun isSimpleOrScalarType(psiType: PsiType): Boolean {
        if (psiType is PsiPrimitiveType) return true
        val resolved = PsiUtil.resolveClassInType(psiType)
        val qName = resolved?.qualifiedName ?: psiType.canonicalText
        if (PRIMITIVE_DEFAULTS.containsKey(qName) || DATE_TYPES.contains(qName) || resolved?.isEnum == true) return true
        if (qName == "String" || qName == "java.lang.String") return true
        if (psiType is PsiArrayType) return isSimpleOrScalarType(psiType.componentType)
        if (COLLECTION_TYPES.contains(qName) && psiType is PsiClassType) {
            val inner = psiType.parameters.firstOrNull() ?: return true
            return isSimpleOrScalarType(inner)
        }
        return false
    }

    fun isMultipartFileType(psiType: PsiType): Boolean {
        return when (psiType) {
            is PsiArrayType -> isMultipartFileType(psiType.componentType)
            is PsiClassType -> {
                val resolved = psiType.resolve()
                val qName = resolved?.qualifiedName ?: psiType.canonicalText
                if (MULTIPART_TYPES.contains(qName)) return true
                if (COLLECTION_TYPES.contains(qName)) {
                    return psiType.parameters.any { isMultipartFileType(it) }
                }
                false
            }
            else -> false
        }
    }

    fun buildPrettyJsonExample(psiType: PsiType): String {
        val sample = buildSampleValue(psiType, PsiSubstitutor.EMPTY, mutableSetOf(), 0)
        return when (sample) {
            is Map<*, *>, is List<*> -> gson.toJson(sample)
            is String -> "\"$sample\""
            else -> sample?.toString() ?: "{}"
        }
    }

    data class FlatFieldDescriptor(
        val name: String,
        val javaType: String,
        val defaultValue: String,
        val required: Boolean,
        val description: String
    )

    /**
     * 展开 POJO 字段用于 Query 平铺参数或 JAX-RS @BeanParam 拆解。
     */
    fun flattenPojoFields(psiType: PsiType): List<FlatFieldDescriptor> {
        val resolveResult = (psiType as? PsiClassType)?.resolveGenerics() ?: return emptyList()
        val psiClass = resolveResult.element ?: return emptyList()
        val substitutor = resolveResult.substitutor
        val result = mutableListOf<FlatFieldDescriptor>()

        for (field in psiClass.allFields) {
            if (field.hasModifierProperty(PsiModifier.STATIC) ||
                field.hasModifierProperty(PsiModifier.TRANSIENT) ||
                field.name.startsWith("$")
            ) continue
            val fieldType = substitutor.substitute(field.type)
            val jsonName = extractFieldAliasName(field)
            val defaultVal = scalarSampleString(fieldType)
            val required = hasAnyRequiredAnnotation(field)
            val desc = extractFieldDescription(field)
            result.add(
                FlatFieldDescriptor(
                    name = jsonName,
                    javaType = fieldType.presentableText,
                    defaultValue = defaultVal,
                    required = required,
                    description = desc
                )
            )
        }
        return result
    }

    private fun buildSampleValue(
        psiType: PsiType,
        substitutor: PsiSubstitutor,
        visitedClasses: MutableSet<String>,
        depth: Int
    ): Any? {
        if (depth >= 5) return emptyMap<String, Any>()

        val effectiveType = substitutor.substitute(psiType)

        if (effectiveType is PsiPrimitiveType) {
            return PRIMITIVE_DEFAULTS[effectiveType.canonicalText] ?: 0
        }
        if (effectiveType is PsiArrayType) {
            return listOf(buildSampleValue(effectiveType.componentType, PsiSubstitutor.EMPTY, visitedClasses, depth + 1))
        }
        if (effectiveType !is PsiClassType) return ""

        val resolveResult = effectiveType.resolveGenerics()
        val psiClass = resolveResult.element ?: return emptyMap<String, Any>()
        val nextSubstitutor = resolveResult.substitutor
        val qName = psiClass.qualifiedName ?: effectiveType.canonicalText

        PRIMITIVE_DEFAULTS[qName]?.let { return it }
        if (DATE_TYPES.contains(qName)) {
            return if (qName.endsWith("LocalDate")) "2026-11-30" else "2026-11-30 12:00:00"
        }
        if (psiClass.isEnum) {
            val firstConst = psiClass.fields.firstOrNull { it is PsiEnumConstant }?.name
            return firstConst ?: "ENUM_VALUE"
        }
        if (COLLECTION_TYPES.contains(qName) || isAssignableToCollection(psiClass)) {
            val itemType = effectiveType.parameters.firstOrNull()
            return if (itemType != null) {
                listOf(buildSampleValue(itemType, nextSubstitutor, visitedClasses, depth + 1))
            } else {
                emptyList<Any>()
            }
        }
        if (MAP_TYPES.contains(qName)) {
            val valType = effectiveType.parameters.getOrNull(1)
            val sampleVal = if (valType != null) {
                buildSampleValue(valType, nextSubstitutor, visitedClasses, depth + 1)
            } else {
                "value"
            }
            return mapOf("key" to (sampleVal ?: "value"))
        }
        if (qName == "java.lang.Object") {
            return emptyMap<String, Any>()
        }

        // 防自引用树形实体（如 DeptVO.children）死循环
        if (!visitedClasses.add(qName)) {
            return emptyMap<String, Any>()
        }

        return try {
            val map = linkedMapOf<String, Any?>()
            for (field in psiClass.allFields) {
                if (field.hasModifierProperty(PsiModifier.STATIC) ||
                    field.hasModifierProperty(PsiModifier.TRANSIENT) ||
                    field.name.startsWith("$")
                ) continue
                if (hasJsonIgnore(field)) continue

                val fieldName = extractFieldAliasName(field)
                val fieldVal = buildSampleValue(field.type, nextSubstitutor, visitedClasses, depth + 1)
                map[fieldName] = fieldVal
            }
            map
        } finally {
            visitedClasses.remove(qName)
        }
    }

    private fun isAssignableToCollection(psiClass: PsiClass): Boolean {
        if (COLLECTION_TYPES.contains(psiClass.qualifiedName)) return true
        return psiClass.supers.any { COLLECTION_TYPES.contains(it.qualifiedName) }
    }

    private fun scalarSampleString(psiType: PsiType): String {
        val sample = buildSampleValue(psiType, PsiSubstitutor.EMPTY, mutableSetOf(), 0)
        return when (sample) {
            null -> ""
            is Map<*, *>, is List<*> -> ""
            else -> sample.toString()
        }
    }

    fun hasAnyRequiredAnnotation(owner: PsiModifierListOwner): Boolean {
        return REQUIRED_ANNOTATIONS.any { owner.hasAnnotation(it) }
    }

    fun extractFieldAliasName(field: PsiField): String {
        val jackson = field.getAnnotation("com.fasterxml.jackson.annotation.JsonProperty")
        if (jackson != null) {
            val v = readPsiAnnotationString(jackson, "value")
            if (!v.isNullOrBlank()) return v
        }
        val gsonAnn = field.getAnnotation("com.google.gson.annotations.SerializedName")
        if (gsonAnn != null) {
            val v = readPsiAnnotationString(gsonAnn, "value")
            if (!v.isNullOrBlank()) return v
        }
        return field.name
    }

    private fun hasJsonIgnore(field: PsiField): Boolean {
        return field.hasAnnotation("com.fasterxml.jackson.annotation.JsonIgnore")
    }

    fun extractFieldDescription(element: PsiElement): String {
        if (element is PsiModifierListOwner) {
            val schemaAnn = element.getAnnotation("io.swagger.v3.oas.annotations.media.Schema")
            val schemaDesc = schemaAnn?.let {
                readPsiAnnotationString(it, "description")?.ifBlank { readPsiAnnotationString(it, "title") }
            }
            if (!schemaDesc.isNullOrBlank()) return schemaDesc

            val swagger2 = element.getAnnotation("io.swagger.annotations.ApiModelProperty")
            val swDesc = swagger2?.let {
                readPsiAnnotationString(it, "value")?.ifBlank { readPsiAnnotationString(it, "notes") }
            }
            if (!swDesc.isNullOrBlank()) return swDesc
        }

        if (element is PsiDocCommentOwner) {
            val doc = element.docComment
            if (doc != null) return extractJavadocSummary(doc)
        }
        return ""
    }

    fun extractJavadocSummary(doc: PsiDocComment): String {
        return doc.descriptionElements
            .joinToString(" ") { it.text.trim() }
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
    }

    fun readPsiAnnotationString(ann: PsiAnnotation, attrName: String): String? {
        val value = ann.findAttributeValue(attrName) ?: return null
        return extractStringFromPsiValue(value)
    }

    private fun extractStringFromPsiValue(value: PsiAnnotationMemberValue): String? {
        return when (value) {
            is PsiLiteralExpression -> value.value?.toString()
            is PsiArrayInitializerMemberValue -> value.initializers.firstOrNull()?.let { extractStringFromPsiValue(it) }
            else -> {
                val raw = value.text.trim()
                if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
                    raw.substring(1, raw.length - 1)
                } else {
                    null
                }
            }
        }
    }

    // ==================== UAST 通用注解读取工具（兼容 Java 与 Kotlin） ====================

    fun findAnnotationRecursive(uAnnotated: UAnnotated, fqName: String): UAnnotation? {
        uAnnotated.findAnnotation(fqName)?.let { return it }
        val psiOwner = uAnnotated.sourcePsi as? PsiModifierListOwner
        psiOwner?.getAnnotation(fqName)?.let { psiAnn ->
            return psiAnn.toUElement(UAnnotation::class.java)
        }
        return null
    }

    fun getAnnotationStringAttr(ann: UAnnotation?, vararg attrNames: String): String? {
        if (ann == null) return null
        for (attr in attrNames) {
            val expr = ann.findDeclaredAttributeValue(attr) ?: ann.findAttributeValue(attr) ?: continue
            val evaluated = expr.evaluateString()
            if (!evaluated.isNullOrBlank()) return evaluated
            val raw = expr.sourcePsi?.text?.trim()?.trim('"')
            if (!raw.isNullOrBlank() && raw != "{}") return raw
        }
        return null
    }

    fun getAnnotationStringListAttr(ann: UAnnotation?, vararg attrNames: String): List<String> {
        if (ann == null) return emptyList()
        for (attr in attrNames) {
            val expr = ann.findDeclaredAttributeValue(attr) ?: ann.findAttributeValue(attr) ?: continue
            val single = expr.evaluateString()
            if (single != null) return listOf(single)

            val list = extractStringsFromUExpression(expr)
            if (list.isNotEmpty()) return list
        }
        return emptyList()
    }

    private fun extractStringsFromUExpression(expr: UExpression): List<String> {
        if (expr is UCallExpression) {
            return expr.valueArguments.mapNotNull { it.evaluateString() }
        }
        val raw = expr.sourcePsi?.text?.trim().orEmpty()
        if (raw.startsWith("{") && raw.endsWith("}") || raw.startsWith("[") && raw.endsWith("]")) {
            return Regex("\"([^\"]*)\"").findAll(raw).map { it.groupValues[1] }.toList()
        }
        return emptyList()
    }

    fun getAnnotationBooleanAttr(ann: UAnnotation?, attrName: String): Boolean? {
        if (ann == null) return null
        val expr = ann.findDeclaredAttributeValue(attrName) ?: return null
        val evaluated = expr.evaluate()
        if (evaluated is Boolean) return evaluated
        return expr.sourcePsi?.text?.trim()?.toBooleanStrictOrNull()
    }

    fun joinUrlPaths(vararg segments: String?): String {
        val cleaned = segments.mapNotNull { seg ->
            val t = seg?.trim()?.trim('/')
            if (t.isNullOrEmpty()) null else t
        }
        return if (cleaned.isEmpty()) "/" else "/" + cleaned.joinToString("/")
    }
}
