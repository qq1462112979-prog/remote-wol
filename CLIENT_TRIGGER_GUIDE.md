# 主力机一键唤醒配置指南（HTTP Shortcuts + EMQX Cloud Serverless）

本文档用于指导在主力机上通过 Android 应用 **HTTP Shortcuts** 调用 EMQX Cloud Serverless v5 HTTP API 发布经过 HMAC-SHA256 签名的唤醒指令，无需暴露家庭公网端口或搭建 VPN。

---

## 1. EMQX Cloud Serverless API 请求规范

* **HTTP Method**: `POST`
* **URL**: `https://<EMQX_HOST>:8443/api/v5/publish`
  * 将 `<EMQX_HOST>` 替换为 EMQX 控制台提供的连接地址（例如 `xxxxx.ala.asia-southeast1.emqxsl.com`）。
* **Authentication**: `Basic Auth`
  * **Username**: EMQX 控制台 `API Keys` 中创建的 `AppID`
  * **Password**: 对应的 `AppSecret`
* **Headers**:
  * `Content-Type: application/json`
* **Body 格式参考**：
  ```json
  {
    "topic": "<YOUR_TOPIC>",
    "qos": 1,
    "retain": false,
    "payload": "{\"action\":\"wake\",\"ts\":1735000000,\"nonce\":\"a1b2c3d4\",\"sig\":\"64位小写十六进制HMAC-SHA256签名\"}"
  }
  ```

> **签名规则**：明文格式为 `"{action}:{ts}:{nonce}"`（如 `wake:1735000000:a1b2c3d4`），使用与常开手机端一致的 `hmacSecret` 计算 `HMAC-SHA256` 并输出 64 位小写十六进制字符串。

---

## 2. HTTP Shortcuts 详细配置步骤

### 步骤一：准备变量
在 HTTP Shortcuts 中打开 `Variables`（全局变量），新建以下 1 个变量（类型为 `Constant`，值留空即可，由前置脚本动态写入）：
* `wol_request_body`

> **为什么推荐直接生成整个请求体？**  
> EMQX 的 `payload` 字段要求传入**转义后的 JSON 字符串**。如果在 Request Body 里手工拼引号极易因未转义导致 HTTP 400。通过前置脚本用 `JSON.stringify` 一次性生成完整合法 JSON，可彻底避免转义出错。

### 步骤二：新建快捷方式（Shortcut）
1. **Method**: `POST`
2. **URL**: `https://<你的EMQX_HOST>:8443/api/v5/publish`
3. **Authentication**: 选择 `Basic Authentication`，填入 EMQX 的 `AppID` 和 `AppSecret`。
4. **Request Body**:
   * **Request Body Type**: `Custom Text`
   * **Content-Type**: `application/json`
   * **Body Content**: 直接填入 `{wol_request_body}`（通过变量选择器插入）

### 步骤三：粘贴前置脚本（Run before execution）
打开快捷方式的 **Scripting** -> **Run before execution**，粘贴下面这段**零外部依赖的纯 JavaScript 代码**（完整适配 HTTP Shortcuts 内置的 QuickJS 引擎，无需 `crypto.subtle`），并将顶部 `TOPIC` 与 `HMAC_SECRET` 修改为你自己的配置：

