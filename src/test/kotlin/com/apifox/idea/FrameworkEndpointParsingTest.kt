package com.apifox.idea

import com.apifox.idea.model.BodyMode
import com.apifox.idea.model.FormFieldType
import com.apifox.idea.model.HttpMethodType
import com.apifox.idea.model.UrlOriginType
import com.apifox.idea.parser.spi.FrameworkEndpointDispatcher
import com.apifox.idea.parser.type.DetectedRuntimeServer
import com.apifox.idea.parser.type.RuntimeServerRegistry
import com.intellij.psi.PsiClassOwner
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import org.jetbrains.uast.UFile
import org.jetbrains.uast.toUElement

/**
 * 基于 IntelliJ LightJavaCodeInsightFixtureTestCase 验证四大框架静态 PSI 解析、
 * 嵌套泛型展开、循环引用防栈溢出及 JDK 1.8 javax.* 兼容。
 */
class FrameworkEndpointParsingTest : LightJavaCodeInsightFixtureTestCase() {

    override fun setUp() {
        super.setUp()
        // 允许测试夹具中 UAST 解析引用到沙箱插件目录下的 groovy jar，避免 VfsRootAccessNotAllowedError
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(
            testRootDisposable,
            java.io.File("D:/antigravity-project/idea-api-fox/.intellijPlatform").absolutePath
        )
        // 注入最小化跨框架桩注解与类型，保证纯离线轻量测试夹具可独立解析全限定类名
        myFixture.addClass("package org.springframework.stereotype; public @interface Controller {}")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface RestController {}")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface RequestMapping { String[] value() default {}; }")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface GetMapping { String[] value() default {}; }")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface PostMapping { String[] value() default {}; }")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface RequestBody {}")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface RequestParam { String value() default \"\"; boolean required() default true; String defaultValue() default \"\"; }")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface PathVariable { String value() default \"\"; }")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface RequestHeader { String value() default \"\"; }")
        myFixture.addClass("package org.springframework.web.bind.annotation; public @interface RequestPart { String value() default \"\"; }")
        myFixture.addClass("package org.springframework.web.multipart; public interface MultipartFile {}")
        myFixture.addClass("package org.springframework.cloud.openfeign; public @interface FeignClient { String name() default \"\"; String path() default \"\"; String url() default \"\"; }")

        myFixture.addClass("package javax.ws.rs; public @interface Path { String value(); }")
        myFixture.addClass("package javax.ws.rs; public @interface PUT {}")
        myFixture.addClass("package javax.ws.rs; public @interface PathParam { String value(); }")
        myFixture.addClass("package javax.ws.rs; public @interface QueryParam { String value(); }")
        myFixture.addClass("package javax.ws.rs; public @interface HeaderParam { String value(); }")

        myFixture.addClass("package org.noear.solon.annotation; public @interface Controller {}")
        myFixture.addClass("package org.noear.solon.annotation; public @interface Post {}")
        myFixture.addClass("package org.noear.solon.annotation; public @interface Mapping { String value() default \"\"; }")
        myFixture.addClass("package org.noear.solon.annotation; public @interface Param { String value() default \"\"; }")
        myFixture.addClass("package org.noear.solon.core.handle; public class UploadedFile {}")
    }

    fun testSpringBootNestedGenericAndCyclicDtoNoStackOverflow() {
        myFixture.addClass(
            """
            package demo;
            import java.util.List;
            public class TreeNode {
                public String label;
                public List<TreeNode> children;
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package demo;
            public class PageReq<T> {
                public int pageNo;
                public T condition;
            }
            """.trimIndent()
        )
        val psiFile = myFixture.configureByText(
            "OrderController.java",
            """
            package demo;
            import org.springframework.web.bind.annotation.*;
            import org.springframework.web.multipart.MultipartFile;

            @RestController
            @RequestMapping("/api/v1")
            public class OrderController {
                @PostMapping("/orders")
                public String create(
                        @RequestHeader("X-Tenant") String tenant,
                        @RequestParam(value = "dryRun", defaultValue = "false") boolean dryRun,
                        @RequestBody PageReq<TreeNode> req) {
                    return "ok";
                }

                @PostMapping("/upload")
                public String upload(@RequestPart("contract") MultipartFile file, @RequestParam("orderNo") String orderNo) {
                    return "ok";
                }
            }
            """.trimIndent()
        ) as PsiClassOwner

        val uFile = psiFile.toUElement(UFile::class.java)!!
        val uClass = uFile.classes.first()
        val createMethod = uClass.methods[0]
        val model = FrameworkEndpointDispatcher.parse(createMethod, project)!!

        assertEquals("Spring MVC", model.framework)
        assertEquals(HttpMethodType.POST, model.method)
        assertEquals("{{baseUrl}}/api/v1/orders", model.url)
        assertEquals(BodyMode.JSON, model.bodyMode)
        assertTrue(model.jsonBody.contains("\"pageNo\""))
        assertTrue(model.jsonBody.contains("\"label\""))
        assertTrue(model.jsonBody.contains("\"children\""))
        assertTrue(model.headers.any { it.name == "X-Tenant" })
        assertEquals("dryRun", model.queryParams.first().name)
        assertEquals("false", model.queryParams.first().value)

        val uploadMethod = uClass.methods[1]
        val uploadModel = FrameworkEndpointDispatcher.parse(uploadMethod, project)!!
        assertEquals(BodyMode.FORM_DATA, uploadModel.bodyMode)
        assertEquals("contract", uploadModel.formData.first().name)
        assertEquals(FormFieldType.FILE, uploadModel.formData.first().fieldType)
    }

    fun testOpenFeignScanner() {
        val psiFile = myFixture.configureByText(
            "PayFeignClient.java",
            """
            package demo;
            import org.springframework.cloud.openfeign.FeignClient;
            import org.springframework.web.bind.annotation.*;

            @FeignClient(name = "pay-service", path = "/internal/pay")
            public interface PayFeignClient {
                @GetMapping("/{tradeNo}")
                String query(@PathVariable("tradeNo") String tradeNo, @RequestParam("includeRefund") boolean includeRefund);
            }
            """.trimIndent()
        ) as PsiClassOwner

        val uMethod = psiFile.toUElement(UFile::class.java)!!.classes.first().methods.first()
        val model = FrameworkEndpointDispatcher.parse(uMethod, project)!!
        assertEquals("OpenFeign", model.framework)
        assertEquals(HttpMethodType.GET, model.method)
        assertEquals("{{pay-service}}/internal/pay/{tradeNo}", model.url)
        assertEquals("tradeNo", model.pathParams.first().name)
        assertEquals("includeRefund", model.queryParams.first().name)
    }

    fun testJaxRsJavaxScanner() {
        val psiFile = myFixture.configureByText(
            "StockResource.java",
            """
            package demo;
            import javax.ws.rs.*;

            @Path("/jaxrs/stock")
            public class StockResource {
                @PUT
                @Path("/{skuId}")
                public String deduct(@PathParam("skuId") String skuId, @QueryParam("wh") String wh, @HeaderParam("X-Op") String op) {
                    return "ok";
                }
            }
            """.trimIndent()
        ) as PsiClassOwner

        val uMethod = psiFile.toUElement(UFile::class.java)!!.classes.first().methods.first()
        val model = FrameworkEndpointDispatcher.parse(uMethod, project)!!
        assertEquals("JAX-RS", model.framework)
        assertEquals(HttpMethodType.PUT, model.method)
        assertEquals("{{baseUrl}}/jaxrs/stock/{skuId}", model.url)
        assertEquals("skuId", model.pathParams.first().name)
        assertEquals("wh", model.queryParams.first().name)
        assertTrue(model.headers.any { it.name == "X-Op" })
    }

    fun testSolonScannerWithImplicitPathAndUploadedFile() {
        val psiFile = myFixture.configureByText(
            "UserSolonController.java",
            """
            package demo;
            import org.noear.solon.annotation.*;
            import org.noear.solon.core.handle.UploadedFile;

            @Controller
            public class UserSolonController {
                @Post
                @Mapping("/solon/user/{deptId}")
                public String update(String deptId, @Param("nickname") String nickname, UploadedFile avatar) {
                    return "ok";
                }
            }
            """.trimIndent()
        ) as PsiClassOwner

        val uMethod = psiFile.toUElement(UFile::class.java)!!.classes.first().methods.first()
        val model = FrameworkEndpointDispatcher.parse(uMethod, project)!!
        assertEquals("Solon", model.framework)
        assertEquals(HttpMethodType.POST, model.method)
        assertEquals("{{baseUrl}}/solon/user/{deptId}", model.url)
        assertEquals("deptId", model.pathParams.first().name)
        assertTrue(model.queryParams.any { it.name == "nickname" } || model.formData.any { it.name == "nickname" })
        assertEquals(BodyMode.FORM_DATA, model.bodyMode)
        assertEquals("avatar", model.formData.first().name)
        assertEquals(FormFieldType.FILE, model.formData.first().fieldType)
    }

    fun testRuntimeRegistryDoesNotBleedAcrossUnrelatedServicesAndOpenFeign() {
        val registry = RuntimeServerRegistry.getInstance(project)
        registry.clearAllForTest()
        try {
            // 1. 注册一个不相关微服务 spot-service-a 的运行态端口 63003
            registry.registerServerForTest(
                "SpotServiceAApplication",
                DetectedRuntimeServer(
                    scheme = "http",
                    port = 63003,
                    contextPath = "/service-a",
                    appName = "SpotServiceAApplication",
                    moduleName = "spot-service-a",
                    mainClass = "SpotServiceAApplication"
                )
            )

            val psiFileB = myFixture.configureByText(
                "ServiceBController.java",
                """
                package demo;
                import org.springframework.web.bind.annotation.*;

                @RestController
                @RequestMapping("/b")
                public class ServiceBController {
                    @GetMapping("/ping")
                    public String ping() { return "pong"; }
                }
                """.trimIndent()
            ) as PsiClassOwner
            val uMethodB = psiFileB.toUElement(UFile::class.java)!!.classes.first().methods.first()

            // 无论常规探测还是强制刷新，ServiceBController 均绝不能串用 spot-service-a 的 63003 端口
            val parsedB = FrameworkEndpointDispatcher.parse(uMethodB, project, forceRefresh = false)!!
            assertEquals(module.name, parsedB.moduleName)
            assertFalse("不应串台使用 A 服务的 63003 端口", parsedB.url.contains("63003"))
            assertEquals("{{baseUrl}}/b/ping", parsedB.url)

            val reparsedB = FrameworkEndpointDispatcher.parse(uMethodB, project, forceRefresh = true)!!
            assertFalse("强制重新探测也不应串台使用 A 服务端口", reparsedB.url.contains("63003"))
            assertEquals("{{baseUrl}}/b/ping", reparsedB.url)

            // 2. 为当前测试模块注册真正的运行态服务 (端口 63088)，重新探测即精准命中自身端口
            registry.registerServerForTest(
                "CurrentServiceApplication",
                DetectedRuntimeServer(
                    scheme = "http",
                    port = 63088,
                    contextPath = "/current-mod",
                    appName = "CurrentServiceApplication",
                    moduleName = module.name,
                    mainClass = "CurrentServiceApplication"
                )
            )
            val matchedB = FrameworkEndpointDispatcher.parse(uMethodB, project, forceRefresh = true)!!
            assertEquals("http://localhost:63088/current-mod/b/ping", matchedB.url)
            assertEquals(UrlOriginType.RUNTIME_PROCESS, matchedB.originType)

            // 3. 验证 OpenFeign 接口走 parsePsiPhase 时彻底隔离运行态容器，不被 63088 劫持
            val feignFile = myFixture.configureByText(
                "RemoteClient.java",
                """
                package demo;
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.GetMapping;

                @FeignClient(name = "user-service", path = "/rpc")
                public interface RemoteClient {
                    @GetMapping("/info")
                    String info();
                }
                """.trimIndent()
            ) as PsiClassOwner
            val feignMethod = feignFile.toUElement(UFile::class.java)!!.classes.first().methods.first()
            val feignPhase = FrameworkEndpointDispatcher.parsePsiPhase(feignMethod, project, forceRefresh = true)!!
            assertNull(feignPhase.second)
            assertEquals(UrlOriginType.OPEN_FEIGN, feignPhase.first.originType)
            assertEquals("{{user-service}}/rpc/info", feignPhase.first.url)
        } finally {
            registry.clearAllForTest()
        }
    }

    fun testReverseNavigateFromEndpointToControllerAndUrlFallback() {
        val psiFile = myFixture.configureByText(
            "ZjSupplyController.java",
            """
            package demo;
            import org.springframework.web.bind.annotation.*;

            @RestController
            @RequestMapping("/zjSupply")
            public class ZjSupplyController {
                @GetMapping("/detail/{id}")
                public String getDetail(@PathVariable("id") String id) { return id; }

                @PostMapping("/saveFile")
                public String saveFile() { return "saved"; }
            }
            """.trimIndent()
        ) as PsiClassOwner

        val uMethods = psiFile.toUElement(UFile::class.java)!!.classes.first().methods
        val saveEndpoint = FrameworkEndpointDispatcher.parse(uMethods[1], project)!!

        // 1. 通道一：通过完整坐标 (moduleName / classQualifiedName / methodName) 精准反向定位回 saveFile 方法
        val exactTarget = com.apifox.idea.navigation.SourceCodeNavigator.resolveTargetNavigatableMethod(project, saveEndpoint)
        assertNotNull(exactTarget)
        assertTrue(exactTarget is com.intellij.psi.PsiMethod)
        assertEquals("saveFile", (exactTarget as com.intellij.psi.PsiMethod).name)

        // 2. 通道二：清空类名与方法名，仅保留带 context-path 与实参的手动 URL，验证 URL 智能反查同样精准跳回对应方法
        val urlOnlySave = com.apifox.idea.model.ApiEndpointModel(
            endpointId = "manual-1",
            title = "POST saveFile",
            framework = "Manual",
            method = HttpMethodType.POST,
            url = "http://localhost:63003/zhejiang/zjSupply/saveFile?t=1",
            detectedContextPath = "/zhejiang"
        )
        val fallbackTarget = com.apifox.idea.navigation.SourceCodeNavigator.resolveTargetNavigatableMethod(project, urlOnlySave)
        assertNotNull(fallbackTarget)
        assertEquals("saveFile", (fallbackTarget as com.intellij.psi.PsiMethod).name)

        val urlWithPathVar = com.apifox.idea.model.ApiEndpointModel(
            endpointId = "manual-2",
            title = "GET detail",
            framework = "Manual",
            method = HttpMethodType.GET,
            url = "{{baseUrl}}/zjSupply/detail/9981"
        )
        val templateMatched = com.apifox.idea.navigation.SourceCodeNavigator.resolveTargetNavigatableMethod(project, urlWithPathVar)
        assertNotNull(templateMatched)
        assertEquals("getDetail", (templateMatched as com.intellij.psi.PsiMethod).name)

        // 3. 验证十字靶心定位图标与地址栏 locateBtn 可正常触发且离屏绘制无异常
        var locateTriggered = false
        val addrBar = com.apifox.idea.ui.common.UnifiedAddressBar(
            onMethodChanged = {},
            onSyncFromSource = {},
            onCopyCurl = {},
            onSendTriggered = {},
            onNavigateToSource = { locateTriggered = true }
        )
        addrBar.locateBtn.doClick()
        assertTrue(locateTriggered)
        val buf = java.awt.image.BufferedImage(24, 24, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        addrBar.locateBtn.setSize(24, 24)
        addrBar.locateBtn.paint(buf.createGraphics())
    }
}
