# Remote WoL（WoLRelay + WoLSender）

基于 EMQX Cloud Serverless 与 HMAC-SHA256 签名的 Android 双端远程开机方案，无需公网端口映射或常驻 VPN。

## 应用模块

| 模块 | 应用名 | 包名 | 运行设备 | 职责与特性 |
| :--- | :--- | :--- | :--- | :--- |
| `app/` | **WoLRelay**（接收端） | `com.wolrelay.app` | 家庭常开闲置安卓机（Android 13 / LineageOS 20） | MQTTS (`ssl://...:8883`) 长连接订阅、Retained 拦截、±30s 时间窗、HMAC-SHA256 验签、120s 防重放、局域网双目标 UDP 9 魔术包发送、前台保活与开机自启 |
| `app-sender/` | **WoLSender**（发送端） | `com.wolsender.app` | 随身主力安卓机 | 极简零后台（仅申请 `INTERNET` 权限），一键生成签名并经 EMQX HTTPS 8443 Publish API 下发唤醒指令，支持防误触二次确认与直白中文状态反馈 |

## 文档索引

* [docs/SPEC.md](docs/SPEC.md)：接收端 `WoLRelay` 架构与协议规范
* [docs/SPEC_SENDER.md](docs/SPEC_SENDER.md)：发送端 `WoLSender` 架构与协议规范
* [CLIENT_TRIGGER_GUIDE.md](CLIENT_TRIGGER_GUIDE.md)：备用方案（HTTP Shortcuts + QuickJS 触发脚本）

## 云端编译双 APK

推送至 `main` 分支或手动触发 GitHub Actions 工作流 `.github/workflows/build-apk.yml`，将自动执行：
1. `gradle :app:testDebugUnitTest :app-sender:testDebugUnitTest`
2. `gradle :app:assembleDebug :app-sender:assembleDebug`
3. 分别上传两个独立 APK 产物：
   * `WoLRelay-receiver-apk`（`app-debug.apk`）
   * `WoLSender-sender-apk`（`app-sender-debug.apk`）
