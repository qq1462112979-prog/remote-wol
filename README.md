# Remote WoL（WoLRelay + WoLSender）

支持 **EMQX 云端中转** 与 **公网 IP / 域名直连（含 IPv6）** 双模式并存的 Android 双端远程开机方案，支持多设备预设管理，复用同一套 `HMAC-SHA256` 验签、±30s 时间窗口与 120s 防重放机制。

## 应用模块

| 模块 | 应用名 | 包名 | 运行设备 | 职责与特性 |
| :--- | :--- | :--- | :--- | :--- |
| `app/` | **WoLRelay**（接收端） | `com.wolrelay.app` | 家庭常开闲置安卓机（Android 13 / LineageOS 20） | 支持 **EMQX 云端中转**（MQTTS `8883`）与 **公网直连 HTTP 监听**（默认 `19009`，`POST /wake`）双通道独立开关与热重载、多设备预设控制、共享防重放验签、局域网双目标 UDP 9 魔术包发送、前台保活与开机自启 |
| `app-sender/` | **WoLSender**（发送端） | `com.wolsender.app` | 随身主力安卓机 | 极简零后台（仅申请 `INTERNET` 权限），支持多设备预设快速切换、`EMQX` / `公网直连`（域名 / IPv4 / `[IPv6]:端口` / HTTP / HTTPS）双模式、防误触二次确认、中文错误翻译与桌面一键唤醒小组件 |

## 公网直连接口协议

* **请求方法与路径**：`POST http(s)://<域名 | IPv4 | [IPv6]>:<端口>/wake`（默认端口 `19009`；多设备共用密钥时可选追加 `?device=<接收端设备名>`）
* **请求头**：`Content-Type: application/json; charset=utf-8`
* **请求体（与 EMQX `payload` 100% 一致）**：
  ```json
  {
    "action": "wake",
    "ts": 1735000000,
    "nonce": "a1b2c3d4e5f60718",
    "sig": "64位小写十六进制HMAC-SHA256签名（明文格式: action:ts:nonce）"
  }
  ```
* **响应状态码对照**：
  * `200 OK`：`{"ok":true,"status":"accepted","device":"...","packetsSent":6,"message":"WoL magic packet sent"}`
  * `400 Bad Request`：`invalid_format` / `invalid_http`（JSON 语法或字段非法）
  * `401 Unauthorized`：`invalid_signature`（密钥不匹配）/ `expired`（时间偏差 > 30 秒）/ `replayed`（120 秒内重放拦截）
  * `404 Not Found`：`not_found`（路径非 `/wake`）/ `device_not_found`（未匹配到启用的目标设备）
  * `405 Method Not Allowed`：非 `POST` 请求
  * `413 Payload Too Large`：请求头或请求体超过 `4KB` 安全上限

## 文档索引

* [docs/SPEC.md](docs/SPEC.md)：接收端 `WoLRelay` 基础架构规范
* [docs/SPEC_SENDER.md](docs/SPEC_SENDER.md)：发送端 `WoLSender` 基础架构规范
* [CLIENT_TRIGGER_GUIDE.md](CLIENT_TRIGGER_GUIDE.md)：备用方案（HTTP Shortcuts + QuickJS 触发脚本）

## 云端编译双 APK

推送至 `main` 分支或手动触发 GitHub Actions 工作流 `.github/workflows/build-apk.yml`，将自动执行双模块单元测试并上传两个独立 APK：
* `WoLRelay-receiver-apk`（`app-debug.apk`）
* `WoLSender-sender-apk`（`app-sender-debug.apk`）
