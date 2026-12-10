package com.apifox.idea

import com.apifox.idea.auth.*
import com.apifox.idea.model.*
import com.apifox.idea.parser.type.NacosConfigClient
import com.apifox.idea.parser.type.NacosConnectionMeta
import com.apifox.idea.parser.type.ProjectPortDetector
import com.apifox.idea.parser.type.RuntimeServerEvent
import com.apifox.idea.parser.type.RuntimeServerEventKind
import com.apifox.idea.parser.type.RuntimeServerRegistry
import com.apifox.idea.util.MimeTypeDetector
import com.intellij.execution.process.ProcessHandler
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64

class AuthAndConfigUnitTest {

    @Test
    fun testYamlAndPropertiesPortDetection() {
        val yaml = """
            server:
              port: 9091
              servlet:
                context-path: /order-api
        """.trimIndent()
        val parsedYaml = ProjectPortDetector.parseYamlContent(yaml)
        assertEquals(9091, parsedYaml.first)
        assertEquals("/order-api", parsedYaml.second)

        val placeholderYaml = """
            server:
              port: ${'$'}{SERVER_PORT:63003}
              servlet:
                context-path: ${'$'}{CTX:/zhejiang}
            spring:
              mvc:
                servlet:
                  path: /api
        """.trimIndent()
        val parsedPlaceholder = ProjectPortDetector.parseYamlContent(placeholderYaml)
        assertEquals(63003, parsedPlaceholder.first)
        assertEquals("/zhejiang/api", parsedPlaceholder.second)

        val props = """
            server.port=8088
            server.contextPath=/solon-app
        """.trimIndent()
        val parsedProps = ProjectPortDetector.parsePropertiesContent(props)
        assertEquals(8088, parsedProps.first)
        assertEquals("/solon-app", parsedProps.second)
    }

    @Test
    fun testRuntimeStartupLogParsing() {
        val boot2Log = """
            2026-11-30 17:45:10.123 INFO 12345 --- [main] o.s.b.w.embedded.tomcat.TomcatWebServer : Tomcat started on port(s): 63003 (http) with context path '/zhejiang'
            2026-11-30 17:45:11.000 INFO 12345 --- [main] c.z.ZhejiangApplication : Started ZhejiangApplication in 8.4 seconds
        """.trimIndent()
        val res2 = RuntimeServerRegistry.parseWebServerStartupLog(boot2Log)
        assertNotNull(res2)
        assertEquals("http", res2!!.first)
        assertEquals(63003, res2.second)
        assertEquals("/zhejiang", res2.third)

        val boot3Log = "Tomcat started on port 63003 (http) with context path '/zhejiang'"
        val res3 = RuntimeServerRegistry.parseWebServerStartupLog(boot3Log)
        assertNotNull(res3)
        assertEquals("http", res3!!.first)
        assertEquals(63003, res3.second)
        assertEquals("/zhejiang", res3.third)

        val undertowLog = "Undertow started on port 9095 (https) with context path '/gateway'"
        val resU = RuntimeServerRegistry.parseWebServerStartupLog(undertowLog)
        assertNotNull(resU)
        assertEquals("https", resU!!.first)
        assertEquals(9095, resU.second)
        assertEquals("/gateway", resU.third)
    }

