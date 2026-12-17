# 项目开发规范：Android 独立原生 MQTT-to-WoL 中继应用 (WoLRelay)

> **版本说明**：本规范在原始需求基础上补充了 Android 13 工程加固项（项目根目录平铺、Paho `MemoryPersistence` + TLS 主机名校验、`WifiLock` 保活、防重放先验签后入表、CI 自动跑单测与 `setup-gradle@v4`）。

---

## 1. 项目概述与运行环境

### 1.1 项目背景
本项目是一个运行在闲置安卓手机（常开设备）上的轻量级原生中继应用。它通过出站 MQTTS 长连接订阅云端消息（EMQX Cloud Serverless），在收到经过严格签名校验的指令后，向家庭局域网内的目标电脑发送 Wake-on-LAN (WoL) 魔术包，从而实现**无需 Tailscale/VPN、无需路由器端口映射**的远程开机。

### 1.2 目标运行环境
* **目标设备**：Redmi Note 4X (`mido`)，长期插电、无锁屏密码、仅连接家庭 Wi-Fi。
* **目标系统**：LineageOS 20 (**Android 13 / API 33**)，无 Google Play Services (GMS)。
* **SDK 要求**：
  * `minSdk = 26` (Android 8.0)
  * `targetSdk = 33` (Android 13)
  * `compileSdk = 34`

---

## 2. 通信协议与安全规范（核心约束）

> **重要**：常开手机端（本项目）与主力机触发端必须严格遵守以下协议细节。

### 2.1 MQTT 连接参数
* **协议与端口**：强制使用 `ssl://` (MQTTS, TLS 1.2+, 端口 `8883`)，显式启用 HTTPS/TLS 主机名校验。
* **鉴权方式**：Username + Password（EMQX 后台配置）。
* **会话与持久化**：`cleanSession = true`（不接收离线堆积的历史消息），客户端使用 `MemoryPersistence()` 避免 Android 文件目录权限异常。
* **心跳间隔 (Keep-Alive)**：`45` 秒（防止家用路由器 NAT 超时断开）。
* **QoS**：订阅时使用 `QoS = 1`。
* **Retained 消息处理**：收到消息时，若 `message.isRetained == true`，**必须直接丢弃并记录警告日志**，严禁触发开机。

### 2.2 消息体格式 (JSON Payload)
主力机向指定 Topic 发布的 JSON 格式如下：

```json
{
  "action": "wake",
  "ts": 1735000000,
  "nonce": "a1b2c3d4",
  "sig": "64位小写十六进制HMAC-SHA256签名"
}
```

### 2.3 验签与防重放规则
收到消息后，按以下规则逐项校验，**任一项失败则丢弃并记录原因**：
1. **字段完整性**：`action == "wake"`，`ts` 为 Long 类型秒级 Unix 时间戳，`nonce` 非空字符串，`sig` 为 64 位小写十六进制字符串。
2. **时间戳窗口校验**：计算 `abs(nowSec - ts) <= 30`（允许正负 30 秒时钟误差）。
3. **HMAC-SHA256 签名校验**：
   * 待签名明文拼接格式：`"{action}:{ts}:{nonce}"`（例如：`wake:1735000000:a1b2c3d4`）。
   * 密钥：本地配置的 `hmacSecret`（UTF-8 编码）。
   * 使用 `HmacSHA256` 计算摘要并转为**小写十六进制字符串**，使用常量时间比较（`MessageDigest.isEqual`）与 `sig` 比对。
4. **防重放校验（先验签后入表，防止伪造包撑爆内存）**：
   * 在内存中维护一个最近 120 秒内的已消费签名集合（带过期清理与容量上限保护）。
   * 仅当签名校验通过后，才原子性地检查并写入 `sig`；若 `sig` 已存在于有效窗口内，直接拒绝并返回 `Replayed`。

---

## 3. 技术栈与依赖约束

