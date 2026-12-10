package com.apifox.idea

import com.apifox.idea.model.*
import com.apifox.idea.network.HttpExecutorService
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.apifox.idea.ui.common.*
import com.apifox.idea.ui.request.EndpointTabPanel
import com.apifox.idea.ui.request.UrlOriginBannerPanel
import com.apifox.idea.ui.response.ResponseViewerPanel
import com.apifox.idea.util.ExportAndCurlUtils
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import okhttp3.Call
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 基于 MockWebServer 的真实网络发包集成测试：
 * 验证 7 阶段耗时瀑布图采集、登录自动提取 Token + Cookie 自动保持、Multipart 文件上传及 OAuth2 401 自动续期重发。
 */
class HttpExecutorIntegrationTest : BasePlatformTestCase() {

    private lateinit var server: MockWebServer

    override fun setUp() {
        super.setUp()
        server = MockWebServer()
        server.start()
    }

    override fun tearDown() {
        runCatching {
            IdeaApiFoxSettingsState.getInstance(project).globalAuth =
                AuthConfig(scope = AuthScope.SINGLE_OVERRIDE, mode = AuthMode.NONE)
        }
        runCatching { server.shutdown() }
        super.tearDown()
    }

    fun testLoginExtractCookieAndSevenStageWaterfall() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/auth/login" -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Set-Cookie", "JSESSIONID=SESSION_999; Path=/; HttpOnly")
                        .setBody("""{"code":0,"data":{"accessToken":"jwt_fresh_2026"}}""")
                    "/orders/create" -> {
                        val cookie = request.getHeader("Cookie").orEmpty()
                        val auth = request.getHeader("Authorization").orEmpty()
                        if (cookie.contains("JSESSIONID=SESSION_999") && auth == "Bearer jwt_fresh_2026") {
                            MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        } else {
                            MockResponse().setResponseCode(401).setBody("unauthorized")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val baseUrl = server.url("").toString().trimEnd('/')
        settings.getCurrentEnv().variables["baseUrl"] = baseUrl
        val executor = HttpExecutorService.getInstance(project)

        // 1. 先执行登录请求，验证后置提取写入 {{access_token}} 且 CookieJar 捕获 JSESSIONID
        val loginEp = ApiEndpointModel(
            endpointId = "test-login",
            title = "登录",
            framework = "Spring MVC",
            method = HttpMethodType.POST,
            url = "{{baseUrl}}/auth/login",
            bodyMode = BodyMode.JSON,
            jsonBody = """{"u":"dev"}""",
            extractRules = mutableListOf(
                ExtractRule(true, ExtractSource.JSON_BODY, "$.data.accessToken", "access_token")
            )
        )
        val loginResp = executor.executeBlocking(loginEp)
        assertEquals(200, loginResp.statusCode)
        assertEquals("jwt_fresh_2026", settings.getCurrentEnv().variables["access_token"])
        assertTrue(settings.getEnvCookies().any { it.name == "JSESSIONID" && it.value == "SESSION_999" })
        assertEquals(7, loginResp.timing.stages.size)
        assertTrue(loginResp.timing.totalMs >= 0.0)

        // 2. 再调用业务接口，验证自动携带刚提取的 Bearer Token 与 Cookie，并命中 Keep-Alive 复用
        val bizEp = ApiEndpointModel(
            endpointId = "test-biz",
            title = "创建订单",
            framework = "Spring MVC",
            method = HttpMethodType.POST,
            url = "{{baseUrl}}/orders/create",
            bodyMode = BodyMode.JSON,
            jsonBody = """{"sku":"A1"}""",
            authConfig = AuthConfig(mode = AuthMode.BEARER, bearerToken = "{{access_token}}")
        )
        val bizResp = executor.executeBlocking(bizEp)
        assertEquals(200, bizResp.statusCode)
        assertTrue(bizResp.timing.connectionReused)
    }

    fun testMultipartUploadAndOAuth2AutoRefreshOn401() {
        val tempFile: File = Files.createTempFile("apifox-upload-", ".txt").toFile().apply {
            writeText("hello-multipart-content")
            deleteOnExit()
        }

        var oauthRefreshCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/oauth/token" -> {
                        oauthRefreshCount++
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"access_token":"new_oa2_token","refresh_token":"ref_2","expires_in":3600}""")
                    }
                    "/upload" -> {
                        val auth = request.getHeader("Authorization")
                        if (auth != "Bearer new_oa2_token") {
                            MockResponse().setResponseCode(401)
                        } else {
                            val bodyStr = request.body.readUtf8()
                            assertTrue(bodyStr.contains("hello-multipart-content"))
                            MockResponse().setResponseCode(200).setBody("""{"uploaded":true}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val baseUrl = server.url("").toString().trimEnd('/')
        settings.getCurrentEnv().variables["baseUrl"] = baseUrl

        val ep = ApiEndpointModel(
            endpointId = "test-upload",
            title = "上传文件",
            framework = "Spring MVC",
            method = HttpMethodType.POST,
            url = "{{baseUrl}}/upload",
            bodyMode = BodyMode.FORM_DATA,
            formData = mutableListOf(
                FormFieldItem(true, "contract", FormFieldType.FILE, tempFile.absolutePath, "文件"),
                FormFieldItem(true, "remark", FormFieldType.TEXT, "test", "备注")
            ),
            authConfig = AuthConfig(
                mode = AuthMode.OAUTH2,
                oauth2 = OAuth2Config(
                    tokenUrl = "$baseUrl/oauth/token",
                    accessToken = "expired_token",
                    refreshToken = "ref_1",
                    autoRefreshOn401 = true
                )
            )
        )

        val resp = HttpExecutorService.getInstance(project).executeBlocking(ep)
        assertEquals(200, resp.statusCode)
        assertEquals(1, oauthRefreshCount)
        assertEquals("new_oa2_token", ep.authConfig.oauth2.accessToken)
    }

    fun testUrlOriginBannerColorsSurviveUpdateUI() {
        val banner = UrlOriginBannerPanel(project) {}
        val distinctColors = mutableSetOf<Int>()

        for (originType in UrlOriginType.entries) {
            val ep = ApiEndpointModel(
                endpointId = "ep-${originType.name}",
                title = "TEST",
                framework = "Spring MVC",
                url = "http://localhost:63003/zhejiang/test",
                originType = originType,
                originSourceName = originType.label,
                detectedServerPort = 63003,
                detectedContextPath = "/zhejiang"
            )
            banner.updateFromModel(ep)
            val beforeFg = banner.originBadge.foreground!!
            val beforeBg = banner.originBadge.badgeBg
            // 模拟挂载到 JBTabbedPane 时触发 Swing updateUI() 重绘
            banner.originBadge.updateUI()
            assertEquals(beforeFg.rgb, banner.originBadge.foreground!!.rgb)
            assertEquals(beforeBg.rgb, banner.originBadge.badgeBg.rgb)
            assertTrue(banner.portBadge.text.contains("63003"))
            assertTrue(banner.contextPathBadge.text.contains("/zhejiang"))
            distinctColors.add(beforeBg.rgb)
        }
        assertEquals(UrlOriginType.entries.size, distinctColors.size)
    }

    fun testGlobalAuthInheritanceCurlAndSingleOverride() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val auth = request.getHeader("Authorization").orEmpty()
                return when (request.path) {
                    "/global-biz" -> if (auth == "Bearer global_shared_jwt_2026") {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    } else {
                        MockResponse().setResponseCode(401)
                    }
                    "/public-open" -> if (auth.isBlank()) {
                        MockResponse().setResponseCode(200).setBody("""{"public":true}""")
                    } else {
                        MockResponse().setResponseCode(400)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val baseUrl = server.url("").toString().trimEnd('/')
        settings.getCurrentEnv().variables["baseUrl"] = baseUrl
        settings.globalAuth = AuthConfig(
            scope = AuthScope.SINGLE_OVERRIDE,
            mode = AuthMode.BEARER,
            bearerToken = "global_shared_jwt_2026"
        )

        // 1. 新接口默认继承项目全局鉴权
        val bizEp = ApiEndpointModel(
            endpointId = "test-global-inherit",
            title = "业务接口",
            framework = "Spring MVC",
            method = HttpMethodType.GET,
            url = "{{baseUrl}}/global-biz"
        )
        assertEquals(AuthScope.INHERIT_GLOBAL, bizEp.authConfig.scope)

        val executor = HttpExecutorService.getInstance(project)
        val bizResp = executor.executeBlocking(bizEp)
        assertEquals(200, bizResp.statusCode)

        // 2. cURL 导出自动携带已解析的全局鉴权头
        val curl = ExportAndCurlUtils.toCurlCommand(
            bizEp,
            settings.getCurrentEnv().variables,
            settings.resolveAuthForEndpoint(bizEp.authConfig)
        )
        assertTrue(curl.contains("Authorization: Bearer global_shared_jwt_2026"))

        // 3. 单接口显式免鉴权豁免不被全局鉴权覆盖
        val publicEp = ApiEndpointModel(
            endpointId = "test-public-override",
            title = "公开接口",
            framework = "Spring MVC",
            method = HttpMethodType.GET,
            url = "{{baseUrl}}/public-open",
            authConfig = AuthConfig(scope = AuthScope.SINGLE_OVERRIDE, mode = AuthMode.NONE)
        )
        val publicResp = executor.executeBlocking(publicEp)
        assertEquals(200, publicResp.statusCode)

        // 4. 验证多行代码编辑器可正常初始化及配置方法
        val jsonType = FileTypeManager.getInstance().getFileTypeByExtension("json")
        val editorField = MultiLineCodeEditorField(project, jsonType, viewerMode = true, initialSoftWrap = true)
        assertTrue(editorField.isViewer)
        assertTrue(editorField.preferredSize.height >= 120)
        editorField.setSoftWrapEnabled(false)
        editorField.scrollToTop()
    }

    fun testUiV2ComponentsToggleAndResponsiveLayout() {
        // 1. 验证自动换行开关按钮未选中/选中态切换及高对比前景线稿配色不撞色
        val toggleBtn = FlatToggleIconButton(ApiFoxIcons.softWrap(13), "自动换行", initialSelected = false)
        assertFalse(toggleBtn.isSelected)
        toggleBtn.isSelected = true
        assertTrue(toggleBtn.isSelected)
        assertNotNull(toggleBtn.foreground)
        val buf = java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        toggleBtn.setSize(24, 24)
        toggleBtn.paint(buf.createGraphics())

        // 2. 验证唯一实心主按钮常规与极窄紧凑模式切换
        val sendBtn = PrimarySendButton()
        assertEquals("发送", sendBtn.text)
        sendBtn.setCompactIconOnly(true)
        assertEquals("", sendBtn.text)
        sendBtn.setCompactIconOnly(false)
        assertEquals("发送", sendBtn.text)

        // 3. 验证宽度档位解析与界面三档响应式适配不抛出任何异常
        assertEquals(WidthTier.NARROW, resolveWidthTier(340))
        assertEquals(WidthTier.COMPACT, resolveWidthTier(440))
        assertEquals(WidthTier.WIDE, resolveWidthTier(680))

        val ep = ApiEndpointModel(
            endpointId = "ui-v2-ep",
            title = "POST /putRetire/getPutRetireNameBatch",
            framework = "Spring MVC",
            method = HttpMethodType.POST,
            url = "http://localhost:63003/zhejiang/putRetire/getPutRetireNameBatch",
            originType = UrlOriginType.REMOTE_NACOS,
            originSourceName = "spot-zhejiang.yaml",
            detectedServerPort = 63003,
            detectedContextPath = "/zhejiang",
            bodyMode = BodyMode.JSON,
            jsonBody = """{"page":1}"""
        )
        val tabPanel = EndpointTabPanel(
            project = project,
            initialModel = ep,
            onSyncFromSourceAsyncRequest = { _, cb -> cb(null) },
            onReDetectAsyncRequest = { _, cb -> cb(null) },
            onEnvUpdatedCallback = {}
        )
        tabPanel.applyResponsiveWidth(340)
        tabPanel.applyResponsiveWidth(440)
        tabPanel.applyResponsiveWidth(680)
        assertEquals(HttpMethodType.POST, tabPanel.syncModelFromUi().method)

        val respPanel = ResponseViewerPanel(project)
        respPanel.setSize(340, 300)
        respPanel.setSize(440, 300)
        respPanel.setSize(680, 300)
        respPanel.renderResponse(
            ApiResponseModel(
                statusCode = 200,
                statusText = "OK",
                timing = RequestTimingSnapshot(totalMs = 14.82, stages = emptyList(), connectionReused = true),
                bodyText = """{"ok":true}""",
                sizeBytes = 11
            )
        )
    }

    fun testHistoryFullSnapshotCaptureAndRestoreAndUiV2Fixes() {
        // 1. 断言弹窗纯实色调色板绝无半透明 alpha < 255，杜绝 Swing 穿透重影
        assertEquals(255, UiPalette.popupBg.alpha)
        assertEquals(255, UiPalette.popupHoverBg.alpha)
        assertEquals(255, UiPalette.popupActiveBg.alpha)

        // 2. 断言 SegmentedPillBar 脱离 JButton 后拥有紧凑首选尺寸，UnderlineTabStrip 可正常切换与更新计数
        val pillBar = SegmentedPillBar(
            items = listOf(
                PillItem(BodyMode.NONE, "none"),
                PillItem(BodyMode.JSON, "json"),
                PillItem(BodyMode.RAW, "raw")
            ),
            initialSelected = BodyMode.JSON
        ) {}
        assertTrue(pillBar.preferredSize.height <= com.intellij.util.ui.JBUI.scale(32))
        assertTrue(pillBar.preferredSize.width < com.intellij.util.ui.JBUI.scale(200))

        var lastStripKey = "PARAMS"
        val strip = UnderlineTabStrip(
            specs = listOf(
                UnderlineTabStrip.TabSpec("PARAMS", "Params"),
                UnderlineTabStrip.TabSpec("BODY", "Body"),
                UnderlineTabStrip.TabSpec("AUTH", "Auth")
            ),
            initialSelected = "PARAMS"
        ) { lastStripKey = it }
        strip.updateTab("PARAMS") { it.badgeCount = 3 }
        strip.setSelected("BODY", fireCallback = true)
        assertEquals("BODY", strip.getSelected())
        assertEquals("BODY", lastStripKey)

        // 3. 断言多页签标题洗去 [ClassName] 后缀
        val tabBar = ModernEndpointTabBar({}, {}, {})
        assertEquals(
            "exportPutRetire",
            tabBar.cleanTabTitleForTest("POST /putRetire/exportPutRetire [ZjPutRetireController]")
        )

        // 4. 通过 MockWebServer 发送完整请求，校验全量历史快照捕获与持久化脱敏
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-Trace-Id", "trace_history_001")
                    .setBody("""{"code":0,"msg":"history_restored_ok","items":[1,2,3]}""")
            }
        }

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        settings.historyRecords.clear()
        val baseUrl = server.url("").toString().trimEnd('/')
        settings.getCurrentEnv().variables["baseUrl"] = baseUrl

        val fullEndpoint = ApiEndpointModel(
            endpointId = "ep-history-full-restore",
            title = "POST /items/{tenant}/save [ItemController]",
            framework = "Spring MVC",
            method = HttpMethodType.POST,
            url = "{{baseUrl}}/items/{tenant}/save",
            pathParams = mutableListOf(
                ParamItem(enabled = true, name = "tenant", value = "zj", javaType = "String", required = true, description = "租户", location = ParamLocation.PATH)
            ),
            queryParams = mutableListOf(
                ParamItem(enabled = true, name = "dryRun", value = "false", javaType = "Boolean", required = false, description = "试运行", location = ParamLocation.QUERY)
            ),
            headers = mutableListOf(
                HeaderItem(true, "X-Tenant-Code", "330000", "省份编码")
            ),
            bodyMode = BodyMode.JSON,
            jsonBody = """{"name":"兰溪变电站","capacity":500}""",
            authConfig = AuthConfig(
                scope = AuthScope.SINGLE_OVERRIDE,
                mode = AuthMode.BEARER,
                bearerToken = "sensitive_plain_secret_token"
            ),
            extractRules = mutableListOf(
                ExtractRule(true, ExtractSource.JSON_BODY, "$.msg", "last_msg")
            )
        )

        val resp = HttpExecutorService.getInstance(project).executeBlocking(fullEndpoint)
        assertEquals(200, resp.statusCode)
        assertTrue(settings.historyRecords.isNotEmpty())

        val capturedRecord = settings.historyRecords.first()
        assertEquals("ep-history-full-restore", capturedRecord.endpointId)
        assertNotNull(capturedRecord.requestSnapshot)
        assertNotNull(capturedRecord.responseSnapshot)
        assertEquals(1, capturedRecord.requestSnapshot!!.queryParams.size)
        assertEquals("""{"name":"兰溪变电站","capacity":500}""", capturedRecord.requestSnapshot!!.jsonBody)
        assertTrue(capturedRecord.responseSnapshot!!.bodyText.contains("history_restored_ok"))
        assertEquals(7, capturedRecord.responseSnapshot!!.timing.stages.size)

        // 校验导出到 .idea/ideaApiFox.xml 的历史快照已剥离单接口明文密钥
        val persistedState = settings.getState()
        assertFalse(persistedState.historyJson.contains("sensitive_plain_secret_token"))

        // 5. 篡改界面为完全不同的状态后调用 restoreFromHistory，验证所有请求字段与历史响应结果均被 100% 还原
        val dirtyModel = ApiEndpointModel(
            endpointId = "ep-history-full-restore",
            title = "CLEAN",
            framework = "Manual",
            method = HttpMethodType.DELETE,
            url = "http://invalid-host/dirty",
            bodyMode = BodyMode.NONE,
            jsonBody = ""
        )
        val tabPanel = EndpointTabPanel(
            project = project,
            initialModel = dirtyModel,
            onSyncFromSourceAsyncRequest = { _, cb -> cb(null) },
            onReDetectAsyncRequest = { _, cb -> cb(null) },
            onEnvUpdatedCallback = {}
        )
        assertEquals(HttpMethodType.DELETE, tabPanel.syncModelFromUi().method)

        tabPanel.restoreFromHistory(capturedRecord)
        val restored = tabPanel.syncModelFromUi()
        assertEquals(HttpMethodType.POST, restored.method)
        assertEquals("{{baseUrl}}/items/{tenant}/save", restored.url)
        assertEquals(BodyMode.JSON, restored.bodyMode)
        assertEquals("""{"name":"兰溪变电站","capacity":500}""", restored.jsonBody)
        assertEquals(1, restored.pathParams.size)
        assertEquals("zj", restored.pathParams.first().value)
        assertEquals(1, restored.queryParams.size)
        assertEquals("dryRun", restored.queryParams.first().name)
        assertEquals(1, restored.headers.size)
        assertEquals("330000", restored.headers.first().value)
        assertEquals(1, restored.extractRules.size)
        assertEquals("last_msg", restored.extractRules.first().targetVar)
        assertEquals(AuthScope.SINGLE_OVERRIDE, restored.authConfig.scope)
        assertEquals(AuthMode.BEARER, restored.authConfig.mode)
        assertEquals("sensitive_plain_secret_token", restored.authConfig.bearerToken)
        assertTrue(tabPanel.renderedResponseBodyText().contains("history_restored_ok"))
    }

    fun testLegacyStateUpgradeDeserializeAndArchiveGetStateNoCrash() {
        // 1:1 模拟从 1.0.x / 1.1.0 / 1.1.1 升级到 1.1.3 时，读取遗留 XML 中的旧 JSON（缺少 moduleName、部分字段缺失或为 null）
        val legacySavedEndpointsJson = """
            {
              "Spring MVC:demo.LegacyController#query": {
                "endpointId": "Spring MVC:demo.LegacyController#query",
                "title": "GET /legacy/query",
                "framework": "Spring MVC",
                "classQualifiedName": "demo.LegacyController",
                "methodName": "query",
                "method": "GET",
                "url": "http://localhost:63003/zhejiang/legacy/query",
                "pathParams": null,
                "queryParams": [
                  {"enabled": true, "name": "page", "value": "1", "javaType": null, "description": null}
                ],
                "authConfig": {
                  "scope": "INHERIT_GLOBAL",
                  "mode": "NONE",
                  "signatureTemplate": null,
                  "oauth2": null
                }
              }
            }
        """.trimIndent()

        val legacyHistoryJson = """
            [
              {
                "timestamp": "10:15:00",
                "method": "POST",
                "url": "{{baseUrl}}/legacy/submit",
                "statusText": "200 OK",
                "totalMs": 12.5,
                "endpointId": "Spring MVC:demo.LegacyController#query"
              },
              {
                "timestamp": "12-01 15:00:00",
                "method": "POST",
                "url": "{{baseUrl}}/legacy/full",
                "statusText": "200 OK",
                "totalMs": 8.4,
                "requestSnapshot": {
                  "endpointId": "legacy-snap",
                  "title": "POST /legacy/full",
                  "framework": "Spring MVC",
                  "url": "{{baseUrl}}/legacy/full",
                  "bodyMode": "JSON",
                  "jsonBody": "{\"ok\":true}"
                },
                "responseSnapshot": {
                  "statusCode": 200,
                  "statusText": "OK",
                  "bodyText": "{\"ok\":true}",
                  "timing": {
                    "totalMs": 8.4,
                    "stages": [{"index": 1, "name": "1. 前置准备", "durationMs": 1.0, "offsetMs": 0.0}]
                  }
                }
              }
            ]
        """.trimIndent()

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val legacyState = IdeaApiFoxSettingsState.State(
            activeEnvId = "local",
            envProfilesJson = """[{"id":"local","name":"本地开发 (直连)","variables":{"baseUrl":"http://localhost:63003/zhejiang"}}]""",
            networkSettingsJson = """{"proxyMode":"NO_PROXY"}""",
            globalAuthJson = """{"scope":"SINGLE_OVERRIDE","mode":"NONE","signatureTemplate":null,"oauth2":null}""",
            cookiesJson = """{"local":[{"enabled":true,"name":"JSESSIONID","value":"S1"}]}""",
            historyJson = legacyHistoryJson,
            savedEndpointsJson = legacySavedEndpointsJson
        )

        // 执行 loadState 后立即调用 getState()，完全复现 IntelliJ StateGetterImpl.archiveState 调用链
        settings.loadState(legacyState)
        val archived = settings.getState()
        assertNotSame("getState 每次应返回全新独立快照对象", legacyState, archived)
        assertTrue(archived.savedEndpointsJson.isNotBlank())
        assertTrue(archived.historyJson.isNotBlank())

        // 验证旧端点模型可安全访问 moduleName 及调用 deepCopy() 且可直接挂载到 EndpointTabPanel
        val loadedEp = settings.savedEndpoints["Spring MVC:demo.LegacyController#query"]
        assertNotNull(loadedEp)
        assertEquals("", loadedEp!!.moduleName)
        assertFalse(loadedEp.moduleName.isNotBlank())
        val copiedEp = loadedEp.deepCopy()
        assertEquals(1, copiedEp.queryParams.size)

        val panel = EndpointTabPanel(
            project = project,
            initialModel = copiedEp,
            onSyncFromSourceAsyncRequest = { _, cb -> cb(null) },
            onReDetectAsyncRequest = { _, cb -> cb(null) },
            onEnvUpdatedCallback = {}
        )
        assertEquals(HttpMethodType.GET, panel.syncModelFromUi().method)
        panel.restoreFromHistory(settings.historyRecords[1])
        assertTrue(panel.renderedResponseBodyText().contains("ok"))
    }

    fun testIdeaStyleConnectedEndpointTabsAndOverflowManagement() {
        // 1. 断言 IDEA 连接式标签新增背景色均 100% 不透明（alpha == 255）
        assertEquals(255, UiPalette.tabTrackBg.alpha)
        assertEquals(255, UiPalette.tabIdleBg.alpha)
        assertEquals(255, UiPalette.tabHoverBg.alpha)

        var selectedId: String? = null
        var closedId: String? = null
        var closedOthersAnchor: String? = null
        var closedRightAnchor: String? = null
        var closedAllTriggered = false

        val tabBar = ModernEndpointTabBar(
            onSelectTab = { selectedId = it },
            onCloseTab = { closedId = it },
            onNewTab = {},
            onCloseOthers = { closedOthersAnchor = it },
            onCloseRight = { closedRightAnchor = it },
            onCloseAll = { closedAllTriggered = true }
        )

        // 2. 验证少量标签（2 个）宽屏布局与精确左对齐基准 JBUI.scale(10)
        val twoTabs = listOf(
            ModernEndpointTabBar.TabEntry("t1", HttpMethodType.POST, "POST /putRetire/getPutRetireNameBatch", "zj-putretire"),
            ModernEndpointTabBar.TabEntry("t2", HttpMethodType.POST, "POST /zjSupply/saveFile", "zj-supply")
        )
        tabBar.setTabs(twoTabs, "t2")
        tabBar.setSize(800, com.intellij.util.ui.JBUI.scale(36))
        tabBar.doLayout()
        assertEquals(com.intellij.util.ui.JBUI.scale(10), tabBar.getFirstTabLeftXForTest())
        assertEquals(0, tabBar.getHiddenTabCountForTest())

        // 3. 验证多标签（8 个，含同名消歧）在 380px 窄宽下的溢出计数与离屏绘制
        val eightTabs = (1..8).map { idx ->
            val title = if (idx <= 2) "POST /common/saveFile" else "GET /service/endpointItemNumber$idx"
            ModernEndpointTabBar.TabEntry("e$idx", if (idx <= 2) HttpMethodType.POST else HttpMethodType.GET, title, "mod-$idx")
        }
        tabBar.setTabs(eightTabs, "e1")
        tabBar.setSize(380, com.intellij.util.ui.JBUI.scale(36))
        tabBar.doLayout()
        assertEquals(com.intellij.util.ui.JBUI.scale(10), tabBar.getFirstTabLeftXForTest())
        assertTrue("380px 下 8 个标签页应计算出隐藏标签数量 > 0", tabBar.getHiddenTabCountForTest() > 0)

        val canvas = java.awt.image.BufferedImage(380, com.intellij.util.ui.JBUI.scale(36), java.awt.image.BufferedImage.TYPE_INT_ARGB)
        tabBar.paint(canvas.createGraphics())

        // 确保未触发异常且回调变量完整受支持
        assertNull(selectedId)
        assertNull(closedId)
        assertNull(closedOthersAnchor)
        assertNull(closedRightAnchor)
        assertFalse(closedAllTriggered)
    }

    fun testMultipartFileAutoMimeTypeDetectionAndCurlExport() {
        val tempDir = Files.createTempDirectory("apifox-mime-test-").toFile().apply { deleteOnExit() }
        val pdfFile = File(tempDir, "contract.pdf").apply {
            writeBytes("%PDF-1.4 fake pdf".toByteArray(Charsets.US_ASCII))
            deleteOnExit()
        }
        val pngFile = File(tempDir, "logo.png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            deleteOnExit()
        }
        val binFile = File(tempDir, "payload.unknownbin").apply {
            writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
            deleteOnExit()
        }

        var capturedMultipartRaw = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path == "/upload-typed") {
                    capturedMultipartRaw = request.body.readUtf8()
                    MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val baseUrl = server.url("").toString().trimEnd('/')
        settings.getCurrentEnv().variables["baseUrl"] = baseUrl
        settings.getCurrentEnv().variables["uploadDir"] = tempDir.absolutePath

        val ep = ApiEndpointModel(
            endpointId = "test-multipart-mime",
            title = "上传类型识别",
            framework = "Spring MVC",
            method = HttpMethodType.POST,
            url = "{{baseUrl}}/upload-typed",
            bodyMode = BodyMode.FORM_DATA,
            formData = mutableListOf(
                FormFieldItem(true, "pdfDoc", FormFieldType.FILE, "{{uploadDir}}/contract.pdf", ""),
                FormFieldItem(true, "logoImg", FormFieldType.FILE, pngFile.absolutePath, ""),
                FormFieldItem(true, "rawBin", FormFieldType.FILE, binFile.absolutePath, "")
            )
        )

        val resp = HttpExecutorService.getInstance(project).executeBlocking(ep)
        assertEquals(200, resp.statusCode)
        assertTrue(capturedMultipartRaw.contains("filename=\"${pdfFile.name}\""))
        assertTrue(capturedMultipartRaw.contains("Content-Type: application/pdf"))
        assertTrue(capturedMultipartRaw.contains("filename=\"${pngFile.name}\""))
        assertTrue(capturedMultipartRaw.contains("Content-Type: image/png"))
        assertTrue(capturedMultipartRaw.contains("filename=\"${binFile.name}\""))
        assertTrue(capturedMultipartRaw.contains("Content-Type: application/octet-stream"))

        val curl = ExportAndCurlUtils.toCurlCommand(ep, settings.getCurrentEnv().variables)
        assertTrue(curl.contains(";type=application/pdf"))
        assertTrue(curl.contains(";type=image/png"))
    }

    fun testDebugModeDisablesReadTimeoutAndSupportsManualCancel() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/debug-breakpoint" -> MockResponse()
                        .setHeadersDelay(350, TimeUnit.MILLISECONDS)
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"resumed":true}""")
                    "/slow-cancel" -> MockResponse()
                        .setHeadersDelay(3000, TimeUnit.MILLISECONDS)
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"tooLate":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val executor = HttpExecutorService.getInstance(project)
        val baseUrl = server.url("").toString().trimEnd('/')
        settings.getCurrentEnv().variables["baseUrl"] = baseUrl

        val savedReadTimeout = settings.networkSettings.readTimeoutMs
        val savedDisableInDebug = settings.networkSettings.disableReadTimeoutInDebug
        try {
            assertEquals(30000L, executor.resolveEffectiveReadTimeoutMs(settings.networkSettings, debugActive = false))
            assertEquals(0L, executor.resolveEffectiveReadTimeoutMs(settings.networkSettings, debugActive = true))

            settings.networkSettings.readTimeoutMs = 120L
            settings.networkSettings.disableReadTimeoutInDebug = true

            val ep = ApiEndpointModel(
                endpointId = "test-debug-timeout",
                title = "断点调试接口",
                framework = "Spring MVC",
                method = HttpMethodType.GET,
                url = "{{baseUrl}}/debug-breakpoint"
            )

            // 1. 非 Debug 模式严格执行 120ms 读取超时
            val nonDebugResp = executor.executeBlocking(ep, debugActiveOverride = false)
            assertEquals(0, nonDebugResp.statusCode)
            assertTrue(nonDebugResp.bodyText.contains("timed out", ignoreCase = true) || nonDebugResp.bodyText.contains("timeout", ignoreCase = true))

            // 2. 开启 Debug 模式后自动禁用读取超时，等待 350ms 断点放行并正常拿到 200
            val debugResp = executor.executeBlocking(ep, debugActiveOverride = true)
            assertEquals(200, debugResp.statusCode)
            assertTrue(debugResp.bodyText.contains("resumed"))

            // 3. 验证用户手动点击「取消」中止请求
            settings.networkSettings.readTimeoutMs = 10_000L
            val slowEp = ep.copy(endpointId = "test-manual-cancel", url = "{{baseUrl}}/slow-cancel")
            val callRef = AtomicReference<Call?>(null)
            val future = executor.executeAsync(slowEp, callRef)
            val waitDeadline = System.currentTimeMillis() + 2_000L
            while (callRef.get() == null && System.currentTimeMillis() < waitDeadline) {
                Thread.sleep(20)
            }
            assertNotNull("应已捕获正在执行的 OkHttp Call 句柄", callRef.get())
            callRef.get()?.cancel()
            val cancelledResp = future.get(5, TimeUnit.SECONDS)
            assertEquals(0, cancelledResp.statusCode)
            assertEquals("已取消", cancelledResp.statusText)

            // 4. 验证发送/取消双态主按钮状态切换
            val sendBtn = PrimarySendButton()
            assertEquals("发送", sendBtn.text)
            sendBtn.setSendingState(true)
            assertEquals("取消", sendBtn.text)
            sendBtn.setCompactIconOnly(true)
            assertEquals("", sendBtn.text)
            sendBtn.setSendingState(false)
            sendBtn.setCompactIconOnly(false)
            assertEquals("发送", sendBtn.text)
        } finally {
            settings.networkSettings.readTimeoutMs = savedReadTimeout
            settings.networkSettings.disableReadTimeoutInDebug = savedDisableInDebug
        }
    }
}
