# IdeaApiFox

[![Version](https://img.shields.io/badge/version-1.1.5-blue.svg)](https://github.com/OscaLibra/idea-api-fox/releases/tag/v1.1.5)
[![IntelliJ IDEA](https://img.shields.io/badge/IntelliJ%20IDEA-2024.2%2B%20~%202026.x-orange.svg)](https://www.jetbrains.com/idea/)
[![Target JDK](https://img.shields.io/badge/Target%20Project%20JDK-1.8%2B-green.svg)](#兼容性说明)
[![Offline Ready](https://img.shields.io/badge/Offline-100%25%20Air--Gapped-brightgreen.svg)](#离线内网适配)

专为 **Java / Kotlin 后端研发**与**政企内网环境**打造的 IntelliJ IDEA 内置多框架全链路 API 调试插件。零云端依赖、零外网遥测，在 IDE 右侧工具栏内即可一站式完成接口源码解析、智能端口与 Nacos 配置探测、复杂参数推导、企业级鉴权签名、请求发送及 7 阶段高精度耗时诊断。

---

## 一、项目描述

在日常微服务开发与内网调试中，开发者往往需要在 IDE 与独立桌面抓包/接口工具之间频繁切换、手动维护端口和 `context-path`、逐个复制令牌或拼接复杂网关签名。**IdeaApiFox** 将完整调试链路直接嵌入 IntelliJ IDEA，通过静态代码分析（PSI / UAST）与运行时感知深度融合，实现从源码定义到网络响应的全流程闭环。

### 核心特性

1. **多框架静态解析与源码双向跳转**
   - 原生支持 **Spring MVC / Spring Boot**、**Spring Cloud OpenFeign**、**JAX-RS**（兼容 `javax.ws.rs` 与 `jakarta.ws.rs`）、**Solon** 框架，同时支持 **Java** 与 **Kotlin** 源码。
   - **代码 → 调试面板**：支持行号图标一键调起、右键菜单、快捷键及全工程接口路由树搜索。
   - **调试面板 → 源码**：支持从任意调试标签页一键定位并跳转回对应的 Controller / Feign 接口方法定义处（即使手工创建的 URL 也支持路径回溯匹配）。

2. **五级智能端口、Context-Path 与 Nacos 配置探测**
   - 具备严格的多微服务模块隔离机制，彻底避免同一工程下多个服务并发启动时的端口缓存串扰。
   - 按以下 5 级优先级自动推导真实目标地址：
     1. **运行期进程实时感知**：自动捕获控制台启动输出与本地 JVM JMX MBean 暴露的实际监听端口与 `context-path`；
     2. **IDEA Run/Debug 启动配置**：解析 `--server.port`、`--spring.profiles.active` 等 VM 与程序参数；
     3. **Nacos 配置中心免启动拉取**：无需启动服务即可按需直连 Nacos OpenAPI 拉取 YAML / Properties 配置（支持多文档 `on-profile` 隔离、Maven `@...@` 过滤与 `${...}` 占位符解析、账密鉴权及匿名降级）；
     4. **本地多模块配置文件解析**：沿模块依赖拓扑自动扫描 `bootstrap` / `application` 等 `.yml` / `.yaml` / `.properties`；
     5. **环境变量兜底**：自动回落至当前选中环境的 `{{baseUrl}}`。

3. **全类型参数推导与嵌套泛型 JSON 生成**
   - 自动识别并填充 `{pathVar}` 路径变量、Query 参数（支持标量类型与复杂 POJO 对象属性自动展平）、Header 请求头及 Multipart 文件上传参数（识别 `MultipartFile`、`UploadedFile`、`@FormDataParam`）。
   - 支持 `@RequestBody` 复杂嵌套泛型 DTO/VO 结构的递归展开与 JSON 示例报文生成，内置循环引用防护。

4. **四大企业级鉴权与项目全局继承**
   - 支持配置一次**项目全局默认鉴权**并在全项目接口自动继承生效，同时允许单个接口（如登录、健康检查）切换为独立覆盖或豁免；所有敏感凭据（密钥、Client Secret、密码等）均通过 IntelliJ 原生 `PasswordSafe` 加密存储于系统凭据库。
   - **JWT Bearer**：自动注入 `Authorization: Bearer <token>`，内置离线 Header / Payload 解码与过期时间检查。
   - **自定义网关签名**：提供可视化签名模板（支持 MD5 / SHA-256 / HMAC-SHA256 常见拼接规则）以及 **Groovy 脚本沙箱**（内置 `pm` 上下文对象及国密 **SM3**、`RSA`、`AES` 等加密工具库）。
   - **OAuth 2.0**：支持 Authorization Code + PKCE（纯本机 `127.0.0.1` 回环回调，无需公网域名）、Client Credentials 与 Password 模式，支持 `401` 状态码自动静默刷新 Token 并重放请求。
   - **环境隔离 Cookie 会话池 & 后置变量提取**：按环境隔离管理 Session / Cookie；支持在 `后置提取` 中通过 JSONPath（如 `$.data.token`）或响应头自动提取值写入环境变量（如 `{{access_token}}`）。

5. **7 阶段高精度耗时瀑布图与本地历史回溯**
   - 基于 `System.nanoTime()` 与 `OkHttp EventListener` 精确统计 **前置准备/签名 → DNS 解析 → TCP 连接 → TLS 握手 → 请求体发送 → 首字节等待（TTFB） → 响应体下载** 7 个阶段的亚毫秒级耗时，直观展示 Keep-Alive 连接复用与 TLS 加密套件详情。
   - 自动保存最近 80 条本地请求历史快照，支持分栏预览与一键全量还原（完整恢复 URL、参数、请求头、请求体、响应报文与 7 阶段耗时瀑布图）。

6. **纯离线内网适配与协作导出**
   - 纯离线 `.zip` 安装包开箱即用，不产生任何外网请求或遥测数据。
   - 支持环境级一键忽略内网自签名 SSL 证书、配置 HTTP / SOCKS5 代理、一键复制携带已解析鉴权头的完整 `cURL` 命令，以及离线 JSON 配置文件的导入导出。

---

### 兼容性说明

| 项目 | 兼容范围 | 说明 |
| :--- | :--- | :--- |
| **宿主 IDE** | IntelliJ IDEA `2024.2` ~ `2026.x`（`sinceBuild = 242`，不限制最高版本） | 兼容 Community 与 Ultimate 版本 |
| **被调试目标工程** | JDK `1.8` 及以上任意 Java / Kotlin 业务工程 | 插件运行于 IDE 宿主 JVM，与业务工程编译版本解耦 |
| **源码编译要求** | JDK `21` + Gradle `9.1.0` | 仅在从源码自行打包时需要 JDK 21 |

---

## 二、安装方式

### 方式一：通过 Release 离线包安装（推荐）

1. 前往本仓库 [Releases 页面](https://github.com/OscaLibra/idea-api-fox/releases) 下载最新离线安装包（例如 `idea-api-fox-1.1.5.zip`）。
2. 打开 IntelliJ IDEA，进入 `Settings`（macOS 为 `Preferences`） -> `Plugins`。
3. 点击插件页右上角的齿轮图标 `⚙️` -> 选择 **`Install Plugin from Disk...`**。
4. 选中下载好的 `.zip` 压缩包完成安装，根据提示重启或直接启用即可在 IDE 右侧边栏看到 **IdeaApiFox** 图标。

### 方式二：从源码自行构建

如需二次开发或自行打包离线安装文件，请确保本机已配置 **JDK 21**：

```bash
git clone https://github.com/OscaLibra/idea-api-fox.git
cd idea-api-fox

# macOS / Linux
./gradlew buildPlugin

# Windows PowerShell / CMD
.\gradlew.bat buildPlugin
```

构建完成后，生成的离线安装包位于 `build/distributions/idea-api-fox-1.1.5.zip`。如需运行单元测试与集成测试，可执行：

```bash
./gradlew test
```

---

## 三、使用方式

### 3.1 源码与调试面板双向跳转

#### 从代码跳转到调试面板（4 种入口）
1. **行号槽图标**：打开任意 Controller、OpenFeign Client、JAX-RS 或 Solon 接口类，点击接口方法左侧的绿色运行图标即可立即在右侧面板生成并打开调试页签。
2. **编辑器右键菜单**：光标置于接口方法内，右键选择 **`发送到 IdeaApiFox 调试`**。
3. **快捷键触发**：光标置于接口方法内，按下 **`Alt + Shift + R`**。
4. **全工程接口路由树搜索**：点击 IdeaApiFox 面板右上角的**放大镜搜索图标**，按模块、路径或方法名快速检索工程内所有接口，双击即可打开调试。

#### 从调试面板跳回源码位置（3 种方式）
1. 点击 URL 地址栏右侧内置的**靶心定位图标**。
2. 直接**双击**顶部对应的接口标签页卡片。
3. **右键点击**接口标签页，在弹出的菜单中选择 **`跳转到源码位置`**。

> **提示**：即使是点击 `+` 手工输入的请求 URL，只要路径与工程内某个接口路由匹配（自动兼容 `{pathVar}` 与 `context-path` 前缀），同样支持一键定位跳回对应的 Controller 方法。

---

### 3.2 多接口标签页管理

顶部标签栏采用 IDEA 编辑器原生卡片式交互体验：
- **新建空白请求**：点击标签栏右侧的 **`+`** 按钮。
- **横向滚动**：接口较多时，在标签栏区域直接使用鼠标滚轮即可横向流畅滚动。
- **溢出列表定位**：右侧出现 **`▾ +N`** 按钮时，点击可展开全部已打开接口下拉列表并快速切换。
- **关闭操作**：支持鼠标**中键**直接关闭页签，或**右键**页签执行 *关闭当前 / 关闭其他 / 关闭右侧 / 关闭全部*。

---

### 3.3 环境切换、变量管理与端口探测

1. **环境切换与变量配置**：
   - 点击工具栏左上方的**环境胶囊**（如 `本地开发（直连）`），可快速切换不同环境或进入变量管理界面，配置如 `baseUrl`、`token` 等变量；任意位置均支持使用 `{{变量名}}` 进行动态插值。
   - 每个环境可独立配置**忽略自签名 SSL 证书**以及 **HTTP / SOCKS5 代理**。
2. **URL 探测来源与强制重探**：
   - 地址栏下方的来源横幅实时显示当前接口生效的**端口**、`context-path` 与**配置来源**（如运行时进程、Nacos 配置文件名或本地 YAML）。
   - 若启动配置或远端 Nacos 发生变更，点击来源横幅右侧的 **`↻`（强制重新探测）** 即可清除缓存并重新扫描；点击右侧**脉冲轨迹图标**可查看完整的 5 级探测命中与跳过日志。

---

### 3.4 全局鉴权配置、单接口豁免与后置提取

1. **项目全局默认鉴权**：
   - 点击工具栏顶部左侧的**盾牌图标**，配置团队或当前项目的默认鉴权方式（JWT / 网关签名 / OAuth 2.0 / 自定义脚本）。保存后，工程内所有新建或打开的接口将默认自动继承此配置，无需重复填写。
2. **单接口豁免或覆盖**：
   - 对于登录、验证码、健康检查等免鉴权接口，切换至该接口的 **`Auth`** 页签，将作用域切换为 **`单接口独立覆盖`** 并选择 `无需鉴权` 即可单独放行，不影响其他接口。
3. **Groovy 脚本与国密 SM3 签名**：
   - 在自定义签名模式中，除支持可视化拼接模板外，还可编写 Groovy 脚本自定义请求签名逻辑，脚本环境内置 `pm` 上下文与 `crypto.sm3(...)`、`crypto.hmacSha256(...)`、`crypto.rsaSign(...)`、`crypto.aesEncrypt(...)` 等工具方法。
4. **登录后置提取 Token**：
   - 在登录接口的 **`后置提取`** 页签中新增提取规则（例如提取 `Body JSON` 的 `$.data.token` 或指定 `Header` 字段）并绑定目标环境变量（如 `access_token`）。每次发送登录请求后，系统将自动回写更新变量，全局鉴权即可直接引用 `{{access_token}}`。

---

### 3.5 发送请求、报文编辑与耗时瀑布图诊断

1. **编辑请求参数**：
   - **`Params`**：可视化增删与勾选 Query 参数，地址栏 URL 实时同步。
   - **`Body`**：支持 `none`、`form-data`（支持点击选择本地文件上传）、`x-www-form-urlencoded`、`json`（提供 `{}` 一键格式化与 `↵` 自动换行切换开关）及 `raw` 文本。
   - **`Headers`**：自由管理自定义请求头，全局鉴权自动注入的请求头会在发送时动态合并计算。
2. **查看响应与 7 阶段耗时分析**：
   - 点击 **`发送`** 后，下方响应区提供 **`响应 Body`**（支持 `Pretty` 语法高亮格式化、`Raw` 原文、自动换行、一键复制与响应内容保存下载）、**`Headers`**、**`Cookies`** 与 **`耗时分析`**。
   - 在 **`耗时分析`** 面板中可清晰查看 7 个核心阶段的毫秒级分布与网络复用详情，快速定位瓶颈究竟位于网关签名准备、TLS 握手还是服务端业务处理（TTFB）。

---

### 3.6 本地历史回溯、复制 cURL 与离线导入导出

- **本地请求历史一键回溯**：点击右上角**时钟图标**打开历史记录列表，支持关键词检索与右侧详情预览；选中目标历史记录后双击或点击还原按钮，即可将当时发送的 URL、全部请求参数、请求头、请求体以及返回的响应报文和耗时瀑布图**全量回溯**到当前调试界面。
- **复制 cURL**：点击 URL 地址栏右侧 **`</>`** 图标，一键生成包含已插值环境变量与真实鉴权签名头的完整 `cURL` 命令。
- **离线导入 / 导出**：点击右上角 **`⋮`** 菜单，可将当前工程的环境配置、全局鉴权结构（不含明文敏感密钥）与自定义配置导出为离线 JSON 文件，或从离线 JSON 一键导入恢复。
