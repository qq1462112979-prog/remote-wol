# 项目开发规范：Android 独立原生远程唤醒发送端 (WoLSender)

> **模块说明**：本模块为 `remote-wol` 仓库中新增的独立 Android 应用模块 `app-sender`（应用名：`WoLSender`，包名 `com.wolsender.app`），与接收端 `app`（`WoLRelay`，包名 `com.wolrelay.app`）完全隔离，可同时安装在同一设备联调。

## 1. 项目定位与核心原则

* **定位**：运行在用户随身主力机上的极简远程唤醒触发器，用于完全替代 `HTTP Shortcuts` + 手动 JS 脚本。
* **极简与零后台**：严禁添加前台服务、后台保活、开机自启或定位/存储等无关权限；仅声明 `android.permission.INTERNET` 单一权限，点击发送完毕即结束网络请求。
* **协议 100% 兼容**：发出的 HTTP 请求格式、JSON 转义规则、HMAC-SHA256 签名算法与接收端 `WoLRelay` 的 `PayloadVerifier` 完全一致。

## 2. Gradle 与依赖约束

* `applicationId = "com.wolsender.app"`
* `minSdk = 26`，`targetSdk = 34`，`compileSdk = 34`
* **语言与 UI**：Kotlin 1.9.24 + 极简 XML 布局 + Material Components + ViewBinding（不使用 Compose）。
* **网络与加密**：Android 原生 `javax.net.ssl.HttpsURLConnection` / `java.net.HttpURLConnection`、`javax.crypto.Mac`（`HmacSHA256`）、`java.security.SecureRandom`、`java.util.Base64`、`org.json.JSONObject` 及 `kotlinx-coroutines-android`（APK 零额外网络/JSON 第三方依赖；仅 `testImplementation` 引入 `org.json:json` 供 JVM 单测使用）。

## 3. 通信协议与加密规范

### 3.1 HTTP 请求参数
* **Method**：`POST`
* **URL**：`https://<clean_brokerHost>:8443/api/v5/publish`
  * 自动清洗首尾空格、误填的 `http://` / `https://`、路径后缀 `/` 及误带端口号，再统一拼接 `:8443/api/v5/publish`。
* **Headers**：
  * `Content-Type: application/json; charset=utf-8`
  * `Authorization: Basic <Base64(appId + ":" + appSecret)>`（无换行编码）
* **超时时间**：连接超时 `10s`，读取超时 `10s`。

### 3.2 签名算法与双层 JSON (`PayloadSigner.kt`)
1. `action = "wake"`、`ts = System.currentTimeMillis() / 1000L`、`nonce` 为 `SecureRandom` 生成的 8 字节转 16 位小写十六进制字符串。
2. 明文拼接：`"$action:$ts:$nonce"`，以 UTF-8 编码的 `hmacSecret` 计算 `HmacSHA256`，输出 64 位小写十六进制字符串 `sig`。
3. 内层 `wolPayload` 序列化为 JSON 字符串后，作为外层 EMQX Publish JSON 的 `payload` 字符串值；`qos` 固定为 `1`，`retain` 固定为 `false`。

## 4. 功能与界面设计

* **配置管理 (`SenderConfigManager.kt`)**：`SharedPreferences` 持久化 `brokerHost`、`appId`、`appSecret`、`topic`、`hmacSecret`（读写均自动 `.trim()`）及 `confirmBeforeSend`（默认 `true`）。
* **主界面 (`MainActivity.kt`)**：顶部标题栏 + 设置入口图标、居中醒目「一键唤醒电脑」大圆形按钮（配置不全自动提示并引导跳转设置、可选二次确认弹窗、发送中禁用并显示加载动画）、底部中文状态反馈卡片。
* **设置界面 (`SettingsActivity.kt`)**：垂直滚动表单，`appSecret` 与 `hmacSecret` 默认掩码并支持切换明文，点击「保存配置」保存并返回主界面。

## 5. CI/CD 双端同步打包 (`.github/workflows/build-apk.yml`)

通过 `gradle/actions/setup-gradle@v4`（Gradle 8.7 + JDK 17）：
1. 单元测试：`gradle :app:testDebugUnitTest :app-sender:testDebugUnitTest --stacktrace`
2. 构建 APK：`gradle :app:assembleDebug :app-sender:assembleDebug --stacktrace`
3. 产物上传（`actions/upload-artifact@v4`）：
   * `WoLRelay-receiver-apk` -> `app/build/outputs/apk/debug/app-debug.apk`
   * `WoLSender-sender-apk` -> `app-sender/build/outputs/apk/debug/app-sender-debug.apk`