    @Test
    fun testJwtOfflineInspection() {
        val h = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val p = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"admin","exp":2000000000}""".toByteArray(StandardCharsets.UTF_8))
        val res = JwtOfflineInspector.inspect("Bearer $h.$p.sig", nowEpochSeconds = 1700000000L)
        assertTrue(res.validFormat)
        assertFalse(res.isExpired)
        assertTrue(res.payloadJson.contains("admin"))
    }

    @Test
    fun testSignatureTemplateAndGroovySm3Sandbox() {
        val ctx1 = MutableRequestContext(
            method = "POST",
            url = "http://127.0.0.1:8080/api/orders",
            queryParams = linkedMapOf("b" to "2", "a" to "1"),
            body = """{"amount":100}""",
            env = linkedMapOf("appSecret" to "my_sec_123")
        )
        val authTpl = AuthConfig(
            mode = AuthMode.SIGNATURE,
            signatureSubMode = SignatureSubMode.TEMPLATE,
            signatureTemplate = SignatureTemplateConfig(
                appKey = "app01",
                appSecret = "{{appSecret}}",
                digestAlgo = DigestAlgo.HMAC_SHA256
            )
        )
        SignatureAuthProcessor.apply(authTpl, ctx1)
        assertEquals("app01", ctx1.headers["X-App-Key"])
        assertFalse(ctx1.headers["X-Sign"].isNullOrBlank())
        assertEquals(64, ctx1.headers["X-Sign"]!!.length)

        // Groovy 沙箱国密 SM3 测试
        val ctx2 = MutableRequestContext(
            method = "POST",
            url = "http://127.0.0.1:8080/api/orders",
            body = """{"id":1}""",
            env = linkedMapOf("appSecret" to "sm3_sec")
        )
        val authGroovy = AuthConfig(
            mode = AuthMode.SIGNATURE,
            signatureSubMode = SignatureSubMode.GROOVY
        )
        SignatureAuthProcessor.apply(authGroovy, ctx2)
        assertFalse(ctx2.headers["X-SM3-Sign"].isNullOrBlank())
        assertEquals(64, ctx2.headers["X-SM3-Sign"]!!.length)
    }

    @Test
    fun testJsonPathExtractorAndVariableInterpolation() {
        val env = linkedMapOf("host" to "http://127.0.0.1:8080")
        val json = """{"code":0,"data":{"tokens":[{"accessToken":"tok_abc_999"}]}}"""
        val rules = listOf(
            ExtractRule(true, ExtractSource.JSON_BODY, "$.data.tokens[0].accessToken", "access_token")
        )
        val extracted = ResponseExtractor.extractAndApply(rules, json, emptyList(), env)
        assertEquals("tok_abc_999", extracted["access_token"])
        assertEquals("http://127.0.0.1:8080/api?t=tok_abc_999", VariableInterpolator.interpolate("{{host}}/api?t={{access_token}}", env))
    }

    @Test
    fun testNacosOnDemandFetchCacheAndCircuitBreaker() {
        NacosConfigClient.clearCache()
        var loginCalls = 0
        var configCalls = 0
        val mockNacos = MockWebServer()
        mockNacos.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/nacos/v1/auth/login") -> {
                        loginCalls++
                        MockResponse().setResponseCode(200).setBody("""{"accessToken":"nacos_tok_888","tokenTtl":18000}""")
                    }
                    p.startsWith("/nacos/v1/cs/configs") && p.contains("dataId=zhejiang-service-dev.yml") -> {
                        configCalls++
                        assertTrue(p.contains("tenant=ns-zj-prod"))
                        assertTrue(p.contains("accessToken=nacos_tok_888"))
                        MockResponse().setResponseCode(200).setBody(
                            """
                            server:
                              port: 63003
                              servlet:
                                context-path: /zhejiang
                            """.trimIndent()
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        mockNacos.start()
        try {
            val addr = "127.0.0.1:${mockNacos.port}"
            val meta = NacosConnectionMeta(
                serverAddr = addr,
                namespace = "ns-zj-prod",
                group = "DEFAULT_GROUP",
                username = "nacos",
                password = "secret",
                prefix = "zhejiang-service",
                fileExtension = "yml",
                activeProfiles = listOf("dev")
            )

            // 连续 5 次读取同一模块仅触发 1 次登录与 1 次配置拉取
            repeat(5) {
                val res = NacosConfigClient.fetchConfig(meta)
                assertNotNull(res)
                assertEquals(63003, res!!.port)
                assertEquals("/zhejiang", res.contextPath)
                assertEquals("zhejiang-service-dev.yml", res.matchedDataId)
            }
            assertEquals(1, loginCalls)
            assertEquals(1, configCalls)

            // 强制刷新时才重新请求 Nacos
            val refreshed = NacosConfigClient.fetchConfig(meta, forceRefresh = true)
            assertEquals(63003, refreshed?.port)
            assertEquals(2, configCalls)
        } finally {
            mockNacos.shutdown()
        }

        // 测试不可达 Nacos 触发熔断冷却（关闭后的端口立即进入熔断）
        val closedMeta = NacosConnectionMeta(
            serverAddr = "127.0.0.1:${mockNacos.port}",
            prefix = "closed-service",
            fileExtension = "yml"
        )
        val firstFail = NacosConfigClient.fetchConfig(closedMeta, forceRefresh = true)
        assertNull(firstFail)
        val t0 = System.currentTimeMillis()
        val secondCircuitBroken = NacosConfigClient.fetchConfig(closedMeta, forceRefresh = false)
        val elapsed = System.currentTimeMillis() - t0
        assertNull(secondCircuitBroken)
        assertTrue("熔断冷却期间应瞬间短路返回，实际耗时 ${elapsed}ms", elapsed < 100L)
    }

    @Test
    fun testSelfReferenceMavenAtPlaceholderAndSuffixlessYamlNacos() {
        val yamlMap = linkedMapOf<String, String>()
        ProjectPortDetector.parseYamlIntoMap(
            """
            spring:
              profiles:
                active: @profiles.active@
              cloud:
                nacos:
                  discovery:
                    server-addr: @nacos.server-addr@
                  config:
                    server-addr: ${'$'}{spring.cloud.nacos.discovery.server-addr}
                    shared-configs:
                      - data-id: common-web.yml
                        group: SHARE_GROUP
            """.trimIndent(),
            yamlMap
        )
        val lookup = yamlMap + mapOf(
            "profiles.active" to "zj",
            "nacos.server-addr" to "10.1.2.3:8848"
        )
        assertEquals("zj", ProjectPortDetector.resolvePlaceholder(yamlMap["spring.profiles.active"]!!, lookup))
        assertEquals("10.1.2.3:8848", ProjectPortDetector.resolvePlaceholder(yamlMap["spring.cloud.nacos.config.server-addr"]!!, lookup))

        // 验证无后缀 dataId 存储 YAML 内容且多后缀自动嗅探
        NacosConfigClient.clearCache()
        val mockServer = MockWebServer()
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return if (p.contains("dataId=zj-app-zj") && p.contains("group=DEFAULT_GROUP")) {
                    MockResponse().setResponseCode(200).setBody("server:\n  port: 63003\n  servlet:\n    context-path: /zhejiang")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        mockServer.start()
        try {
            val trace = mutableListOf<String>()
            val res = NacosConfigClient.fetchConfig(
                NacosConnectionMeta(
                    serverAddr = "127.0.0.1:${mockServer.port}",
                    prefix = "zj-app",
                    fileExtension = "properties",
                    activeProfiles = listOf("zj")
                ),
                traceLog = trace
            )
            assertNotNull(res)
            assertEquals(63003, res!!.port)
            assertEquals("/zhejiang", res.contextPath)
            assertTrue(trace.any { it.contains("zj-app-zj") })
        } finally {
            mockServer.shutdown()
        }
    }

    @Test
    fun testMultiDocumentYamlProfileIsolationAndDiscoveryGroupFallback() {
        val bootstrapYaml = """
            spring:
              profiles:
                active: local
              application:
                name: spot-zhejiang
            logging:
              file:
                path: /home/rhzl/application/spot/zhejiang/logs/
            ---
            #本地环境
            spring:
              config:
                activate:
                  on-profile: local
              cloud:
                nacos:
                  server-addr: 192.168.11.195:8848
                  config:
                    file-extension: yaml
                    namespace: 61012449-45d1-49d5-ad59-d9978166e984
                  discovery:
                    enabled: false
                    namespace: 61012449-45d1-49d5-ad59-d9978166e984
                    group: spot
            #开发环境（故意漏写 --- 分隔符）
            spring:
              config:
                activate:
                  on-profile: dev
              cloud:
                nacos:
                  server-addr: 192.168.11.195:8848
                  config:
                    namespace: dev-ns-should-not-bleed
            ---
            #生产环境
            spring:
              config:
                activate:
                  on-profile: prod
              cloud:
                nacos:
                  server-addr: 192.168.11.195:8848
                  username: spot
                  password: secret
                  config:
                    namespace: 52b017f1-4313-49ff-a091-2af8695c7de8
        """.trimIndent()

        val (props, activeProfiles) = ProjectPortDetector.mergeYamlPropertiesForProfiles(bootstrapYaml)
        assertEquals(listOf("local"), activeProfiles)
        assertEquals("spot-zhejiang", props["spring.application.name"])
        assertEquals("61012449-45d1-49d5-ad59-d9978166e984", props["spring.cloud.nacos.config.namespace"])
        assertEquals("spot", props["spring.cloud.nacos.discovery.group"])
        assertNull("不应被后续 prod 环境块的 username 污染", props["spring.cloud.nacos.username"])
        assertNull("不应被后续 dev 环境块的 password 污染", props["spring.cloud.nacos.password"])

        // 1. 验证免鉴权直连 + 命名空间精确透传 + 优先命中 spot-zhejiang.yaml (DEFAULT_GROUP)
        NacosConfigClient.clearCache()
        var loginHitCount = 0
        val mockServer = MockWebServer()
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                if (p.contains("/v1/auth/login")) {
                    loginHitCount++
                    return MockResponse().setResponseCode(403)
                }
                if (p.startsWith("/nacos/v1/cs/configs") &&
                    p.contains("dataId=spot-zhejiang.yaml") &&
                    p.contains("group=DEFAULT_GROUP") &&
                    p.contains("tenant=61012449-45d1-49d5-ad59-d9978166e984")
                ) {
                    return MockResponse().setResponseCode(200).setBody(
                        """
                        server:
                          port: 63003
                          servlet:
                            context-path: /zhejiang
                        """.trimIndent()
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }
        mockServer.start()
        try {
            val baseMeta = NacosConnectionMeta(
                serverAddr = "127.0.0.1:${mockServer.port}",
                namespace = props["spring.cloud.nacos.config.namespace"].orEmpty(),
                group = "DEFAULT_GROUP",
                username = props["spring.cloud.nacos.username"].orEmpty(),
                password = props["spring.cloud.nacos.password"].orEmpty(),
                prefix = props["spring.application.name"].orEmpty(),
                fileExtension = props["spring.cloud.nacos.config.file-extension"].orEmpty(),
                activeProfiles = activeProfiles,
                extraConfigs = listOf(
                    "spot-zhejiang-local.yaml" to "spot",
                    "spot-zhejiang.yaml" to "spot"
                )
            )
            val resolved = NacosConfigClient.fetchConfig(baseMeta)
            assertNotNull(resolved)
            assertEquals(0, loginHitCount)
            assertEquals(63003, resolved!!.port)
            assertEquals("/zhejiang", resolved.contextPath)
            assertEquals("spot-zhejiang.yaml", resolved.matchedDataId)
            assertEquals("DEFAULT_GROUP", resolved.group)
        } finally {
            mockServer.shutdown()
        }

        // 2. 验证 DEFAULT_GROUP 返回 404 时，可通过 extraConfigs 中的 discovery.group=spot 兜底拉取成功
        NacosConfigClient.clearCache()
        val fallbackServer = MockWebServer()
        fallbackServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return if (p.startsWith("/nacos/v1/cs/configs") &&
                    p.contains("dataId=spot-zhejiang.yaml") &&
                    p.contains("group=spot") &&
                    p.contains("tenant=61012449-45d1-49d5-ad59-d9978166e984")
                ) {
                    MockResponse().setResponseCode(200).setBody("server:\n  port: 63003\n  servlet:\n    context-path: /zhejiang")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        fallbackServer.start()
        try {
            val fallbackMeta = NacosConnectionMeta(
                serverAddr = "127.0.0.1:${fallbackServer.port}",
                namespace = "61012449-45d1-49d5-ad59-d9978166e984",
                group = "DEFAULT_GROUP",
                prefix = "spot-zhejiang",
                fileExtension = "yaml",
                activeProfiles = listOf("local"),
                extraConfigs = listOf(
                    "spot-zhejiang-local.yaml" to "spot",
                    "spot-zhejiang.yaml" to "spot"
                )
            )
            val fallbackResolved = NacosConfigClient.fetchConfig(fallbackMeta)
            assertNotNull(fallbackResolved)
            assertEquals(63003, fallbackResolved!!.port)
            assertEquals("/zhejiang", fallbackResolved.contextPath)
            assertEquals("spot-zhejiang.yaml", fallbackResolved.matchedDataId)
            assertEquals("spot", fallbackResolved.group)
        } finally {
            fallbackServer.shutdown()
        }
    }

    @Test
    fun testMultiServiceRuntimeModuleIsolationAndTokenFiltering() {
        val allServiceModules = listOf(
            "spot-zhejiang",
            "spot-gansu",
            "spot-shandong",
            "spot-common",
            "spot-boot"
        )
        val unrelatedToGansu = allServiceModules.filter { it != "spot-gansu" && it != "spot-common" && it != "spot-boot" }
        val gansuUnique = ProjectPortDetector.extractUniqueModuleTokens("spot-gansu", unrelatedToGansu)
        assertEquals(setOf("gansu"), gansuUnique)
        assertFalse("公共前缀 spot 与通用词 boot/common 必须被剔除", gansuUnique.contains("spot"))

        // 当只有 A 服务(spot-zhejiang)启动时，无法命中未启动的 B/C 服务唯一词根，且明确其他模块名时一票否决 (-1)
        val logTextOfServiceA = "Started SpotZhejiangApplication in 3.2 seconds\nTomcat started on port(s): 63003 (http)"
        val scoreExactMatch = ProjectPortDetector.evaluateRuntimeModuleMatch(
            controllerModule = null,
            hostModule = null,
            dependsOnController = false,
            candidateText = logTextOfServiceA,
            uniqueModuleTokens = emptySet(),
            isSingleModuleProject = false
        )
        assertEquals(-1, scoreExactMatch)

        val unrelatedText = "Tomcat started on port(s): 63003 (http) Started SpotZhejiangApplication"
        assertFalse(gansuUnique.any { unrelatedText.contains(it, ignoreCase = true) })
        assertTrue(ProjectPortDetector.extractUniqueModuleTokens("spot-zhejiang", listOf("spot-gansu", "spot-shandong")).contains("zhejiang"))
    }

    @Test
    fun testMimeTypeDetectionForMultipartFiles() {
        assertEquals("application/pdf", MimeTypeDetector.detectContentType(File("report.pdf")))
        assertEquals("application/pdf", MimeTypeDetector.detectContentType(File("CONTRACT.PDF")))
        assertEquals("application/ofd", MimeTypeDetector.detectContentType(File("invoice.ofd")))
        assertEquals(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            MimeTypeDetector.detectContentType(File("sheet.xlsx"))
        )
        assertEquals("image/png", MimeTypeDetector.detectContentType(File("avatar.png")))
        assertEquals(MimeTypeDetector.DEFAULT_BINARY_MIME, MimeTypeDetector.detectContentType(File("raw.unknownbin")))

        // 验证无后缀名文件通过魔数头识别出 PDF
        val noExtPdf = Files.createTempFile("apifox-magic-", "").toFile().apply {
            writeBytes("%PDF-1.7\n%mock content".toByteArray(StandardCharsets.US_ASCII))
            deleteOnExit()
        }
        assertEquals("application/pdf", MimeTypeDetector.detectContentType(noExtPdf))
    }

    @Test
    fun testRuntimeServerRegistryLifecycleEventsAndTerminatedPruning() {
        class StubProcessHandler(
            @Volatile var terminated: Boolean = false,
            @Volatile var terminating: Boolean = false
        ) : ProcessHandler() {
            override fun destroyProcessImpl() {
                terminating = true
                terminated = true
                notifyProcessTerminated(0)
            }

            override fun detachProcessImpl() {
                terminated = true
                notifyProcessDetached()
            }

            override fun detachIsDefault(): Boolean = false
            override fun getProcessInput(): java.io.OutputStream? = null
            override fun isProcessTerminated(): Boolean = terminated
            override fun isProcessTerminating(): Boolean = terminating
        }

        val registry = RuntimeServerRegistry()
        val events = mutableListOf<RuntimeServerEvent>()
        registry.addStateListener { events.add(it) }

        val handler = StubProcessHandler()
        registry.registerRunMetadata(
            runName = "SpotShareApplication",
            handler = handler,
            moduleName = "spot-share",
            mainClass = "com.spot.share.SpotShareApplication",
            isDebug = true
        )
        registry.recordOutputLine(
            runName = "SpotShareApplication",
            handler = handler,
            line = "Tomcat started on port(s): 61001 (http) with context path '/share'",
            moduleName = "spot-share",
            mainClass = "com.spot.share.SpotShareApplication",
            isDebug = true
        )

        assertEquals(1, registry.allServers().size)
        assertTrue(registry.hasActiveDebugProcess())
        assertEquals(1, events.count { it.kind == RuntimeServerEventKind.STARTED_OR_UPDATED && it.port == 61001 })

        // 将进程标记为正在停止/已停止，allServers 与 getByRunName 应立刻自动剔除
        handler.terminating = true
        handler.terminated = true
        assertTrue(registry.allServers().isEmpty())
        assertNull(registry.getByRunName("SpotShareApplication"))
        assertFalse(registry.hasActiveDebugProcess())
        assertEquals(1, events.count { it.kind == RuntimeServerEventKind.TERMINATED && it.runName == "SpotShareApplication" })

        // 多次重复 remove 保持幂等，不重复广播 TERMINATED 事件
        registry.remove("SpotShareApplication", handler)
        registry.remove("SpotShareApplication", handler)
        assertEquals(1, events.count { it.kind == RuntimeServerEventKind.TERMINATED })
    }

    @Test
    fun testMultiModuleConsoleLogWithoutHostModuleNeverBleedsToOtherService() {
        // 1. 多模块工程中，无启动类名且无宿主模块的控制台日志（RunningApp）必须一票否决，严禁串台给其他服务
        val blankViewerScore = ProjectPortDetector.evaluateViewerEditorMatch(
            controllerModule = null,
            hostModule = null,
            dependsOnController = false,
            appName = "",
            uniqueModuleTokens = setOf("zhejiang"),
            isSingleModuleProject = false
        )
        assertEquals(-1, blankViewerScore)

        // 2. 启动 A 服务（SpotShareApplication）且命中端口 61001，绝不会匹配 B 服务（uniqueTokens=[zhejiang]）
        val shareViewerScore = ProjectPortDetector.evaluateViewerEditorMatch(
            controllerModule = null,
            hostModule = null,
            dependsOnController = false,
            appName = "SpotShareApplication",
            uniqueModuleTokens = setOf("zhejiang"),
            isSingleModuleProject = false
        )
        assertEquals(-1, shareViewerScore)

        // 3. 命令行 -classpath 含兄妹模块 jar 时，extractMainClassFromCmdLine 仅提取主类名，不会混入其他模块词根
        val cmdLine = """D:\jdk21\bin\java.exe -agentlib:jdwp=transport=dt_socket,server=y -classpath "D:\repo\spot-zhejiang-api-1.0.jar;D:\repo\spot-gansu\target\classes" com.spot.share.SpotShareApplication --spring.profiles.active=local"""
        val extractedMain = ProjectPortDetector.extractMainClassFromCmdLine(cmdLine)
        assertEquals("com.spot.share.SpotShareApplication", extractedMain)
        assertFalse(extractedMain!!.contains("zhejiang", ignoreCase = true))
        assertFalse(extractedMain.contains("gansu", ignoreCase = true))
    }
}