* **语言**：Kotlin 1.9.24
* **构建工具**：Gradle 8.7 + AGP 8.5.2 + Kotlin DSL (`build.gradle.kts`)
* **UI 框架**：极简 XML 布局 + Material Components + ViewBinding（保持 APK 体积最小，避免引入 Compose 拖慢 CI 编译）。
* **MQTT 客户端**：纯 Java 库 `org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5`。
  * **严禁使用**已废弃且在 Android 12+ 上会因 `PendingIntent` 崩溃的 `org.eclipse.paho.android.service`。直接在自定义 `Service` + `MqttManager` 中管理 `MqttAsyncClient`。
* **JSON 解析**：运行时使用 Android 原生 `org.json.JSONObject`（APK 零额外依赖）；仅在 `testImplementation` 引入 `org.json:json` 供本地 JVM JUnit 4 单元测试执行。
* **异步/协程**：`kotlinx-coroutines-android`。

---

## 4. 核心模块与功能需求

### 4.1 配置管理 (`ConfigManager.kt`)
使用 `SharedPreferences` 持久化保存以下配置项：
* `brokerHost` (String)：例如 `xxxxx.ala.asia-southeast1.emqxsl.com`
* `brokerPort` (Int)：默认 `8883`
* `username` (String)
* `password` (String)
* `topic` (String)：例如 `wol/random32chars/cmd`
* `hmacSecret` (String)：本地防重放签名密钥
* `targetMac` (String)：目标电脑网卡 MAC 地址（支持 `:` 或 `-` 分隔）
* `autoStart` (Boolean)：是否开启开机自启，默认 `true`

### 4.2 后台保活与前台服务 (`WolRelayService.kt` + `MqttManager.kt`)
* **前台服务**：启动时立即调用 `startForeground()`，显示低优先级常驻通知（标题：`WoL Relay 运行中`，内容实时反映状态：`已连接` / `重连中...` / `网络断开`）。
* **唤醒锁与 Wi-Fi 锁**：在 Service 运行期间同时持有 `PowerManager.PARTIAL_WAKE_LOCK`（Tag: `WoLRelay::MqttWakeLock`）与 `WifiManager.WifiLock`（Tag: `WoLRelay::MqttWifiLock`），防止息屏进入 Doze 或 Wi-Fi 省电模式后心跳中断；Service 销毁时安全释放。
* **断线重连机制**：
  * 不依赖 Paho 自带的不可靠重连，自行在协程中实现**指数退避重连**（间隔：2s -> 5s -> 15s -> 30s -> 60s 上限）。
  * 注册 `ConnectivityManager.NetworkCallback`，监听 `NET_CAPABILITY_INTERNET`；当检测到网络恢复时，立即重置退避计时并触发重连。

### 4.3 WoL 魔术包发送器 (`WolSender.kt`)
* 清洗 MAC 地址：移除 `:`、`-` 及空格，校验长度为 12 位合法十六进制字符。
* 构造 102 字节魔术包：`6 字节 0xFF` + `16 次重复的 6 字节 MAC 地址`。
* **双目标广播发送**：
  * 遍历本机活跃的非回环 IPv4 网卡接口，自动获取当前局域网子网广播地址（如 `192.168.1.255`）。
  * 同时向**子网广播地址**和**全局广播地址 `255.255.255.255`** 的 UDP `9` 端口各发送 3 次（间隔 100ms），提高弱网或交换机环境下的唤醒成功率。

### 4.4 开机自启 (`BootReceiver.kt`)
* 监听 `android.intent.action.BOOT_COMPLETED`。
* 收到广播后，若配置中 `autoStart == true` 且必填项（Host、Topic、MAC）非空，调用 `startForegroundService()` 启动 `WolRelayService`。

### 4.5 极简操作界面 (`MainActivity.kt`)
单页面垂直滚动布局（`ScrollView`），包含以下元素：
1. **顶部状态栏**：显示当前服务状态（运行中/已停止）与 MQTT 连接状态（已连接/断开/重连中/网络断开）。
2. **控制按钮组**：
   * `保存并启动服务` / `停止服务` 切换按钮。
   * `本地测试唤醒` 按钮（直接调用 `WolSender` 发包，用于验证局域网 WoL 链路）。
   * `忽略电池优化` 快捷按钮（跳转系统电池优化白名单设置）。