```javascript
// ============== 请修改为你的实际配置 ==============
const TOPIC = "wol/replace_with_your_random32chars/cmd";
const HMAC_SECRET = "replace_with_your_hmac_secret";
// ==================================================

// UTF-8 字符串转字节数组（QuickJS 零依赖兼容实现）
function utf8ToBytes(str) {
  const bytes = [];
  for (let i = 0; i < str.length; i++) {
    let code = str.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff && i + 1 < str.length) {
      const next = str.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        code = ((code - 0xd800) << 10) + (next - 0xdc00) + 0x10000;
        i++;
      }
    }
    if (code < 0x80) {
      bytes.push(code);
    } else if (code < 0x800) {
      bytes.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f));
    } else if (code < 0x10000) {
      bytes.push(
        0xe0 | (code >> 12),
        0x80 | ((code >> 6) & 0x3f),
        0x80 | (code & 0x3f)
      );
    } else {
      bytes.push(
        0xf0 | (code >> 18),
        0x80 | ((code >> 12) & 0x3f),
        0x80 | ((code >> 6) & 0x3f),
        0x80 | (code & 0x3f)
      );
    }
  }
  return bytes;
}

// 纯 JS SHA-256（输入：字节数组，输出：32 字节数组）
function sha256Bytes(msgBytes) {
  const K = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  ];

  const H = [
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
    0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19
  ];

  const data = msgBytes.slice();
  const bitLen = data.length * 8;
  data.push(0x80);
  while ((data.length % 64) !== 56) {
    data.push(0x00);
  }
  const highBits = Math.floor(bitLen / 0x100000000);
  const lowBits = bitLen >>> 0;
  data.push(
    (highBits >>> 24) & 0xff, (highBits >>> 16) & 0xff, (highBits >>> 8) & 0xff, highBits & 0xff,
    (lowBits >>> 24) & 0xff, (lowBits >>> 16) & 0xff, (lowBits >>> 8) & 0xff, lowBits & 0xff
  );

  const W = new Array(64);
  for (let offset = 0; offset < data.length; offset += 64) {
    for (let i = 0; i < 16; i++) {
      const j = offset + i * 4;
      W[i] = ((data[j] << 24) | (data[j + 1] << 16) | (data[j + 2] << 8) | data[j + 3]) >>> 0;
    }
    for (let i = 16; i < 64; i++) {
      const s0 = ((W[i - 15] >>> 7) | (W[i - 15] << 25)) ^ ((W[i - 15] >>> 18) | (W[i - 15] << 14)) ^ (W[i - 15] >>> 3);
      const s1 = ((W[i - 2] >>> 17) | (W[i - 2] << 15)) ^ ((W[i - 2] >>> 19) | (W[i - 2] << 13)) ^ (W[i - 2] >>> 10);
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) >>> 0;
    }

    let a = H[0], b = H[1], c = H[2], d = H[3];
    let e = H[4], f = H[5], g = H[6], h = H[7];

    for (let i = 0; i < 64; i++) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const ch = (e & f) ^ ((~e) & g);
      const temp1 = (h + S1 + ch + K[i] + W[i]) >>> 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (S0 + maj) >>> 0;

      h = g; g = f; f = e; e = (d + temp1) >>> 0;
      d = c; c = b; b = a; a = (temp1 + temp2) >>> 0;
    }

    H[0] = (H[0] + a) >>> 0; H[1] = (H[1] + b) >>> 0;
    H[2] = (H[2] + c) >>> 0; H[3] = (H[3] + d) >>> 0;
    H[4] = (H[4] + e) >>> 0; H[5] = (H[5] + f) >>> 0;
    H[6] = (H[6] + g) >>> 0; H[7] = (H[7] + h) >>> 0;
  }

  const out = [];
  for (let i = 0; i < 8; i++) {
    out.push((H[i] >>> 24) & 0xff, (H[i] >>> 16) & 0xff, (H[i] >>> 8) & 0xff, H[i] & 0xff);
  }
  return out;
}

// HMAC-SHA256 输出 64 位小写十六进制字符串
function hmacSha256Hex(secret, message) {
  let keyBytes = utf8ToBytes(secret);
  if (keyBytes.length > 64) {
    keyBytes = sha256Bytes(keyBytes);
  }
  while (keyBytes.length < 64) {
    keyBytes.push(0x00);
  }

  const oKeyPad = new Array(64);
  const iKeyPad = new Array(64);
  for (let i = 0; i < 64; i++) {
    oKeyPad[i] = keyBytes[i] ^ 0x5c;
    iKeyPad[i] = keyBytes[i] ^ 0x36;
  }

  const innerHash = sha256Bytes(iKeyPad.concat(utf8ToBytes(message)));
  const digest = sha256Bytes(oKeyPad.concat(innerHash));

  let hex = "";
  for (let i = 0; i < digest.length; i++) {
    hex += (digest[i] < 16 ? "0" : "") + digest[i].toString(16);
  }
  return hex;
}

// 生成 16 位随机十六进制 nonce
function randomNonce() {
  let out = "";
  for (let i = 0; i < 16; i++) {
    out += Math.floor(Math.random() * 16).toString(16);
  }
  return out;
}

const action = "wake";
const ts = Math.floor(Date.now() / 1000);
const nonce = randomNonce();
const sig = hmacSha256Hex(HMAC_SECRET, `${action}:${ts}:${nonce}`);

const wolPayload = JSON.stringify({
  action: action,
  ts: ts,
  nonce: nonce,
  sig: sig
});

const emqxBody = JSON.stringify({
  topic: TOPIC,
  qos: 1,
  retain: false,
  payload: wolPayload
});

setVariable("wol_request_body", emqxBody);
```

---

## 3. 联调与排查清单

1. **先测局域网 WoL**：在常开手机的 `WoLRelay` 界面点击 `本地测试唤醒`，确认目标电脑主板 BIOS 与网卡已开启 Wake-on-LAN 并可正常唤醒。
2. **确认时钟同步**：主力机与常开手机需开启网络自动对时（允许最大 ±30 秒时钟偏差）。
3. **验证 HTTP 响应**：HTTP Shortcuts 发送成功时，EMQX 会返回 `200 OK` 与 `{"id": "..."}`；同时常开手机 `WoLRelay` 实时日志框会立即打印 `验签通过` 与 `WoL 魔术包已发送`。
4. **若提示签名失败**：检查两边 `HMAC_SECRET` 是否完全一致（注意首尾是否误多空格）。
