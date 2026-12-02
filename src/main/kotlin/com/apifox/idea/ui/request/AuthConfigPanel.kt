package com.apifox.idea.ui.request

import com.apifox.idea.auth.*
import com.apifox.idea.model.*
import com.apifox.idea.network.HttpExecutorService
import com.apifox.idea.storage.IdeaApiFoxSettingsState
import com.apifox.idea.ui.common.ApiFoxIcons
import com.apifox.idea.ui.common.PillItem
import com.apifox.idea.ui.common.SegmentedPillBar
import com.apifox.idea.ui.common.UiPalette
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ModalityUiUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.util.concurrent.CompletableFuture
import javax.swing.*

/**
 * 鉴权配置子页签：完整支持继承项目全局鉴权、单接口覆盖，以及 No Auth、JWT Bearer、自定义接口签名、OAuth 2.0、Cookie。
 */
class AuthConfigPanel(
    private val project: Project,
    private val modelProvider: () -> ApiEndpointModel,
    private val isGlobalEditor: Boolean = false,
    private val onOpenGlobalAuthDialog: (() -> Unit)? = null,
    private val onPromotedToGlobalAuth: (() -> Unit)? = null,
    private val onAuthChanged: (() -> Unit)? = null
) : JBPanel<AuthConfigPanel>(BorderLayout()) {

    private val modeLabel = JBLabel("鉴权方式:")
    private val modeCombo = ComboBox(AuthMode.entries.toTypedArray())
    private val scopePillBar = SegmentedPillBar(
        items = listOf(
            PillItem(AuthScope.INHERIT_GLOBAL, "继承全局 Auth", "继承全局", "自动复用项目全局 Auth 鉴权配置"),
            PillItem(AuthScope.SINGLE_OVERRIDE, "单接口覆盖", "单接口", "仅当前接口使用独立鉴权配置（如免鉴权）")
        ),
        initialSelected = AuthScope.INHERIT_GLOBAL
    ) { chosen ->
        if (!loading && !isGlobalEditor) {
            modelProvider().authConfig.scope = chosen
            refreshDisplay()
            onAuthChanged?.invoke()
        }
    }
    private val inheritedSummaryLabel = JBLabel("")
    private val configGlobalBtn = JButton("配置全局", ApiFoxIcons.settingsGear(13) { JBColor.foreground() }).apply {
        isFocusPainted = false
        margin = JBUI.insets(2, 8)
        toolTipText = "打开项目全局鉴权配置窗口（所有继承全局鉴权的接口都会自动使用此处配置）"
    }
    private val promoteToGlobalBtn = JButton("设为全局", ApiFoxIcons.arrowUp(13) { UiPalette.primaryBlue }).apply {
        isFocusPainted = false
        margin = JBUI.insets(2, 8)
        toolTipText = "将当前表单配置提升为项目全局鉴权，并将当前及未单独配置鉴权的接口切换为继承全局"
    }
    private val cardLayout = CardLayout()
    private val cardContainer = JPanel(cardLayout)

    // Bearer 组件
    private val bearerTokenField = JBTextField()
    private val bearerHeaderField = JBTextField("Authorization")
    private val bearerPrefixField = JBTextField("Bearer ")
    private val inspectJwtBtn = JButton("离线解码巡检").apply { isFocusPainted = false }
    private val jwtStatusLabel = JBLabel("等待输入 JWT 令牌...")
    private val jwtDecodeArea = JBTextArea(6, 40).apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
    }

    // 签名组件
    private val sigSubModeCombo = ComboBox(SignatureSubMode.entries.toTypedArray())
    private val sigCardLayout = CardLayout()
    private val sigCardPanel = JPanel(sigCardLayout)
    private val appKeyField = JBTextField()
    private val appSecretField = JBTextField()
    private val sigAlgoCombo = ComboBox(DigestAlgo.entries.toTypedArray())
    private val tsUnitCombo = ComboBox(TimestampUnit.entries.toTypedArray())
    private val sigLocationCombo = ComboBox(SignatureTargetLocation.entries.toTypedArray())
    private val signHeaderNameField = JBTextField("X-Sign")
    private val sigQueryCheck = JBCheckBox("参与 Query ASCII 排序", true)
    private val sigBodyCheck = JBCheckBox("参与 Body 摘要", true)
    private val sigPreviewBtn = JButton("生成签名预览").apply { isFocusPainted = false }
    private val sigPreviewLabel = JBTextArea(2, 40).apply {
        isEditable = false
        lineWrap = true
        font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
    }
    private val groovyTestRunBtn = JButton("试运行脚本").apply { isFocusPainted = false }
    private val groovyEditor = JBTextArea(7, 50).apply {
        font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
    }

    // OAuth2 组件
    private val grantTypeCombo = ComboBox(OAuthGrantType.entries.toTypedArray())
    private val oauthAuthUrlField = JBTextField()
    private val oauthTokenUrlField = JBTextField()
    private val oauthClientIdField = JBTextField()
    private val oauthClientSecretField = JBTextField()
    private val oauthCallbackPortField = JBTextField("54321")
    private val oauthAutoRefreshCheck = JBCheckBox("收到 401 时使用 refresh_token 自动静默续期并重发", true)
    private val oauthFetchBtn = JButton("立即获取内网 Token").apply { isFocusPainted = false }
    private val oauthTokenStatusLabel = JBLabel("当前未获取 OAuth2 令牌")

    // Cookie 面板
    private val cookieSummaryArea = JBTextArea(6, 40).apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
    }

    private var loading = false

    init {
        border = JBUI.Borders.empty(6)
        configureComboRenderers()

        val topBar = JPanel(WrapLayoutFlow()).apply {
            isOpaque = false
            if (isGlobalEditor) {
                add(JBLabel("全局默认鉴权配置（所有继承接口自动共用）：").apply {
                    foreground = UiPalette.primaryBlue
                })
                add(modeLabel)
                add(modeCombo)
            } else {
                add(scopePillBar)
                add(modeLabel)
                add(modeCombo)
                add(inheritedSummaryLabel)
                add(configGlobalBtn)
                add(promoteToGlobalBtn)
            }
        }

        cardContainer.add(buildNoneCard(), AuthMode.NONE.name)
        cardContainer.add(buildBearerCard(), AuthMode.BEARER.name)
        cardContainer.add(buildSignatureCard(), AuthMode.SIGNATURE.name)
        cardContainer.add(buildOAuth2Card(), AuthMode.OAUTH2.name)
        cardContainer.add(buildCookieCard(), AuthMode.COOKIE.name)

        add(topBar, BorderLayout.NORTH)
        add(cardContainer, BorderLayout.CENTER)

        configGlobalBtn.addActionListener { onOpenGlobalAuthDialog?.invoke() }
        promoteToGlobalBtn.addActionListener { promoteCurrentToGlobal() }

        modeCombo.addActionListener {
            if (!loading) {
                val selected = modeCombo.selectedItem as AuthMode
                modelProvider().authConfig.mode = selected
                cardLayout.show(cardContainer, selected.name)
                if (selected == AuthMode.BEARER) refreshJwtInspect()
                if (selected == AuthMode.COOKIE) refreshCookieSummary()
                onAuthChanged?.invoke()
            }
        }
    }

    private class WrapLayoutFlow : FlowLayout(LEFT, JBUI.scale(8), JBUI.scale(4)) {
        override fun preferredLayoutSize(target: java.awt.Container): java.awt.Dimension = layoutSize(target, true)
        override fun minimumLayoutSize(target: java.awt.Container): java.awt.Dimension = layoutSize(target, false)
        private fun layoutSize(target: java.awt.Container, preferred: Boolean): java.awt.Dimension {
            synchronized(target.treeLock) {
                val targetWidth = target.width.takeIf { it > 0 } ?: Int.MAX_VALUE
                val insets = target.insets
                val maxWidth = targetWidth - (insets.left + insets.right + hgap * 2)
                var dim = java.awt.Dimension(0, 0)
                var rowWidth = 0
                var rowHeight = 0
                for (i in 0 until target.componentCount) {
                    val m = target.getComponent(i)
                    if (m.isVisible) {
                        val d = if (preferred) m.preferredSize else m.minimumSize
                        if (rowWidth + d.width > maxWidth && rowWidth > 0) {
                            dim.width = maxOf(dim.width, rowWidth)
                            dim.height += rowHeight + vgap
                            rowWidth = 0
                            rowHeight = 0
                        }
                        if (rowWidth != 0) rowWidth += hgap
                        rowWidth += d.width
                        rowHeight = maxOf(rowHeight, d.height)
                    }
                }
                dim.width = maxOf(dim.width, rowWidth) + insets.left + insets.right + hgap * 2
                dim.height += rowHeight + insets.top + insets.bottom + vgap * 2
                return dim
            }
        }
    }

    fun refreshDisplay() {
        loadFromModel(modelProvider().authConfig)
    }

    fun loadFromModel(auth: AuthConfig) {
        loading = true
        try {
            val settings = IdeaApiFoxSettingsState.getInstance(project)
            val effectiveScope = if (isGlobalEditor) {
                AuthScope.SINGLE_OVERRIDE
            } else if (auth.scope == AuthScope.INHERIT_GROUP) {
                AuthScope.INHERIT_GLOBAL
            } else {
                auth.scope
            }
            val inherited = !isGlobalEditor && effectiveScope != AuthScope.SINGLE_OVERRIDE
            val displayAuth = if (inherited) settings.globalAuth else auth

            if (!isGlobalEditor) {
                scopePillBar.setSelected(effectiveScope, fireCallback = false)
                val globalMode = settings.globalAuth.mode
                inheritedSummaryLabel.isVisible = inherited
                configGlobalBtn.isVisible = inherited
                modeLabel.isVisible = !inherited
                modeCombo.isVisible = !inherited
                promoteToGlobalBtn.isVisible = !inherited
                if (inherited) {
                    if (globalMode == AuthMode.NONE) {
                        inheritedSummaryLabel.text = "当前全局 Auth: [无需鉴权]"
                        inheritedSummaryLabel.foreground = JBColor.GRAY
                    } else {
                        inheritedSummaryLabel.text = "● 生效中: [${globalMode.label}]"
                        inheritedSummaryLabel.foreground = UiPalette.successGreen
                    }
                }
            }

            modeCombo.selectedItem = displayAuth.mode
            cardLayout.show(cardContainer, displayAuth.mode.name)

            bearerTokenField.text = displayAuth.bearerToken
            bearerHeaderField.text = displayAuth.bearerHeaderName
            bearerPrefixField.text = displayAuth.bearerPrefix

            sigSubModeCombo.selectedItem = displayAuth.signatureSubMode
            sigCardLayout.show(sigCardPanel, displayAuth.signatureSubMode.name)
            appKeyField.text = displayAuth.signatureTemplate.appKey
            appSecretField.text = displayAuth.signatureTemplate.appSecret
            sigAlgoCombo.selectedItem = displayAuth.signatureTemplate.digestAlgo
            tsUnitCombo.selectedItem = displayAuth.signatureTemplate.timestampUnit
            sigLocationCombo.selectedItem = displayAuth.signatureTemplate.targetLocation
            signHeaderNameField.text = displayAuth.signatureTemplate.signField
            sigQueryCheck.isSelected = displayAuth.signatureTemplate.includeQuerySorted
            sigBodyCheck.isSelected = displayAuth.signatureTemplate.includeBody
            groovyEditor.text = displayAuth.groovyScript

            grantTypeCombo.selectedItem = displayAuth.oauth2.grantType
            oauthAuthUrlField.text = displayAuth.oauth2.authUrl
            oauthTokenUrlField.text = displayAuth.oauth2.tokenUrl
            oauthClientIdField.text = displayAuth.oauth2.clientId
            oauthClientSecretField.text = displayAuth.oauth2.clientSecret
            oauthCallbackPortField.text = displayAuth.oauth2.callbackPort.toString()
            oauthAutoRefreshCheck.isSelected = displayAuth.oauth2.autoRefreshOn401
            oauthTokenStatusLabel.text = if (displayAuth.oauth2.accessToken.isNotBlank()) {
                "已持有令牌: ${displayAuth.oauth2.accessToken.take(16)}..."
            } else {
                "当前未获取 OAuth2 令牌"
            }

            setDetailInputsEditable(!inherited)
            refreshJwtInspect()
            refreshSignaturePreview(displayAuth)
            refreshCookieSummary()
        } finally {
            loading = false
        }
    }

    fun saveToModel(auth: AuthConfig) {
        if (!isGlobalEditor) {
            val chosenScope = scopePillBar.getSelected()
            auth.scope = chosenScope
            // 若当前处于继承全局模式，则仅保存 scope，不把全局字段覆盖写回单接口
            if (chosenScope != AuthScope.SINGLE_OVERRIDE) {
                return
            }
        } else {
            auth.scope = AuthScope.SINGLE_OVERRIDE
        }
        writeFieldsToAuth(auth)
    }

    private fun writeFieldsToAuth(auth: AuthConfig) {
        auth.mode = modeCombo.selectedItem as AuthMode
        auth.bearerToken = bearerTokenField.text.trim()
        auth.bearerHeaderName = bearerHeaderField.text.trim().ifEmpty { "Authorization" }
        auth.bearerPrefix = bearerPrefixField.text

        auth.signatureSubMode = sigSubModeCombo.selectedItem as SignatureSubMode
        auth.signatureTemplate.apply {
            this.appKey = this@AuthConfigPanel.appKeyField.text.trim()
            this.appSecret = this@AuthConfigPanel.appSecretField.text.trim()
            this.digestAlgo = sigAlgoCombo.selectedItem as DigestAlgo
            this.timestampUnit = tsUnitCombo.selectedItem as TimestampUnit
            this.targetLocation = sigLocationCombo.selectedItem as SignatureTargetLocation
            this.signField = signHeaderNameField.text.trim().ifEmpty { "X-Sign" }
            this.includeQuerySorted = sigQueryCheck.isSelected
            this.includeBody = sigBodyCheck.isSelected
        }
        auth.groovyScript = groovyEditor.text

        auth.oauth2.apply {
            grantType = grantTypeCombo.selectedItem as OAuthGrantType
            authUrl = oauthAuthUrlField.text.trim()
            tokenUrl = oauthTokenUrlField.text.trim()
            clientId = oauthClientIdField.text.trim()
            clientSecret = oauthClientSecretField.text.trim()
            callbackPort = oauthCallbackPortField.text.trim().toIntOrNull() ?: 54321
            autoRefreshOn401 = oauthAutoRefreshCheck.isSelected
        }
    }

    private fun promoteCurrentToGlobal() {
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val promoted = settings.globalAuth.deepCopy()
        writeFieldsToAuth(promoted)
        promoted.scope = AuthScope.SINGLE_OVERRIDE
        settings.globalAuth = promoted
        settings.applyGlobalAuthInheritance(forceAll = false)
        modelProvider().authConfig.scope = AuthScope.INHERIT_GLOBAL
        settings.persistSecretsToVault()
        refreshDisplay()
        onPromotedToGlobalAuth?.invoke()
        Messages.showInfoMessage(
            project,
            "已将当前鉴权配置 [${promoted.mode.label}] 设为项目全局 Auth，当前接口及未单独覆盖的接口将自动继承使用。",
            "全局 Auth 设置成功"
        )
    }

    private fun setDetailInputsEditable(editable: Boolean) {
        bearerTokenField.isEnabled = editable
        bearerHeaderField.isEnabled = editable
        bearerPrefixField.isEnabled = editable
        sigSubModeCombo.isEnabled = editable
        appKeyField.isEnabled = editable
        appSecretField.isEnabled = editable
        sigAlgoCombo.isEnabled = editable
        tsUnitCombo.isEnabled = editable
        sigLocationCombo.isEnabled = editable
        signHeaderNameField.isEnabled = editable
        sigQueryCheck.isEnabled = editable
        sigBodyCheck.isEnabled = editable
        groovyEditor.isEditable = editable
        groovyTestRunBtn.isEnabled = editable
        grantTypeCombo.isEnabled = editable
        oauthAuthUrlField.isEnabled = editable
        oauthTokenUrlField.isEnabled = editable
        oauthClientIdField.isEnabled = editable
        oauthClientSecretField.isEnabled = editable
        oauthCallbackPortField.isEnabled = editable
        oauthAutoRefreshCheck.isEnabled = editable
        oauthFetchBtn.isEnabled = editable
    }

    private fun buildNoneCard(): JPanel {
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(16)
            add(JBLabel("当前接口显式免鉴权（适用于登录、健康检查或公开接口）").apply {
                foreground = JBColor.GRAY
            }, BorderLayout.NORTH)
        }
    }

    private fun buildBearerCard(): JPanel {
        val panel = JPanel(BorderLayout(8, 8)).apply { border = JBUI.Borders.empty(8) }
        val form = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(3, 4)
        }

        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0.0
        form.add(JBLabel("Token 值 (支持 {{access_token}}):"), gbc)
        gbc.gridx = 1; gbc.weightx = 1.0
        form.add(bearerTokenField, gbc)

        val inspectBtn = inspectJwtBtn
        gbc.gridx = 2; gbc.weightx = 0.0
        form.add(inspectBtn, gbc)

        gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0.0
        form.add(JBLabel("Header 名称 / 前缀:"), gbc)
        val hpRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            bearerHeaderField.columns = 14
            bearerPrefixField.columns = 10
            add(bearerHeaderField)
            add(JBLabel("前缀:"))
            add(bearerPrefixField)
            add(jwtStatusLabel)
        }
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1.0
        form.add(hpRow, gbc)

        inspectBtn.addActionListener { refreshJwtInspect() }
        panel.add(form, BorderLayout.NORTH)
        panel.add(JBScrollPane(jwtDecodeArea), BorderLayout.CENTER)
        return panel
    }

    private fun refreshJwtInspect() {
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val resolved = VariableInterpolator.interpolate(bearerTokenField.text, settings.getCurrentEnv().variables)
        val res = JwtOfflineInspector.inspect(resolved)
        if (!res.validFormat) {
            jwtStatusLabel.text = "● ${res.error}"
            jwtStatusLabel.foreground = JBColor.GRAY
            jwtDecodeArea.text = "提示：输入标准三段式 JWT 或通过登录接口后置提取刷新 {{access_token}} 后，可在此纯本地解码 Payload。"
        } else {
            jwtStatusLabel.text = if (res.isExpired) {
                "● 已过期 (${res.expiresAtText})"
            } else {
                "● 令牌有效 (${res.remainingText} · 到期 ${res.expiresAtText})"
            }
            jwtStatusLabel.foreground = if (res.isExpired) JBColor.RED else JBColor(0x2EAD64, 0x4EC983)
            jwtDecodeArea.text = "=== Header ===\n${res.headerJson}\n\n=== Payload ===\n${res.payloadJson}"
        }
    }

    private fun buildSignatureCard(): JPanel {
        val panel = JPanel(BorderLayout(6, 6)).apply { border = JBUI.Borders.empty(6) }
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
            add(JBLabel("加签模式:"))
            add(sigSubModeCombo)
        }

        // 模板模式
        val tplPanel = JPanel(BorderLayout(6, 6))
        val grid = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(3, 4)
        }
        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0.0; grid.add(JBLabel("AppKey:"), gbc)
        gbc.gridx = 1; gbc.weightx = 0.5; grid.add(appKeyField, gbc)
        gbc.gridx = 2; gbc.weightx = 0.0; grid.add(JBLabel("AppSecret:"), gbc)
        gbc.gridx = 3; gbc.weightx = 0.5; grid.add(appSecretField, gbc)

        gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0.0; grid.add(JBLabel("算法:"), gbc)
        gbc.gridx = 1; gbc.weightx = 0.5; grid.add(sigAlgoCombo, gbc)
        gbc.gridx = 2; gbc.weightx = 0.0; grid.add(JBLabel("时间戳精度:"), gbc)
        gbc.gridx = 3; gbc.weightx = 0.5; grid.add(tsUnitCombo, gbc)

        gbc.gridx = 0; gbc.gridy = 2; gbc.weightx = 0.0; grid.add(JBLabel("注入位置:"), gbc)
        gbc.gridx = 1; gbc.weightx = 0.5; grid.add(sigLocationCombo, gbc)
        gbc.gridx = 2; gbc.weightx = 0.0; grid.add(JBLabel("签名字段名:"), gbc)
        gbc.gridx = 3; gbc.weightx = 0.5; grid.add(signHeaderNameField, gbc)

        val optsRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            add(sigQueryCheck)
            add(sigBodyCheck)
            sigPreviewBtn.addActionListener {
                saveToModel(modelProvider().authConfig)
                refreshSignaturePreview()
            }
            add(sigPreviewBtn)
        }
        gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 4; gbc.weightx = 1.0
        grid.add(optsRow, gbc)

        tplPanel.add(grid, BorderLayout.NORTH)
        tplPanel.add(JBScrollPane(sigPreviewLabel), BorderLayout.CENTER)

        // Groovy 沙箱模式
        val groovyPanel = JPanel(BorderLayout(4, 4))
        val groovyBar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
            add(JBLabel("支持 pm.method/path/headers/queryParams/body/env 与 crypto.md5/sha256/hmacSha256/sm3/rsaSign"))
            groovyTestRunBtn.addActionListener {
                val settings = IdeaApiFoxSettingsState.getInstance(project)
                val ctx = MutableRequestContext(
                    method = modelProvider().method.name,
                    url = "http://127.0.0.1:8080/demo",
                    env = settings.getCurrentEnv().variables.toMutableMap()
                )
                runCatching {
                    SignatureAuthProcessor.runGroovyScript(groovyEditor.text, ctx)
                    Messages.showInfoMessage(project, "脚本试运行成功！注入 Headers: ${ctx.headers}", "Groovy 加签沙箱")
                }.onFailure {
                    Messages.showErrorDialog(project, "脚本运行失败: ${it.message}", "Groovy 加签沙箱")
                }
            }
            add(groovyTestRunBtn)
        }
        groovyPanel.add(groovyBar, BorderLayout.NORTH)
        groovyPanel.add(JBScrollPane(groovyEditor), BorderLayout.CENTER)

        sigCardPanel.add(tplPanel, SignatureSubMode.TEMPLATE.name)
        sigCardPanel.add(groovyPanel, SignatureSubMode.GROOVY.name)
        sigSubModeCombo.addActionListener {
            if (!loading) {
                val sub = sigSubModeCombo.selectedItem as SignatureSubMode
                modelProvider().authConfig.signatureSubMode = sub
                sigCardLayout.show(sigCardPanel, sub.name)
            }
        }

        panel.add(top, BorderLayout.NORTH)
        panel.add(sigCardPanel, BorderLayout.CENTER)
        return panel
    }

    private fun refreshSignaturePreview(authOverride: AuthConfig? = null) {
        val model = modelProvider()
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val tpl = (authOverride ?: if (!isGlobalEditor && model.authConfig.scope != AuthScope.SINGLE_OVERRIDE) {
            settings.globalAuth
        } else {
            model.authConfig
        }).signatureTemplate
        val ctx = MutableRequestContext(
            method = model.method.name,
            url = "http://127.0.0.1:8080/preview",
            queryParams = model.queryParams.filter { it.enabled }.associate { it.name to it.value }.toMutableMap(),
            body = model.jsonBody,
            env = settings.getCurrentEnv().variables.toMutableMap()
        )
        val preview = SignatureAuthProcessor.previewTemplate(tpl, ctx)
        sigPreviewLabel.text = "待签串: ${preview.canonicalString}\n${preview.injectedField}: ${preview.signatureValue}"
    }

    private fun buildOAuth2Card(): JPanel {
        val panel = JPanel(BorderLayout(6, 6)).apply { border = JBUI.Borders.empty(8) }
        val grid = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(3, 4)
        }
        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0.0; grid.add(JBLabel("授权模式:"), gbc)
        gbc.gridx = 1; gbc.weightx = 0.5; grid.add(grantTypeCombo, gbc)
        gbc.gridx = 2; gbc.weightx = 0.0; grid.add(JBLabel("本地回环端口 (127.0.0.1):"), gbc)
        gbc.gridx = 3; gbc.weightx = 0.5; grid.add(oauthCallbackPortField, gbc)

        gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0.0; grid.add(JBLabel("Auth URL:"), gbc)
        gbc.gridx = 1; gbc.weightx = 0.5; grid.add(oauthAuthUrlField, gbc)
        gbc.gridx = 2; gbc.weightx = 0.0; grid.add(JBLabel("Token URL:"), gbc)
        gbc.gridx = 3; gbc.weightx = 0.5; grid.add(oauthTokenUrlField, gbc)

        gbc.gridx = 0; gbc.gridy = 2; gbc.weightx = 0.0; grid.add(JBLabel("Client ID:"), gbc)
        gbc.gridx = 1; gbc.weightx = 0.5; grid.add(oauthClientIdField, gbc)
        gbc.gridx = 2; gbc.weightx = 0.0; grid.add(JBLabel("Client Secret:"), gbc)
        gbc.gridx = 3; gbc.weightx = 0.5; grid.add(oauthClientSecretField, gbc)

        val bottomRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(oauthAutoRefreshCheck)
            oauthFetchBtn.addActionListener { triggerOAuth2Fetch(oauthFetchBtn) }
            add(oauthFetchBtn)
            add(oauthTokenStatusLabel)
        }
        panel.add(grid, BorderLayout.NORTH)
        panel.add(bottomRow, BorderLayout.CENTER)
        return panel
    }

    private fun triggerOAuth2Fetch(btn: JButton) {
        val model = modelProvider()
        saveToModel(model.authConfig)
        val settings = IdeaApiFoxSettingsState.getInstance(project)
        val client = HttpExecutorService.getInstance(project)
            .buildOkHttpClient(settings.networkSettings, EnvironmentCookieJar(settings))

        btn.isEnabled = false
        oauthTokenStatusLabel.text = "正在执行内网授权获取..."
        CompletableFuture.supplyAsync {
            OAuth2AuthManager.obtainToken(model.authConfig.oauth2, settings.getCurrentEnv().variables, client)
        }.whenComplete { result, err ->
            ModalityUiUtil.invokeLaterIfNeeded(ModalityState.defaultModalityState()) {
                btn.isEnabled = true
                if (err != null) {
                    oauthTokenStatusLabel.text = "获取失败: ${err.cause?.message ?: err.message}"
                    oauthTokenStatusLabel.foreground = JBColor.RED
                } else {
                    model.authConfig.oauth2.accessToken = result.accessToken
                    if (!result.refreshToken.isNullOrBlank()) {
                        model.authConfig.oauth2.refreshToken = result.refreshToken
                    }
                    model.authConfig.oauth2.expiresAtEpochMs = System.currentTimeMillis() + result.expiresInSeconds * 1000L
                    oauthTokenStatusLabel.text = "已获取令牌: ${result.accessToken.take(18)}..."
                    oauthTokenStatusLabel.foreground = JBColor(0x2EAD64, 0x4EC983)
                }
            }
        }
    }

    private fun buildCookieCard(): JPanel {
        return JPanel(BorderLayout(6, 6)).apply {
            border = JBUI.Borders.empty(8)
            add(JBLabel("当前环境生效中的会话 Cookie（由 EnvironmentCookieJar 自动捕获与随同域请求附带）："), BorderLayout.NORTH)
            add(JBScrollPane(cookieSummaryArea), BorderLayout.CENTER)
        }
    }

    fun refreshCookieSummary() {
        val cookies = IdeaApiFoxSettingsState.getInstance(project).getEnvCookies()
        if (cookies.isEmpty()) {
            cookieSummaryArea.text = "当前环境暂无缓存 Cookie。先调用一次登录接口或通过顶部 [Cookies 管理] 手动添加即可生效。"
        } else {
            cookieSummaryArea.text = cookies.joinToString("\n") { c ->
                val flag = if (c.enabled) "[启用]" else "[禁用]"
                "$flag ${c.name}=${c.value}  (Domain=${c.domain}, Path=${c.path}, HttpOnly=${c.httpOnly})"
            }
        }
    }

    private fun configureComboRenderers() {
        modeCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                super.getListCellRendererComponent(list, (value as? AuthMode)?.label ?: value, index, isSelected, cellHasFocus)
        }
        sigSubModeCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                super.getListCellRendererComponent(list, (value as? SignatureSubMode)?.label ?: value, index, isSelected, cellHasFocus)
        }
        sigAlgoCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                super.getListCellRendererComponent(list, (value as? DigestAlgo)?.label ?: value, index, isSelected, cellHasFocus)
        }
        tsUnitCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                super.getListCellRendererComponent(list, (value as? TimestampUnit)?.label ?: value, index, isSelected, cellHasFocus)
        }
        sigLocationCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                super.getListCellRendererComponent(list, (value as? SignatureTargetLocation)?.label ?: value, index, isSelected, cellHasFocus)
        }
        grantTypeCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
                super.getListCellRendererComponent(list, (value as? OAuthGrantType)?.label ?: value, index, isSelected, cellHasFocus)
        }
    }
}