3. **配置表单**：对应 4.1 中的所有字段（密码与密钥默认掩码显示，可切换明文）。
4. **实时日志框**：底部固定高度的等宽字体滚动文本框（最多保留最近 100 条带时间戳的日志），通过 `StateFlow` 实时展示连接、验签结果与发包记录。

---

## 5. AndroidManifest.xml 权限清单

必须声明以下权限：
* `android.permission.INTERNET`
* `android.permission.ACCESS_NETWORK_STATE`
* `android.permission.ACCESS_WIFI_STATE`
* `android.permission.FOREGROUND_SERVICE`
* `android.permission.WAKE_LOCK`
* `android.permission.RECEIVE_BOOT_COMPLETED`
* `android.permission.POST_NOTIFICATIONS`（Android 13 通知权限，需在 `MainActivity` 启动时动态申请）
* `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`

---

## 6. 项目目录结构（仓库根目录平铺）

```text
remote-wol/
├── .github/
│   └── workflows/
│       └── build-apk.yml          # GitHub Actions 自动测试与打包配置
├── docs/
│   └── SPEC.md                    # 本文档
├── CLIENT_TRIGGER_GUIDE.md        # 主力机 HTTP Shortcuts 触发指南与纯 JS 脚本
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/com/wolrelay/app/
│       │   │   ├── MainActivity.kt
│       │   │   ├── service/
│       │   │   │   ├── WolRelayService.kt
│       │   │   │   └── BootReceiver.kt
│       │   │   └── core/
│       │   │       ├── ConfigManager.kt
│       │   │       ├── MqttManager.kt
│       │   │       ├── PayloadVerifier.kt
│       │   │       ├── WolSender.kt
│       │   │       └── LogBus.kt
│       │   └── res/
│       │       ├── layout/activity_main.xml
│       │       └── values/
│       │           ├── strings.xml
│       │           └── themes.xml
│       └── test/java/com/wolrelay/app/core/
│           ├── PayloadVerifierTest.kt
│           └── WolSenderTest.kt
├── build.gradle.kts
├── settings.gradle.kts
└── gradle.properties
```

---

## 7. CI/CD 云端自动打包要求 (`.github/workflows/build-apk.yml`)

* 触发条件：`push` 到 `main` 分支，以及 `workflow_dispatch`（手动触发）。
* 运行环境：`ubuntu-latest`，安装 JDK 17 与 Gradle 8.7（通过 `gradle/actions/setup-gradle@v4`，无需提交二进制 `gradle-wrapper.jar`）。
* 校验与编译：先执行 `gradle testDebugUnitTest`，通过后执行 `gradle assembleDebug`。
* 产物上传：使用 `actions/upload-artifact@v4` 将 `app/build/outputs/apk/debug/app-debug.apk` 上传为构建产物。

---

## 8. 配套主力机触发脚本规范 (`CLIENT_TRIGGER_GUIDE.md`)

在项目根目录提供 `CLIENT_TRIGGER_GUIDE.md`，包含：
* EMQX Cloud Serverless v5 Publish API (`POST https://<EMQX_HOST>:8443/api/v5/publish`) 完整参数说明。
* 适配 **HTTP Shortcuts** (QuickJS) 的零依赖纯 JavaScript 脚本，用于动态生成 `ts`、`nonce` 并计算 `HMAC-SHA256`。

---

## 9. 验收标准与测试用例

为 `PayloadVerifier` 和 `WolSender` 编写 JUnit 4 单元测试，覆盖：
1. **正常验签通过**：合法签名且时间戳在 30 秒内 -> 返回 `Valid`。
2. **过期时间戳拦截**：`ts` 距离当前超过 31 秒 -> 返回 `Expired`。
3. **重放攻击拦截**：同一份合法 Payload 连续提交两次 -> 第一次通过，第二次返回 `Replayed`。
4. **篡改拦截**：修改 `ts` 或 `action` 但不改 `sig` -> 返回 `InvalidSignature`。
5. **MAC 清洗与魔术包长度**：输入 `AA-BB-CC-DD-EE-FF` 或 `aa:bb:cc:dd:ee:ff` 均生成准确的 102 字节数组。
