# WoLRelay

运行在闲置安卓设备（目标环境：Redmi Note 4X / LineageOS 20 / Android 13，无 GMS）上的独立原生 MQTT-to-WoL 中继应用。

通过出站 MQTTS (`ssl://...:8883`) 订阅 EMQX Cloud Serverless 消息，对每条指令执行 **Retained 拦截 + ±30s 时间窗 + HMAC-SHA256 常量时间验签 + 120s 防重放**，通过后向局域网子网广播地址及 `255.255.255.255` UDP 9 端口各发送 3 次 102 字节 WoL 魔术包。

## 文档索引

* [docs/SPEC.md](docs/SPEC.md)：完整架构、通信协议、安全规则与工程规范
* [CLIENT_TRIGGER_GUIDE.md](CLIENT_TRIGGER_GUIDE.md)：主力机 HTTP Shortcuts 一键唤醒配置与纯 JS 脚本

## 云端编译 APK

推送至 `main` 分支或手动触发 GitHub Actions 工作流 `.github/workflows/build-apk.yml`，将自动执行：
1. `gradle testDebugUnitTest`（运行 `PayloadVerifierTest` 与 `WolSenderTest`）
2. `gradle assembleDebug`（编译 Debug APK）
3. 上传构建产物 `wolrelay-debug-apk` (`app-debug.apk`)
