# Trae Relay 协议规格（Android / Kotlin 重实现用）

本文档只描述 **源码里实际存在的行为**，所有结论后标注 `文件:行号`（行号基于 `/workspace/trae-relay` 当前工作树，git tag v0.21 附近）。
源码里没有的东西不写；无法从源码确定的标注「未确认」。

阅读约定：

- 「上游」= Trae 官方服务（`trae-api-cn.mchost.guru`、`api.trae.cn`、`console.enterprise.trae.cn`）。
- 「下游」= 本服务暴露给 OpenAI 客户端的接口（`/v1/...`）。
- JSON 代码块是**真实结构**（字段名逐字复制），`//` 注释是我加的说明。
- C++ 用 `Json` 保序对象，`dump(true)` = 缩进 2 空格，`dump()` = 紧凑（`include/common/Json.h:70`）。

Android 侧的总原则（从源码推导，不是源码原文）：

1. 上游全部是 HTTPS + JSON，没有 WebSocket、没有自定义二进制协议。OkHttp / Ktor 都能直接做。
2. 上游聊天强制 `stream: true`（`src/upstream/UpstreamSolo.cpp:294`），因此 Kotlin 端必须实现 SSE 解析；下游的「非流式」只是把 SSE 累积后一次性返回。
3. 会话与模型状态都是**本地**概念（本地拼 messages、本地缓存模型目录、本地缓存 responses 会话），上游不持有对话状态。

---

## 1. 上游主机、端点、公共请求头

### 1.1 主机

| 常量 | 值 | 来源 |
| --- | --- | --- |
| Solo 通道主机 | `https://trae-api-cn.mchost.guru` | `UpstreamSolo.cpp:13`（`kSoloHost`） |
| 个人账号 OAuth/计费主机 | `https://api.trae.cn` | `WebLogin.cpp:17`（`api`）、`AccountPool.cpp:271`、`AccountPool.cpp:321` |
| 企业 SaaS 主机 | `https://console.enterprise.trae.cn` | `Saas.cpp:45`（白名单唯一允许值） |
| 网页授权页 | `https://www.trae.cn/authorization?` | `WebLogin.cpp:142` |

注意：账号自身带 `host` 字段（`AuthData::host`，`include/accounts/Storage.h:38`）。Solo 聊天与模型目录在**企业账号**下走 `acc.auth.host`，个人账号固定走 `kSoloHost`（`UpstreamSolo.cpp:336`、`ModelCatalog.cpp:398`）。

### 1.2 端点总表

| 方法 | 完整 URL | 用途 | 来源 |
| --- | --- | --- | --- |
| POST | `{soloHost}/api/agent/v3/llm_utils_chat` | 聊天（唯一通道） | `UpstreamSolo.cpp:337` |
| POST | `{soloHost}/api/v1/commercial/get_session_usage` | 按 session 补查计费用量 | `UpstreamSolo.cpp:78` |
| POST | `{host}/api/ide/v1/get_detail_param` | 模型目录（`chat_v3` / `solo_agent`） | `ModelCatalog.cpp:408` |
| POST | `https://api.trae.cn/trae/api/v3/oauth/ExchangeToken` | 网页登录：AuthCode / RefreshToken 换 token（带 DeviceProof） | `WebLogin.cpp:19`、`WebLogin.cpp:106-107`、`WebLogin.cpp:132` |
| POST | `{host}/cloudide/api/v3/trae/oauth/ExchangeToken` | 旧式/企业刷新（无 DeviceProof） | `TokenRefresh.cpp:43`、`Saas.cpp:94` |
| POST | `{host}/cloudide/api/v3/trae/GetUserInfo` | 个人：查 UserID/Username；企业：校验身份 | `WebLogin.cpp:133`、`Saas.cpp:66` |
| POST | `{host}/trae/api/v2/pay/ide_user_pay_status` | 会员身份 `user_pay_identity` | `AccountPool.cpp:278` |
| POST | `{host}/trae/api/v2/pay/ide_user_ent_usage` | 个人积分/用量余额 | `AccountPool.cpp:330`、`AccountPool.cpp:860` |
| POST | `{host}/trae/api/v2/ug/checkin_credits/status` | 每日签到状态 | `AccountPool.cpp:850` |
| POST | `{host}/trae/api/v2/ug/checkin_credits/claim` | 每日签到领取 | `AccountPool.cpp:872` |
| POST | `{host}/trae/gtm/tob/api/v1/config/plan_attribute` | 企业套餐额度 | `Saas.cpp:118` |
| GET | `http://127.0.0.1:{port}/authorize?...` | 本地 OAuth 回调接收 | `WebLogin.cpp:118` |

`{host}` 的取值规则：`acc.auth.host` 非空且以 `http` 开头则用它，否则 `https://api.trae.cn`，并去掉结尾所有 `/`（`AccountPool.cpp:269-273`、`AccountPool.cpp:321-323`、`AccountPool.cpp:825-827`）。
`TokenRefresh` 额外有一条规则：host 里含 `mchost.guru` 时强制改回 `https://api.trae.cn`（「网关不做 OAuth」）（`TokenRefresh.cpp:41`）。

### 1.3 IDE 头组（`ideHeaders`）——逐字

`src/upstream/Upstream.cpp:10-40`，被所有上游请求复用（`UpstreamSolo.cpp:334`、`ModelCatalog.cpp:396`、`AccountPool.cpp:279/331/828`）。

```http
Content-Type: application/json
Authorization: Cloud-IDE-JWT {accessToken}
X-Cloudide-Token: {accessToken}
X-Ide-Token: {accessToken}
X-Uid: {userId}
x-uid: {userId}
x-app-id: 6eefa01c-1036-4c7e-9ca5-d891f63bfcd8
x-app-version: default
x-app-version-code: {ideVersionCode}
x-device-id: {deviceId 或 machineId 或 "0"}
x-machine-id: {machineId 或 "0"}
x-request-id: {uuid v4 小写}
x-ide-version: {ideVersion}
x-ide-version-code: {ideVersionCode}
x-ide-version-type: stable
x-device-cpu: AMD
x-device-brand: 83DG
x-device-type: windows
x-os-version: Windows 11 Pro
x-system-type: Windows
Accept: text/event-stream | application/json
Connection: keep-alive
```

逐项说明（同名头由 `Headers::set` 覆盖式写入，大小写不敏感比较，`Http.cpp:22-40`）：

- `Authorization` 是 `Cloud-IDE-JWT ` 前缀 + token（注意中间一个空格），不是 `Bearer`（`Upstream.cpp:14`）。
- `X-Uid` 与 `x-uid` 都被写入，值相同（`Upstream.cpp:17-18`）。HTTP 头名大小写不敏感，多数实现会合并成一个；Kotlin 里发一次 `x-uid` 即可，**上游是否要求同时出现两种大小写未确认**。
- `x-app-id` 默认常量 `6eefa01c-1036-4c7e-9ca5-d891f63bfcd8`，函数有 `appId` 参数但**全部调用点都没传**（`Upstream.cpp:20`，grep 结果见调用点列表）。
- `x-app-version` 恒为字面量 `default`（`Upstream.cpp:21`）。
- `x-device-id` 三级回退：`deviceId` → `machineId` → `"0"`；`x-machine-id` 两级回退：`machineId` → `"0"`（`Upstream.cpp:24-25`）。
- `x-request-id` 每次请求新生成 uuid v4（`Upstream.cpp:26`），补查用量时每次重试都会换新值（`UpstreamSolo.cpp:76`）。
- `x-device-type: windows`、`x-os-version: Windows 11 Pro`、`x-system-type: Windows`、`x-device-cpu: AMD`、`x-device-brand: 83DG` 都是硬编码的「伪装成 Windows IDE」值（`Upstream.cpp:29-33`）。Android 端**应原样保留**，改成 android 会与 DeviceInfo/AHA 的口径不一致（上游是否校验未确认，但这是唯一验证过可用的组合）。
- `Accept` 由 `sse` 布尔决定：聊天流式传 `text/event-stream`，其余 `application/json`（`Upstream.cpp:34`）。

### 1.4 版本头的来源（`x-ide-version` / `x-app-version-code`）

优先级（`Config.cpp:186-197`，`Config::resolveIdeVersion`）：

1. `config.json` 的 `upstream.ideVersion` / `upstream.ideVersionCode`（显式覆盖；但保存时该段会被丢弃，见 §7.3）。
2. 从本机 Trae 安装读 `resources/app/product.json`：`ver = appVersion`，`code = date 前 10 位（YYYY-MM-DD）去掉非数字` 得到 8 位 `YYYYMMDD`（`Storage.cpp:507-530`）。
3. 编译期兜底：`ideVersion = "3.3.102"`、`ideVersionCode = "20260916"`（`Config.cpp:13-14`）。

注释明确写了「旧的固定值会让模型接口返回旧目录」（`Upstream.cpp:22`）。Android 上没有本地 Trae 安装可探测，**必须**内置一组当前值并允许用户在设置里改；建议内置上面的兜底值 `3.3.102 / 20260916` 起步，否则模型目录可能是旧表。

网页登录另有一套版本字符串：`WebLogin::version()` = `settings.ideVersion`，为空时用 `"3.4.0"`（`WebLogin.cpp:35`），用于授权 URL 的 `x_app_version` 与请求体 `IDEVersion`。

---

## 2. 登录与凭据

代码里有**三条**彼此独立的取 token 路径，Android 端只需要前两条（第三条是读本地 Trae 安装，Android 无意义，保留说明供理解字段）。

- A. 网页登录（PKCE + DeviceProof）：`WebLogin.cpp:112-147`。
- B. 网页登录凭据的续期（DeviceProof 签名）：`WebLogin.cpp:105-108`。
- C. 旧式刷新（无 DeviceProof，用于从本地目录发现的凭据）：`TokenRefresh.cpp:33-113`。

### 2.1 设备密钥与 DeviceInfo（网页登录第一步）

`WebLogin::createDevice`（`WebLogin.cpp:79-88`）：

1. 生成 **ECDSA P-256**（secp256r1 / prime256v1）密钥对（`BCryptGenerateKeyPair(BCRYPT_ECDSA_P256_ALGORITHM, 256)`）。
2. 导出私钥为 CNG `BCRYPT_ECCPRIVATE_BLOB`（8 字节头 + X + Y + d，共 104 字节），Base64 后存 `privateBlob`（`WebLogin.cpp:85`）。
3. 导出公钥为 `BCRYPT_ECCPUBLIC_BLOB`（8 字节头 + X + Y，共 72 字节），去掉 8 字节头，拼到固定 DER 前缀后 Base64，按 64 字符换行包成 PEM（`WebLogin.cpp:86-89`）。前缀即 SubjectPublicKeyInfo：

```
30 59 30 13 06 07 2a 86 48 ce 3d 02 01 06 08 2a 86 48 ce 3d 03 01 07 03 42 00 04
```

（= SEQUENCE(89) { SEQUENCE { OID ecPublicKey, OID prime256v1 }, BIT STRING(66) { 00 04 || X(32) || Y(32) } }）
所以 PEM 体 = `MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE` + Base64(X||Y)（未压缩点）。**Kotlin 直接用 `keyPair.public.encoded`（本身就是这份 SubjectPublicKeyInfo DER），Base64 + 64 字符换行 + `-----BEGIN PUBLIC KEY-----` 包裹即可，不要自己拼前缀。**

4. DeviceInfo 对象（字段名逐字，`WebLogin.cpp:90-93`）：

```json
{
  "DeviceID": "<uuid v4 小写>",
  "MachineID": "<sha512Hex(uuid v4) 共 128 位小写 hex>",
  "PlatformCode": "IDE_PC",
  "DeviceType": "PC",
  "DeviceName": "TraeRelay",
  "DeviceModel": "",
  "DeviceBrand": "",
  "DeviceCPU": "",
  "OSInfo": "Windows",
  "OSVersion": "",
  "ClientVersion": "<ideVersion，缺省 3.4.0>",
  "DevicePublicKey": "-----BEGIN PUBLIC KEY-----\n...\n-----END PUBLIC KEY-----\n"
}
```

5. 同时写入 `auth.clientId = "ono9krqynydwx5"`、`auth.host = "https://api.trae.cn"`（`WebLogin.cpp:93`）。
6. 账号的 `machineId = DeviceInfo.MachineID`、`deviceId = DeviceInfo.DeviceID`、`editionId = "cn"`（`WebLogin.cpp:135-136`）。

`client_id` 常量：`"ono9krqynydwx5"`（`WebLogin.cpp:18`，`constexpr auto client`）。

### 2.2 PKCE 与授权 URL

`WebLogin.cpp:116`、`WebLogin.cpp:141-143`：

- `verifier` = Base64URL(48 个随机字节，**去 padding**，`+`→`-`、`/`→`_`）→ 64 字符（`WebLogin.cpp:67`、`WebLogin.cpp:114`）。
- `challenge` = Base64URL(SHA-256(verifier 的 UTF-8 字节)，去 padding)（`WebLogin.cpp:116`、`WebLogin.cpp:75-79`）。
- `code_challenge_method` 固定 `S256`。
- `traceId`（`login_trace_id`）= 新 uuid v4（`WebLogin.cpp:114`）。
- 授权 URL 全部 query 参数（顺序即插入顺序，`std::map` 按 key 字典序输出，URL 编码用 `-_.~` 不转义的标准百分号编码，`WebLogin.cpp:36-42`）：

| 参数 | 值 | 来源 |
| --- | --- | --- |
| `login_version` | `1` | `WebLogin.cpp:141` |
| `auth_from` | `trae` | 同上 |
| `login_channel` | `native_ide` | 同上 |
| `plugin_version` | `2.3.90286` | 同上 |
| `auth_type` | `local` | 同上 |
| `client_id` | `ono9krqynydwx5` | 同上 |
| `redirect` | `0` | 同上 |
| `login_trace_id` | `{uuid v4}` | 同上 |
| `auth_callback_url` | `http://127.0.0.1:{port}/authorize` | 同上 |
| `machine_id` | DeviceInfo.MachineID | 同上 |
| `device_id` | DeviceInfo.DeviceID | 同上 |
| `x_app_version` | ideVersion（缺省 3.4.0） | 同上 |
| `x_app_type` | `stable` | 同上 |
| `x_device_type` | `Windows` | 同上 |
| `code_challenge` | Base64URL(SHA256(verifier)) | 同上 |
| `code_challenge_method` | `S256` | 同上 |
| `x_device_id` | = `device_id` | `WebLogin.cpp:142` |
| `x_machine_id` | = `machine_id` | `WebLogin.cpp:142` |

完整形式（示例）：

```
https://www.trae.cn/authorization?auth_callback_url=http%3A%2F%2F127.0.0.1%3A51234%2Fauthorize&auth_from=trae&auth_type=local&client_id=ono9krqynydwx5&code_challenge=<43 字符>&code_challenge_method=S256&device_id=<uuid>&login_channel=native_ide&login_trace_id=<uuid>&login_version=1&machine_id=<128 hex>&plugin_version=2.3.90286&redirect=0&x_app_type=stable&x_app_version=3.4.0&x_device_id=<uuid>&x_device_type=Windows&x_machine_id=<128 hex>
```

Android 实现提示：本地回调端口需固定/可取，`auth_callback_url` 必须与真实监听地址一致；`std::map` 的字典序不是协议要求，顺序无所谓（未确认的只是「顺序是否被校验」，按常理不会）。

### 2.3 本地回调与授权码解析

`WebLogin.cpp:115-139`（`HttpServer` 的 handler）：

- 只接受：`method == GET`、`path == "/authorize"`、`Host` 头严格等于 `127.0.0.1:{port}`、`query` 长度 ≤ 65536，否则 400 `Invalid callback`（`WebLogin.cpp:118`）。
- `OPTIONS` 直接 204（`WebLogin.cpp:119`）。
- 已完成后再次回调、或超过 30 分钟 → 410 `Login expired`（`WebLogin.cpp:120`）。
- 所有响应头带 `Cache-Control: no-store`、`Referrer-Policy: no-referrer`（`WebLogin.cpp:119`）。
- query 解析：按 `&` 分片，`=` 前为 key（百分号解码，`+`→空格），**重复 key 直接报错**「重复的授权回调参数」（`WebLogin.cpp:50-65`）。

授权码取法（`WebLogin.cpp:45-48`）：遍历 query 的原始串与整体解码后的串两遍，找 key == `authCodeInfo`，把它的值再百分号解码后按 JSON 解析，取字段 `AuthCode`。

即回调形如：

```
http://127.0.0.1:PORT/authorize?authCodeInfo=%7B%22AuthCode%22%3A%22xxxx%22%2C...%7D&scope=trae&loginTraceID=...
```

`authCodeInfo` 解码后是 JSON，至少含 `AuthCode`。**其余字段源码未使用**（未确认完整结构）。

分支（`WebLogin.cpp:124-133`）：

- `scope == "saas"`：校验 `loginTraceID == traceId`（不等则报错「企业授权会话不匹配」），然后走企业流程 `saas::acceptCredential(auth, fields)`（见 §2.6）。不取 AuthCode。
- `scope` 为空 / `trae` / `marscode`：视为个人账号，走 AuthCode 交换。
- 其他 scope：报错「当前仅支持个人账号和 SaaS 企业账号」（`WebLogin.cpp:129`）。

### 2.4 首次 ExchangeToken（AuthCode）

`WebLogin.cpp:132`：

```http
POST https://api.trae.cn/trae/api/v3/oauth/ExchangeToken
Content-Type: application/json
x-cloudide-token:            ← 这里传的是空串（post(..., token="") 默认值）
```

```json
{
  "ClientID": "ono9krqynydwx5",
  "AuthCode": "<AuthCode>",
  "CodeVerifier": "<verifier>",
  "DeviceInfo": { /* 见 §2.1 */ },
  "IDEVersion": "3.4.0"
}
```

通用响应处理 `WebLogin::post`（`WebLogin.cpp:96-102`）：

- `status != 200` → 异常「登录接口请求失败，HTTP {status}」。
- 响应 JSON 若含 `ResponseMetadata.Error`（非 null）→ 异常「授权被服务器拒绝，请重新登录」。
- 取 `Result` 对象，非对象则异常「登录接口未返回凭据」。

`applyToken`（`WebLogin.cpp:103`）从 `Result` 读：

| 字段 | 含义 | 处理 |
| --- | --- | --- |
| `Token` | access token | 空则报错；写入 `accessToken` |
| `RefreshToken` | refresh token | 非空才覆盖 |
| `TokenExpireAt` | 过期时间 | 字符串直接用；数字转十进制字符串；统一交给 `parseExpiry`（§2.9） |

响应形状（结构由字段读取反推，示例）：

```json
{
  "ResponseMetadata": {},
  "Result": {
    "Token": "eyJhbGciOi...",
    "RefreshToken": "...",
    "TokenExpireAt": "2026-12-01T10:00:00+08:00"
  }
}
```

### 2.5 GetUserInfo（个人账号）

`WebLogin.cpp:133`，紧接着 token 交换之后：

```http
POST https://api.trae.cn/cloudide/api/v3/trae/GetUserInfo
Content-Type: application/json
x-cloudide-token: {accessToken}      ← 注意键名小写，值是裸 token
```

```json
{ "ReqSource": "IDE", "IDEVersion": "3.4.0" }
```

读取：`Result.UserID`（必填，空则报错「账号查询未通过验证」）、`Result.Username`（昵称，缺省回退 `Name`，再缺省 `Trae-{userId 末 4 位}`）（`WebLogin.cpp:133-134`）。

企业版同一路径但请求体/响应不同，见 §2.6。

### 2.6 企业 SaaS 账号

`Saas.cpp`。白名单：host 必须等于 `https://console.enterprise.trae.cn`，否则报错「当前仅支持 TRAE 国内公共 SaaS 企业账号」（`Saas.cpp:42-48`）。

`saas::post` 的请求头与响应契约（`Saas.cpp:14-31`）：

```http
Content-Type: application/json
x-cloudide-token: {accessToken}
Authorization: Cloud-IDE-JWT {accessToken}
x-uid: {userId}
```

响应必须是 JSON 且顶层 `code` 为数字；`code != 0` → 异常「企业接口 {最后一段路径} 拒绝请求，错误码 {code}」；成功返回整个 JSON（业务数据在 `Data`）。

**a) 接收回调凭据 `acceptCredential`（`Saas.cpp:98-107`）**

从回调 query 取 `host`、`refreshToken`；`refreshToken` 空 → 报错。然后清空 accessToken/devicePrivateBlob，直接走 `refreshToken` 换取真正的 token（不信任回调里的 userInfo/JWT）。

**b) 刷新 `refreshToken`（`Saas.cpp:89-96`）**

```http
POST {host}/cloudide/api/v3/trae/oauth/ExchangeToken
x-cloudide-token: {旧 accessToken}
Authorization: Cloud-IDE-JWT {旧 accessToken}
x-uid: {userId}
```

```json
{ "RefreshToken": "<refreshToken>", "ClientSecret": "-", "UserID": "" }
```

取 `Data` → `applyToken`（`Saas.cpp:32-40`）：`Data.Token`、`Data.TokenExpireAt`、`Data.RefreshToken`；Token 为空或 `TokenExpireAt` 已过期 → 报错「企业授权令牌无效或已过期，请重新登录」。

**c) 身份校验 `verifyIdentity`（`Saas.cpp:62-87`）**

```http
POST {host}/cloudide/api/v3/trae/GetUserInfo
```

```json
{ "Attributes": ["currency_pricing"] }
```

读取：

- `Data.UserInfo.UserID`、`Data.UserInfo.TenantID`、`Data.UserInfo.Scope`（必须为 `"saas"`）、`Data.UserInfo.Name`
- `Data.TenantInfoBase.TenantName`
- `HostInfo.Api` → 新的 `auth.host`（再次过白名单）
- `Attributes.currency_pricing.Enable`（bool，是否金额计费）

校验通过后把身份写入 `auth.raw.account`（`Saas.cpp:78-85`）：

```json
{
  "scope": "saas",
  "loginScope": "saas",
  "tenant_id": "<TenantID>",
  "tenant_name": "<TenantName>",
  "username": "<Name>",
  "saasBootConfig": { "apiHost": "https://console.enterprise.trae.cn" },
  "currencyPricing": true
}
```

（源码注释：只持久化身份/计费字段，绝不保存服务器返回的完整 UserInfo，因为它含 `Password`。）

**d) 企业用量 `refreshUsage`（`Saas.cpp:111-135`）**

先 `verifyIdentity`；`currencyPricing` 不为 true → 报错「当前企业套餐未启用金额计费」。
再：

```http
POST {host}/trae/gtm/tob/api/v1/config/plan_attribute
```

```json
{ "attributes": [] }
```

从 `Data.Attributes[]` 里找 `Attribute == "currency_pricing"` 且 `Enable == true` 的项，取 `Value`（数字，必须），以及 `Data.StartTime` / `Data.EndTime`。最终存进账号的 `enterpriseUsage`：

```json
{
  "unit": "CNY",
  "planQuota": 1234.5,
  "detailAvailable": false,
  "detailsUrl": "https://console.enterprise.trae.cn/personal/usage",
  "periodStart": 1767225600,
  "periodEnd": 1798761600,
  "checkedAt": 1769000000
}
```

成功时 `credits = -1`、`creditsCheckedAt = now`、`creditsUpdated++`（`Saas.cpp:132-134`）。

**e) 身份恢复 `restoreIdentity`（`Saas.cpp:49-60`）**：从持久化的 `auth.raw.account` 读 `scope` / `loginScope` / `tenant_id` / `tenant_name` / `saasBootConfig.apiHost`；`scope == "saas"` 时要求 `isSaas()` 成立（`scope=="saas"` 且 `loginScope` 为空或 `"saas"`，`Storage.h:39-40`）且 `tenant_id` 非空。

企业账号在该实现里**不支持**：签到、个人积分、模型倍率显示（`AccountPool.cpp:823-824` 直接 return -1；`AccountPool.cpp:320` 走 saas 分支）。

### 2.7 DeviceProof：签名串、算法、以及 Kotlin 怎么落地

**签名串（content）逐字格式**（`WebLogin.cpp:106`）：

```
"POST\n" + "/trae/api/v3/oauth/ExchangeToken" + "\n" + clientId + "\n" + refreshToken + "\n" + timestamp + "\n" + nonce
```

即 6 段用 `\n` 连接：

```
POST
/trae/api/v3/oauth/ExchangeToken
ono9krqynydwx5
<refreshToken>
<unix 秒>
<32 位 hex nonce>
```

- `timestamp` = `time(nullptr)`（秒，十进制无前导 0）。
- `nonce` = uuid v4 **去掉所有 `-`** → 32 位 hex（`WebLogin.cpp:106`：`nonce.erase(remove(...,'-'))`）。
- `clientId` = `auth.clientId`，空则 `"ono9krqynydwx5"`。

**算法**（`WebLogin.cpp:89-94`）：

1. `hash = SHA-256(content 的 UTF-8 字节)`（32 字节）。
2. 用设备私钥做 **ECDSA P-256 + SHA-256** 签名，得到 **raw `r||s`（各 32 字节，共 64 字节）**（`BCryptSignHash` 输出 64 字节）。
3. 手工把 raw 转 DER：
   - 分别处理 `raw[0..31]` 与 `raw[32..63]`：去掉前导 `0x00`（至少保留 1 字节，即 `while (start+1<end && raw[start]==0) start++`）；
   - 若首字节最高位为 1，前置一个 `0x00`；
   - 每段编码为 `0x02, len, bytes`；
   - 外层 `0x30, contentLen, content`（源码直接用单字节长度，r/s 各 ≤ 33 字节，所以总长 ≤ 70，单字节长度成立）。
4. `Base64(DER)` → `DeviceProof.Signature`。

**Kotlin 落地（关键差异）**：

```kotlin
// 1) 生成 P-256 密钥对（AndroidKeyStore 或 BouncyCastle 均可）
val kpg = KeyPairGenerator.getInstance("EC")
kpg.initialize(ECGenParameterSpec("secp256r1"))
val kp = kpg.generateKeyPair()

// 2) 公钥 PEM：public.encoded 已经是 SubjectPublicKeyInfo DER，等价于 C++ 的 DER 前缀拼接
val b64 = Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)
val pem = buildString {
    append("-----BEGIN PUBLIC KEY-----\n")
    b64.chunked(64).forEach { append(it).append('\n') }
    append("-----END PUBLIC KEY-----\n")
}

// 3) 签名：SHA256withECDSA 输出【DER】，正好等于 C++ 手工拼的结果，直接 Base64
val sig = Signature.getInstance("SHA256withECDSA")   // 不要用 SHA256withECDSAinP1363Format
sig.initSign(kp.private)
sig.update(content.toByteArray(Charsets.UTF_8))
val signature = Base64.encodeToString(sig.sign(), Base64.NO_WRAP)
```

要点：

- **不要**再对 `SHA256withECDSA` 的输出做 raw→DER 转换（会双重编码）；也**不要**先自己 SHA-256 再 `NONEwithECDSA`。
- 若出于兼容必须用 `SHA256withECDSAinP1363Format`（输出 64 字节 raw `r||s`），则要按上面 C++ 的 4 步手工转 DER。
- 私钥持久化：C++ 存 CNG blob（Base64），Android 建议把 `ECPrivateKey.encoded`（PKCS#8 DER）Base64 存进 Keystore 加密的偏好里，导入时 `KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(...))`。**跨平台 blob 不通用**（CNG blob ≠ PKCS#8），所以迁移已有 Windows 账号时私钥不可复用，需要重新走一次网页登录。
- 签名内容里的 `timestamp` 允许本机时钟偏差（上游容忍度未确认，源码没有任何矫正逻辑）。

### 2.8 RefreshToken 刷新（网页登录凭据，带 DeviceProof）

`WebLogin::refresh`（`WebLogin.cpp:105-108`）：

```http
POST https://api.trae.cn/trae/api/v3/oauth/ExchangeToken
Content-Type: application/json
x-cloudide-token: {当前 accessToken}      ← 可能是已过期的旧 token，照样发送
```

```json
{
  "ClientID": "ono9krqynydwx5",
  "ClientSecret": "",
  "RefreshToken": "<refreshToken>",
  "DeviceInfo": { /* 与登录时完全相同的对象，含 DevicePublicKey */ },
  "DeviceProof": {
    "Signature": "<Base64(DER ECDSA)>",
    "Timestamp": 1769000000,
    "Nonce": "<32 位 hex>"
  },
  "IDEVersion": "3.4.0"
}
```

注意与首次交换的差异：`ClientSecret` 是**空串**（不是 `"-"`），无 `AuthCode`/`CodeVerifier`，多了 `DeviceProof`。

### 2.9 旧式刷新（无 DeviceProof）

`token::exchangeToken`（`TokenRefresh.cpp:33-113`），用于「凭证里没有 devicePrivateBlob」的账号（`AccountPool.cpp:112-120` 的分支）：

```http
POST {host}/cloudide/api/v3/trae/oauth/ExchangeToken
Content-Type: application/json
```

```json
{
  "ClientID": "ono9krqynydwx5",
  "RefreshToken": "<refreshToken>",
  "ClientSecret": "-",
  "UserID": "<userId>"
}
```

响应处理（`TokenRefresh.cpp:57-110`）：

- `status == 0` → 网络错误；`status != 200` → `HTTP {status}`。
- `ResponseMetadata.Error` 里存在 `Code` 或 `Message`（非 null）→ 「上游拒绝刷新，请重新登录」。
- 优先取 `Result`（其次 `result`），否则整个响应体；在该子树里**深度递归（最多 4 层）**找字符串字段：
  - Token：`Token` / `token` / `AccessToken` / `accessToken`
  - RefreshToken：`RefreshToken` / `refreshToken`
  - 过期：`TokenExpireAt` / `tokenExpireAt` / `expiredAt`
- `UserInfo` / `userInfo` 若是 JSON 字符串，解析后 `mergeMissing` 进 `auth.raw`（补 psd 等字段）。

Android 端建议：只有「网页登录账号」和「企业账号」两种，**不需要**实现这条路径（它是给读取本地 Trae 安装的账号用的，Android 无该数据源）。

### 2.10 TokenExpireAt 的处理

`Storage::parseExpiry`（`Storage.cpp:267-...`）：

- 纯数字：`strtod` 全串必须是数字；`> 1e12` 视为毫秒，除以 1000 → 秒级时间戳。
- ISO 8601（`%d-%d-%dT%d:%d:%lf`）：按 UTC 解释，再按后缀 `Z` / `±HH:MM` 校正偏移（`+` 或位置 >10 的最后一个 `-` 视为偏移起点）。
- 解析失败返回 `0`（未知）。

刷新时机（`TokenRefresh.cpp:13-18`）：

```
如果 refreshToken 为空 → 不刷新
如果 expiredTs == 0（未知） → 不主动刷
否则 now >= expiredTs - 1800（提前 30 分钟）→ 需要刷新
```

`AccountPool::ensureFreshToken`（`AccountPool.cpp:88-131`）的实际决策链：

1. `retired` → false。
2. `credentialDirty` → 先落盘。
3. `!needsRefresh()` 且 `expiredTs != 0` → 直接返回 true；**若 `expiredTs == 0` 则继续走刷新（fail-safe 试一次）**。
4. 企业账号 → `saas::refreshToken`；失败时只要 `expiredTs > now` 就仍返回 true（旧 token 可能有效）。
5. 有 `devicePrivateBlob` → `webLogin::refresh`；失败同上。
6. 否则 → `token::exchangeToken`；失败时 `expiredTs == 0 || expiredTs > now` 返回 true。
7. 刷新成功 → 标记 `credentialDirty` 并立即持久化（失败则返回 false）。

触发器：每个聊天/模型/集成请求入口都会调一次 `ensureFreshToken`（`Facade.cpp:302`、`ResponsesApi.cpp:672`、`ModelCatalog.cpp:551`）。**没有**后台定时刷新线程。

### 2.11 从本地 Trae 安装读凭据（Android 无对应数据源，仅存档）

为完整起见记录，Android 端不需要实现。

- 账号来源目录：`%APPDATA%\{Trae CN|TRAE SOLO CN|Trae Work CN|Trae|TRAE SOLO}\User`，editionId 依次 `cn`/`solo`/`work`/`sg`/`solo-sg`（`Storage.cpp:70-89`）。
- 凭据在 `globalStorage\storage.json` 的键 **`iCubeAuthInfo://icube.cloudide`**（`Storage.cpp:360`），值是 tc 加密 base64 或明文 JSON（以 `{` 开头视为明文，`Storage.cpp:365-377`）。
- 解密出的 JSON 字段（`Storage.cpp:383-390`）：`token|accessToken|AccessToken|access_token`、`refreshToken|RefreshToken|refresh_token`、`userId|UserID|userID|user_id|uid`、`expiredAt|TokenExpireAt|tokenExpireAt|expireAt`、`host|Host`、`clientID|ClientID|clientId`。
- tc 解密算法（`Storage.cpp:206-262`）：base64 → 布局 `[6B header][32B random][N 密文]`；header `74 63 05 10 00 00`（AES）或 `12 39 20 20 02 03`（AES_PRIVATE）；`salt = (私有? SALT_C^SALT_D : SALT_A^SALT_B)`（4 个 64 字节硬编码盐，`Storage.cpp:26-49`）；`f = SHA512(SHA512(random32) || salt)`；`key = f[0..16]`、`iv = f[16..32]`；AES-128-CBC 解密；明文 = `[64B SHA512(body)][body(PKCS7)]`，校验哈希后去 padding。
- machineId / deviceId（`Storage.cpp:91-204`）：`storage.json` 的 `telemetry.machineId`（≥32 字符）、`telemetry.devDeviceId`、安装根目录 `machineid` 文件；AHA 设备 ID 在 `aha\TinyStorage` 的 `tiny_storage_data["aha.device.device_id"]`（tc 加密，取 `device_id_str`）。

---

## 3. 上游聊天通道：`/api/agent/v3/llm_utils_chat`

### 3.1 调用与超时

`UpstreamSolo.cpp:334-340`：

```http
POST {soloHost 或 auth.host}/api/agent/v3/llm_utils_chat
<ideHeaders(sse = true)>
```

- 连接/解析/发送阶段超时 `15s`（`Http.cpp:279` 的 `open(..., 15000)` → `WinHttpSetTimeouts(15000,15000,30000,60000)`，因为 `useRequestTimeouts=false`），等响应头超时 `30s`（同处第 3 个参数）。
- 首帧超时 `firstEventTimeoutSec * 1000`（默认 120s），之后每帧读超时 `upstreamTimeoutSec * 1000`（默认 120s）（`UpstreamSolo.cpp:337-339`、`Config.h:19-20`）。
- 上游强制 `stream: true`，客户端无论如何都要按 SSE 处理。
- `status != 200`：读完错误体（最多 800 字节，报错只取前 400），`code = (status == 401 ? 1001 : 0)`，`error = "solo chat HTTP {status}: {body}"`（`UpstreamSolo.cpp:342-352`）。

### 3.2 请求体完整结构

`UpstreamSolo.cpp:283-332`。字段**插入顺序**如下（保序 JSON；顺序大概不重要，但这是实测可用的形态）：

```json
{
  "session_id": "550e8400-e29b-41d4-a716-446655440000",
  "conversation_id": "550e8400-e29b-41d4-a716-446655440000",
  "messages": [ /* 见 §3.3 */ ],
  "function": "chat_v3",
  "stream": true,
  "config_name": "claude-sonnet-4.5",
  "mode_type": 1,
  "context_window_size": 1000000,
  "model": "claude-sonnet-4.5",
  "model_name": "claude-sonnet-4.5__dev",
  "config_source": 1,
  "is_custom_model": false,
  "provider": "anthropic",
  "reasoning_effort": "high",
  "tools": [
    {
      "type": "function",
      "function": {
        "name": "get_weather",
        "description": "...",
        "parameters": "{\"type\":\"object\",\"properties\":{}}"   // 注意是 JSON 字符串
      }
    }
  ],
  "tool_choice": "auto"
}
```

逐字段规则：

| 字段 | 值 | 来源 |
| --- | --- | --- |
| `session_id` | 每请求新 uuid v4 | `UpstreamSolo.cpp:64`、`:285` |
| `conversation_id` | 个人账号 = `session_id`；企业账号 = 另一个新 uuid | `UpstreamSolo.cpp:286-287` |
| `messages` | §3.3 | `UpstreamSolo.cpp:288` |
| `function` | `caps.ideFunction`（来自目录 `raw_chat_function`，缺省 `chat_v3`）；若模型**不是**来自 IDE 详情目录则固定 `chat_v3` | `UpstreamSolo.cpp:291-293` |
| `stream` | 恒 `true` | `UpstreamSolo.cpp:294` |
| `config_name` | `caps.configName`（空则用请求的 model） | `UpstreamSolo.cpp:284`、`:295` |
| `mode_type` | Max 模式才出现，值 `1` | `UpstreamSolo.cpp:300` |
| `context_window_size` | Max 模式才出现；`req.maxContextWindow > 0 ? 它 : 1000000` | `UpstreamSolo.cpp:301-302` |
| `model` / `model_name` | 均为：`ideChatCapable && modelName 非空 ? modelName : configName`；Max 模式时若目录给了 `maxModelName`（`*__max` 档案）则用它 | `UpstreamSolo.cpp:297-299`、`:306-307` |
| `config_source` | `caps.configSource`（目录里几乎总是 1） | `UpstreamSolo.cpp:308` |
| `is_custom_model` | 恒 `false` | `UpstreamSolo.cpp:309` |
| `provider` | `caps.provider`（目录字段，可能为空串） | `UpstreamSolo.cpp:310` |
| `reasoning_effort` | 仅当 clamp 后的档位非空才出现；值原样透传（`low`/`high`/`extra_high`/`light`…） | `UpstreamSolo.cpp:312-314` |
| `tools` | 仅当有工具；`parameters` 是**序列化后的 JSON 字符串**，空则 `"{}"` | `UpstreamSolo.cpp:316-330` |
| `tool_choice` | 与 `tools` 同时出现，恒 `"auto"` | `UpstreamSolo.cpp:331` |

`reasoning_effort` 的取值链（`Facade.cpp:23-56`，`resolveSettings`）：
请求级 `reasoning_effort` → `config.json` 的 `models[config_name].reasoningEffort` → `defaults.reasoningEffort` → 都为空时取目录的 `default_level`（仅当 `support_thinking`）；最终经 `clampEffort` 校验（§4.7），不合法则**整个字段不发送**。

### 3.3 messages 构造规则

归一化模型（`include/upstream/Upstream.h:47-56`）：`role`、`content`（纯文本聚合）、`parts[]`（Text/Image，有图片时优先）、`toolCalls[]`、`toolCallId`、`toolName`。

上游 `messages[]` 的每条结构（`UpstreamSolo.cpp:124-273`）：

一条普通消息：

```json
{ "role": "user", "content": [ { "type": "text", "text": "你好" } ] }
```

带图片：

```json
{
  "role": "user",
  "content": [
    { "type": "text", "text": "这张图里是什么" },
    { "type": "image_url", "image_url": { "url": "data:image/png;base64,iVBOR..." } }
  ]
}
```

规则逐条：

1. `role == "developer"` → 改写成 `"system"`（`UpstreamSolo.cpp:190`）。
2. 文本块统一 `{"type":"text","text":...}`；**空文本块不追加**（`UpstreamSolo.cpp:126-133`）。`content` 为空数组的消息整条丢弃（`UpstreamSolo.cpp:170-172`）。
3. 所有文本在上行前做**标签消毒**（`sanitizeToolTags`，`UpstreamSolo.cpp:105-122`）：把 `</opencode_tool_call>`→`</tool_invoke>`、`<opencode_tool_call>`→`<tool_invoke>`、`</opencode_tool_result>`→`</tool_result>`、`<opencode_tool_result`→`<tool_result`。原因：上游会把 opencode 原生标签当成自己的工具协议并中途挂起。**必须照做**，否则工具轮会卡死。
4. 图片块：`{"type":"image_url","image_url":{"url": <原始 url 或 data URI>}}`（`UpstreamSolo.cpp:135-142`）。
5. `role == "tool"`：
   ```json
   { "role": "tool", "tool_call_id": "<id 或 unknown>", "name": "<工具名，可省>", "content": [ { "type": "text", "text": "<工具输出>" } ] }
   ```
   - 图片部分**不能**放在 tool 消息里（上游会丢弃）：拆出来变成一条**额外的 `role: "user"` 消息**，内容首块是标记文本 `"Tool result image: " + JSON{"tool_call_id":..,"tool_name":..}`，后接图片块；若原 tool 文本为空则塞一句 `"Images follow."`（`UpstreamSolo.cpp:196-232`）。
   - 这些用户图片消息先压入 `pendingImages`，等**同一轮所有 tool 结果发完**再统一 append，保证「调用/结果连续配对」（`UpstreamSolo.cpp:183-191`、`:271`）。
   - 若 tool 消息没有文本又没图片，则本条 tool 消息 content 为空数组（`UpstreamSolo.cpp:234-237`）。
6. `role == "assistant"` 且带工具历史（`UpstreamSolo.cpp:241-262`）：

```json
{
  "role": "assistant",
  "content": [ { "type": "text", "text": "我来查一下" } ],
  "tool_calls": [
    {
      "id": "call_xxx",
      "type": "function",
      "function_call": { "name": "get_weather", "arguments": "{\"city\":\"上海\"}" }
    }
  ]
}
```

- **关键**：工具体键名是 `function_call`，不是 OpenAI 的 `function`（`UpstreamSolo.cpp:255-258`）。
- `name` 为空的条目**剔除**（`UpstreamSolo.cpp:246`）。
- `id` 为空则生成 `"call_" + uuid`（`UpstreamSolo.cpp:257`）。
- `arguments` 为空则 `"{}"`。
- 同一轮多个 tool_calls 全部放在一条 assistant 消息里。
7. 若最终 messages 为空数组，追加一条 `{"role":"user","content":[{"type":"text","text":""}]}`（`UpstreamSolo.cpp:272`，注意这里文本是空串，`appendSoloText` 只跳过 `text.empty()` 的入参，此处是占位逻辑）。

### 3.4 SSE 响应：帧语法与事件清单

**帧语法**（上游 → 本服务）：标准 `text/event-stream`，按行解析（`SseParser.cpp:26-58`）：

- 行尾 `\n`，允许 `\r\n`（去掉尾部 `\r`）。
- 空行 = 派发当前事件；`event:` 与 `data:` 前缀后可跟若干空格/Tab；多行 `data:` 用 `\n` 拼接；`:` 开头为注释/心跳；`id:`/`retry:` 忽略。
- 事件名为空时按 `"message"` 处理。
- 流结束（无末尾空行）时把残留缓冲再派发一次（`SseParser::finish`）。
- 事件名比较前统一转小写（`UpstreamSolo.cpp:397-399`）。

**事件处理表**（`UpstreamSolo.cpp:396-548`）：

| 事件名 | 处理 |
| --- | --- |
| `request_wait_in_queue`、`queue_begin` | 排队开始（`queued++`） |
| `queue_end` | 排队结束（`queued--`） |
| `[DONE]`（作为 data 内容） | 立即结束读取，`sawDone = true` |
| `error` | `code = data.code`，`error = "trae {code}: {data.message}"`，终止 |
| `token_usage` / `notify_usage` / `usage` | 取用量；见 §3.5 |
| `progress_notice` / `metadata` / `extra_info` / `timing_cost` | 忽略 |
| `done` | 先 flush 累积的工具调用，再取 `data.finish_reason`（空则 `stop`），终止 |
| `output` / `message` / `text` | 正文/工具增量，见下 |
| 其他任意事件名 | 不解析，直接丢弃（只有上面三个名字承载内容） |

`output`/`message`/`text` 的 data 结构（一次可同时有多种字段）：

```json
{
  "content": "增量文本",
  "response": "增量文本",
  "reasoning": "思考增量",
  "reasoning_content": "思考增量",
  "tool_calls": [
    {
      "index": 0,
      "id": "call_abc",
      "function_call": { "name": "get_weather", "arguments": "{\"ci", "partial_arguments": "{\"ci" }
    }
  ]
}
```

- `content` 与 `response` **都是增量**（不是累计快照），重复片段也必须原样转发（注释举的例子：连续两个 `/my`）（`UpstreamSolo.cpp:501-516`）。两者都有时按 `content` 先、`response` 后的顺序各发一次。
- `reasoning` / `reasoning_content` 同样是增量（`UpstreamSolo.cpp:517-533`）。
- `tool_calls[]` 允许 `function_call` 或 OpenAI 形态 `function`（`UpstreamSolo.cpp:465-478`）。

**工具调用重组算法**（`UpstreamSolo.cpp:459-500`，按 `index` 建 map）：

```
idx = tc.index（缺省用数组下标）
id / name：非空即覆盖
args：
  若 partial_arguments 非空 → args += partial_arguments          （增量片段）
  否则若 arguments 非空：
     args 为空 → args = arguments
     否则若 arguments 以当前 args 为前缀且更长 → args = arguments   （累计快照）
     否则若 arguments == args → 忽略
     否则 → args += arguments                                    （增量片段）
```

所有工具调用**不实时下发**，在 `done` 事件到时按 index 升序一次性下发（`flushNativeTools`，`UpstreamSolo.cpp:435-448`、`:448`）；`name` 仍为空的条目跳过；`args` 为空补 `"{}"`。

### 3.5 usage 提取

`token_usage` / `notify_usage` / `usage` 的 data（`UpstreamSolo.cpp:416-445`）：

```json
{
  "prompt_tokens": 1234,
  "completion_tokens": 567,
  "total_tokens": 1801,
  "cache_read_input_tokens": 900,
  "cache_creation_input_tokens": 0,
  "reasoning_tokens": 120
}
```

优先：若 data 里有 `usage` 对象，直接整体当作 usage。否则读平铺字段并组装：

```json
{
  "prompt_tokens": 1234,
  "completion_tokens": 567,
  "total_tokens": 1801,
  "prompt_tokens_details": { "cached_tokens": 900, "cache_creation_input_tokens": 0 },
  "completion_tokens_details": { "reasoning_tokens": 120 }
}
```

（`total_tokens` 为 0 时用 `prompt + completion`；三者都 ≤ 0 则不记录。）

同一事件还会触发积分事件解析（`AccountPool::updateCreditsFromEvent`，`AccountPool.cpp:425-436`）：在事件 JSON 任意深度找 `usage_summary.remaining_amount|available_amount`（优先）、`usage_summary.total_amount - consumed_amount`、`cn_credits_remain_info|credits_remain_info|creditsRemainInfo` 里的 `ide_credits|ideCredits|remaining_amount|available_amount`、或顶层 `ide_credits|ideCredits`，最多递归 8/10 层。企业账号直接返回 false。

### 3.6 会话用量补查（`get_session_usage`）

只在**个人账号**且聊天成功后执行（`UpstreamSolo.cpp:556-566`、`:19-96`）：

```http
POST https://trae-api-cn.mchost.guru/api/v1/commercial/get_session_usage
Accept: application/json
（其余 ideHeaders 沿用本次聊天请求的头，含 Authorization 等）
x-request-id: {每次重试都换新 uuid}
```

（主机取 `kSoloHost`，路径 `/api/v1/commercial/get_session_usage`，见 `UpstreamSolo.cpp:78`。）

```json
{ "session_id": "<本次聊天的 session_id>" }
```

- 重试：最多 3 次，第 i 次前 sleep `200*i` ms（i=1,2 即 200/400ms），总体截止 2500ms，每次请求超时 800ms；遇到 4xx（除 408/429）不重试（`UpstreamSolo.cpp:56-95`）。
- 成功判定（`applySessionCacheUsage`，`UpstreamSolo.cpp:24-52`）：响应的 `user_usage_group_by_session` 是对象、其 `session_id` 等于本次 session、其 `extra_info` 里 `input_token`/`output_token`/`cache_read_token` 都是非负整数且 `input>0`、`cached<=input`，并且 `input == SSE 的 prompt_tokens`、`output == completion_tokens`；满足则把 `prompt_tokens_details.cached_tokens = cache_read_token`（其它细分保留）。
- 任何失败都**只**记日志，不把计费失败升级成聊天失败。

Android 端可视为可选优化（只影响 `cached_tokens` 的准确性）。

### 3.7 结束与错误

读取循环（`UpstreamSolo.cpp:535-548`）：逐行 `readLine` → `sse.feed(line + "\n")`；`sawDone` 或客户端断开即停；然后 `sse.finish()`。

结果判定：

- 客户端断开（sink 返回 false）→ `clientAborted = true`，`ok = false`（`UpstreamSolo.cpp:549-552`）。
- 有 error → 直接返回。
- **没有 `done`/`[DONE]`** → `code = -1`，错误串为「上游排队期间：…」+（`stream.error` 或「上游提前关闭流，未收到结束事件」）（`UpstreamSolo.cpp:554-560`）。
- 成功 → `ok = true`，`model = configName`。

401 重试：`upstreamDispatch`（`Upstream.cpp:184-195`）在 `!ok && !clientAborted && (code == 1001 || httpStatus == 401)` 时 `ensureFreshToken` 后再打一次；因为 401 在握手阶段就返回，此时还没有向下游发过任何事件。

---

## 4. 模型目录（`/api/ide/v1/get_detail_param`）

### 4.1 请求

`ModelCatalog::refreshOnce`（`ModelCatalog.cpp:385-533`）：

```http
POST {soloHost 或 auth.host}/api/ide/v1/get_detail_param
<ideHeaders(sse = false)>          ← Accept: application/json
（超时 30000ms）
```

```json
{
  "function": "chat_v3",
  "config_names": null,
  "need_prompt": false,
  "current_config_info": null,
  "poly_prompt": true,
  "mode_type": null,
  "agent_type": null
}
```

`function` 依次取 `"chat_v3"` 与 `"solo_agent"`，两次请求，两份结果合并（`ModelCatalog.cpp:496-497`）。`null` 字段是**真的发 null**（不是省略）。

### 4.2 返回结构与解析顺序

```json
{
  "data": {
    "config_info_list": [
      {
        "config_name": "claude-sonnet-4.5",
        "config_source": 1,
        "config_switch": true,
        "is_invisible_to_user": false,
        "max_mode": false,
        "display_config": {
          "display_name": "Claude Sonnet 4.5",
          "max_mode": false,
          "is_custom_model": false
        },
        "context_window_size": { "default": 200000, "max": [200000, 1000000] },
        "max_tokens": 64000,
        "provider": "anthropic",
        "reasoning_effort_config": {
          "support_thinking": true,
          "options": ["low", "high", "extra_high"],
          "default_level": "high"
        },
        "display_contact_config": "{...JSON 字符串...}",
        "model_detail_list": [
          {
            "model_name": "claude-sonnet-4.5__dev",
            "raw_chat_function": "chat_v3",
            "config_source": 1,
            "max_mode": false,
            "context_window_size": { "default": 200000, "max": [1000000] },
            "prompt_max_tokens": 936000,
            "max_turn": 500,
            "features": "{...JSON 字符串...}"
          },
          { "model_name": "claude-sonnet-4.5__max", "max_mode": true, "max_tokens": 64000 }
        ]
      }
    ]
  }
}
```

解析契约（逐条，全部有源码依据）：

1. 根节点优先取 `data`（对象），否则整个响应体（`ModelCatalog.cpp:424-426`）。
2. 必须有 `config_info_list` 数组，否则该次目录拉取判失败（`ModelCatalog.cpp:427-432`）。
3. 遍历每个 `config_info_list[i]`：
   - `config_name`；为空跳过（`ModelCatalog.cpp:436`、`:455`）。
   - 跳过条件：`is_invisible_to_user == true` **或** `config_switch == false`（`config_switch` 默认 true）（`ModelCatalog.cpp:436-437`）。
   - 跳过条件：`display_config.is_custom_model == true`（自定义连接）（`ModelCatalog.cpp:438-442`）。
   - `parentMax = config_info.max_mode || display_config.max_mode`（`ModelCatalog.cpp:439-443`）。
   - `config_source`（缺省 1）；主目录（`chat_v3`/`solo_agent`）且 `config_source == 1` 且名字不是内部模型 → 记入 `primaryVisibleNames`（大小写不敏感去重）（`ModelCatalog.cpp:446-457`）。
   - 必须遍历 `model_detail_list`；缺省则跳过该 config（`ModelCatalog.cpp:458-459`）。
4. 每个 `model_detail_list[j]`（`ModelCatalog.cpp:460-492`）：
   - 先 `capsFromModelJson(config_info 项, c)`，再 `capsFromModelJson(detail 项, c)`，后者覆盖前者（两层合并），最后强制 `c.configName = config_name`（`ModelCatalog.cpp:463-471`）。
   - `ideChatCapable = true`；`ideFunction = detail.raw_chat_function || functionName`（即 `chat_v3` / `solo_agent`）（`ModelCatalog.cpp:468-470`）。
   - 名字是内部模型或 `configSource != 1` → 跳过（`ModelCatalog.cpp:472`、`:483`）。
   - `parentMax == true` → `c.maxMode = true`（`ModelCatalog.cpp:473`）。
   - `detailModelName = detail.model_name`；`isMaxDetail = detail.max_mode == true || detailModelName 以 "__max" 结尾`；成立时 `c.maxModelName = detailModelName`（`ModelCatalog.cpp:474-480`）。
   - 按 `config_name`（大小写不敏感）合并进结果表，用 `mergeCaps`（`ModelCatalog.cpp:484-491`）。
5. **任一目录失败则整次刷新失败**：`if (!allCatalogsOk) return false;`（`ModelCatalog.cpp:499`）。
6. 主目录成功且 `primaryVisibleNames` 非空时，把结果裁剪成只剩这些名字（`ModelCatalog.cpp:501-509`）。
7. 结果为空 → 错误「模型表为空（账号未登录或上游不可达）」并写 `cacheErr`（`ModelCatalog.cpp:510-515`）。
8. 提交前校验账号未退役且 generation 未变（`ModelCatalog.cpp:517-528`）。

### 4.3 能力字段表（`capsFromModelJson`，`ModelCatalog.cpp:114-320`）

| 目标字段 | 上游字段（按顺序取第一个存在者） | 默认值 / 说明 |
| --- | --- | --- |
| `configName` | `config_name` / `name` / `configName` | — |
| `modelName` | `model_name` / `modelName` / `raw_model_name` | 缺省 = configName |
| `displayName` | `display_model_name` / `display_name` / `displayName`；再回退 `display_config.display_name` | 缺省 = configName |
| `configSource` | `config_source` / `configSource` | `1` |
| `provider` | `provider` | 空串 |
| `isPreset` | `is_preset` | `true` |
| `maxMode` | `max_mode`(bool) / `is_dollar_max`(bool) / `display_config.max_mode` | 三者取或，`false` |
| `cwDefault` | `context_window_size.default`；`context_window_tokens.dev`；`features.context_windows.data.dev_context` | `200000`（`Upstream.h:122`） |
| `cwMax[]` | `context_window_size.max`（数组或单数字）；`context_window_tokens.max`；`features.context_windows.data.max_context` / `max_context_list[]` | 空 |
| `promptMaxTokens` | `prompt_max_tokens` | `936000` |
| `maxTokens` | `max_tokens` | `64000` |
| `maxTurn` | `max_turn`；`features.context_windows.data.max_turns` | `500` |
| `supportThinking` | `reasoning_effort_config.support_thinking == true` 且 `options` 解析成功；或 `reasoning_effort_options` 非空 | `false` |
| `effortOptions[]` | `reasoning_effort_config.options[]`（全为字符串、转小写、无重复才采用） | 空 |
| `effortOptionsExt[]` | `reasoning_effort_options[]`（字符串、转小写、去重） | 空 |
| `effortDefault` | `reasoning_effort_config.default_level`（须在 options 内，否则取 options[0]）；`reasoning_effort_options` 存在时用 `default_reasoning_effort` | 空 |
| `vision` | 见下 | 无明确信号时 `true` |
| `present` | — | 解析到即 `true` |

`features` 与 `display_contact_config` 都是 **JSON 字符串**（`Json::parse` 后才能读）；`features` 也接受直接是对象（`ModelCatalog.cpp:265-269`、`:168-173`）。

视觉能力探测（`detectVision`，`ModelCatalog.cpp:77-112`）：

- 布尔键：`support_vision`、`vision_support`、`vision_enabled`、`support_image`、`support_image_input`、`image_input_enabled`、`multimodal`、`is_multimodal`、`support_multimodal`、`vision`（字符串 `"true"/"1"/"yes"` 也算真）。
- 数组键：`capabilities`、`modalities`、`tags`、`features_list`，元素字符串含 `vision`/`image`/`multimodal` 即真。
- 模型条目与 `features` 对象两处都扫；**一次明确信号都没有 → `vision = true`**（宁可透传，上游会报错）（`ModelCatalog.cpp:313-317`）。

计费倍率（`display_contact_config`，`ModelCatalog.cpp:150-235`）：

```json
{
  "consumption_rate": { "data": { "rate": 0.4 } },
  "discount": {
    "subKey": "member_discount",
    "data": {
      "original_consumption_rate": 0.4,
      "consumption_rate": 0.2,
      "member_discount": 50,
      "is_discount_matched": true
    }
  },
  "activity_discount": {
    "data": {
      "current": {
        "discount_type": "off_peak",
        "before_consumption_rate": 0.16,
        "consumption_rate": 0.08,
        "discount": 50
      },
      "member": { "after_consumption_rate": 0.08 },
      "off_peak": {
        "time_windows": [
          { "weekdays": [1,2,3,4,5], "start_minute": 0, "end_minute": 480 }
        ]
      }
    }
  }
}
```

映射：`rateBase = consumption_rate.data.rate`（无 data 时取自身）、`rateMember = discount.data.consumption_rate` + `memberDiscountOff = discount.data.member_discount`、`rateActivity = activity_discount.data.current.consumption_rate`、`activityType = current.discount_type`、`rateActivityBefore = current.before_consumption_rate`、`rateActivityMember = activity_discount.data.member.after_consumption_rate`、`offPeakWindows[] = off_peak.time_windows[{weekdays[ISO 1=周一..7=周日], start_minute, end_minute}]`（只收 `end > start` 的窗口）。所有数字 ≤0 视为「未给」（保持 0）。

倍率生效算法（`modelRateView`，`Upstream.cpp:78-131`；纯展示用）：

```
original = rateActivityBefore>0 ? rateActivityBefore : rateBase
member   = payIdentity > 0            // 0=Free，-1 未知按非会员
effective = original
if rateActivity > 0:
    offPeakKind = offPeakWindows 非空 || activityType == "off_peak"
    tag = (activityType=="limited" ? 限时折扣 : activityType=="subsidy" ? 专属补贴
          : offPeakKind ? 闲时折扣 : 专属补贴)
    if offPeakKind:
        inOffPeak = 北京时间(UTC+8) 当前 ISO 星期 ∈ weekdays 且 start_minute <= minuteOfDay < end_minute
        member     → candidate = rateActivityMember>0 ? rateActivityMember : rateActivity
        !member && inOffPeak → candidate = rateActivity
        else candidate = 0
    else:
        candidate = rateActivity；若 member && rateActivityMember>0 && rateActivityMember<candidate → candidate = rateActivityMember
    if candidate>0 && (effective<=0 || candidate<effective): effective = candidate, 打 tag
if member && rateMember>0 && (effective<=0 || rateMember<effective): effective = rateMember, 清 tag
memberTeaser = !member && rateMember>0
```

会员身份 `payIdentity` 来自 `POST {host}/trae/api/v2/pay/ide_user_pay_status`：

```json
{ "trae_client": "IDE", "device_id": "<deviceId 或 machineId>" }
```

响应取顶层 `user_pay_identity`（数字）：`0=Free, 1=Pro, 2=Pro+, 3=Ultra, 4=Trial, 5=Lite, 100=Express`，其他/缺失保持旧值（`AccountPool.cpp:269-297`、`:253-265`）。

### 4.4 内部模型黑名单

`isInternalModelName`（`ModelCatalog.cpp:43-70`）——命中即不进入 `/v1/models`：

- 前缀：`custom_`、`search_agent`、`browser_use`、`computer_use`、`file_search`、`explore_`
- 后缀：`-auto`
- 完全等于：`doubao-for-auto`、`glm-4.7`、`glm-4.6`、`minimax-m2`、`minimax-m2.1`、`kimi-k2-0905`
- 完全等于：`summary`、`fast_apply`、`fast_apply_new`、`title_generation`、`input_optimization`、`context_selection`

### 4.5 同一模型的档案合并（`mergeCaps`）

`ModelCatalog.cpp:322-379`。要点：

- 标量取「有值者优先」，数值取 **max**（`cwDefault`、`promptMaxTokens`、`maxTokens`、`maxTurn`）。
- `cwMax` 取并集（保序去重）。
- `maxMode`、`ideChatCapable`、`supportThinking`、`vision` 取 **或**。
- `ideFunction` / `modelName`：来自 IDE 详情目录且 `modelName` 含 `__dev` 的档案会**覆盖** `modelName`（`ModelCatalog.cpp:334-336`）。
- `maxModelName` 只在为空时填充。
- 倍率字段只在为 0 时填充；`offPeakWindows` 只在为空时填充。

### 4.6 刷新策略

`ModelCatalog::start`（`ModelCatalog.cpp:536-569`）：

- 单 worker 线程；如果没有任何账号 → 错误「未发现可用账号」。
- 有账号 → 先 `ensureFreshToken`，再 `refreshOnce`。
- 成功 → 等 3600 秒或直到 `requestRefresh()`；失败 → 等 300 秒重试（`ModelCatalog.cpp:560`）。
- 元数据请求**不占**聊天并发槽（`ModelCatalog.cpp:541-543` 注释）。
- `requestRefresh()`（`ModelCatalog.cpp:366-375`）：`generation++`、清缓存、清错误、`attempted=false`、`everOk=false`、`version++`、唤醒。
- 触发点：登录/切换/删除账号后（`Credentials.cpp:87`、`Credentials.cpp:97`）。

`all()`（`ModelCatalog.cpp:374-382`）：等到第一次尝试完成（`m_attempted`）；账号退役或目录归属的账号 key 变了 → 返回「当前账号的模型目录尚未就绪」。账号 key = `credentialId|credentialGeneration|userId|tenantId`（`ModelCatalog.cpp:362-364`）。

`get()`（`ModelCatalog.cpp:571-603`）：先大小写不敏感精确匹配 `configName`，再 `displayName` 子串模糊匹配。

### 4.7 档位与 Max 的 clamp

`clampEffort`（`Upstream.cpp:48-71`）：

```
want 为空 → supportThinking 时返回 default_level（小写），否则 ""
supportThinking == false → ""
want 转小写后：若 options 或 optionsExt 任一非空 → 必须在并集里，否则 ""
两者都为空 → ""（即绝不透传）
```

`normalizeEffortValue` **只做小写化**，不映射档位名（`Upstream.cpp:41-45`）。内置档位集合见 `ConfigSchema.h:14`：`light` / `low` / `high` / `extra_high`（中文标签 轻/高/极高）。

`clampMaxMode`（`Upstream.cpp:133-151`）：

```
!want 或 !caps.maxMode → outWindow = cwDefault>0?:200000，返回 false（不进 Max）
否则在 cwMax 中挑：cfgWindow>0 时取「≤cfgWindow 且最大」的值；cfgWindow==0 时取最大值
best<=0 → 1000000
返回 true
```

### 4.8 `/v1/models` 每项字段映射

`Facade.cpp:684-726`：

```json
{
  "id": "claude-sonnet-4.5",
  "object": "model",
  "created": 1769000000,
  "owned_by": "trae",
  "display_name": "Claude Sonnet 4.5",
  "max_mode": true,
  "context_window_size": { "default": 200000, "max": [1000000] },
  "reasoning_effort_options": ["low", "high", "extra_high"],
  "multimodal": true
}
```

`display_name` 优先取 `config.json` 的 `models[config_name].displayName`；`reasoning_effort_options` = 内置 options + 外部 options（拼接）；`multimodal` = `caps.vision`。

---

## 5. OpenAI 兼容层（下游）

### 5.1 路由表

`apiRegisterRoutes`（`Facade.cpp:763-807`），顺序严格如下：

1. `GET /health` → 200（**不鉴权**）（`Facade.cpp:766-772`）
2. `OPTIONS` 且路径 ∈ {`/v1/models`, `/v1/status`, `/v1/chat/completions`, `/v1/responses`} → CORS 预检 200（**不鉴权**）（`Facade.cpp:774-792`）
3. 其余全部先 `checkAuth`，失败 → 401
4. `GET /v1/models`、`GET /v1/status`、`POST /v1/chat/completions`、`POST /v1/responses`
5. 其他 → 404 `{"error":{"message":"未知路径: x","type":"invalid_request_error"}}`

服务默认监听 `127.0.0.1:8317`；`allowLan` 时监听 `0.0.0.0`；端口非法回退 8317（`Config.h:13-15`、`Config.cpp:64-66`、`HttpServer.cpp` 的 bind 逻辑）。

### 5.2 鉴权

`checkAuth`（`Facade.cpp:235-250`）：

- `service.allowAnyApiKey == true` → 直接放行。
- `service.apiKey` 为空 → 拒绝。
- `Authorization` 头：去掉前缀 `"Bearer "`（7 字符），再去掉所有前导空格，**全等**比较。
- 或 `x-api-key` 头全等比较。
- 失败响应（`Facade.cpp:795`）：

```json
{ "error": { "message": "API Key 无效", "type": "authentication_error", "code": "invalid_api_key" } }
```

请求头键在服务内部统一小写（`HttpServer.h:9-14`），所以 `X-API-Key`/`x-api-key` 等价。

### 5.3 CORS

- 所有 `respond()` 响应（含错误）都带 `Access-Control-Allow-Origin: *`（`HttpServer.cpp:298-299`）。
- 流式响应（`beginStream`）也带 `Access-Control-Allow-Origin: *`，并带 `Cache-Control: no-cache`、`Transfer-Encoding: chunked`（`HttpServer.cpp:311-320`）。
- 预检（`Facade.cpp:774-792`）：200 + `text/plain` 空体，头：
  - `Access-Control-Allow-Methods: GET, POST, OPTIONS`
  - `Access-Control-Allow-Headers: <回显 access-control-request-headers（校验字符集，长度≤8192）>`，缺失时默认 `Authorization, Content-Type, X-API-Key`
  - `Access-Control-Max-Age: 600`
  - `Vary: Access-Control-Request-Headers`

### 5.4 `/health`

```json
{ "status": "ok", "time": 1769000000 }
```

`Facade.cpp:766-772`。

### 5.5 `/v1/models`

先 `acquire(8000)` 拿账号槽；拿不到：`503` + `{"error":{"message":"账号并发繁忙，请稍后重试"|"无可用账号","type":"api_error"}}`（`Facade.cpp:685-691`）。

成功后：

```json
{
  "object": "list",
  "data": [ /* 见 §4.8 */ ],
  "warning": "目录错误文本（仅当 err 非空）"
}
```

被 `config.json` 里显式禁用（`models[id].enabled == false`）的模型会被过滤掉（`Facade.cpp:697-698`）。

### 5.6 `/v1/status`

`Facade.cpp:728-760`：

```json
{
  "service": { "host": "127.0.0.1", "port": 8317, "allowLan": false },
  "settings": { "reasoningEffort": "high", "isMaxMode": 0 },
  "accounts": [
    {
      "nickname": "Trae-1234",
      "edition": "cn",
      "credits": 1234.5,
      "accountType": "personal",
      "tenantName": "",
      "enterpriseUsage": { },
      "active": 1,
      "lastUsed": 1769000000
    }
  ]
}
```

- `settings.reasoningEffort` 为空字符串时序列化为 `null`。
- 企业账号 `credits` 为 `null`，额外带 `tenantName` + `enterpriseUsage`。
- `queued`（上游排队数）**没有**出现在 `/v1/status` 里（只在桌面 UI 用，`StatusPage.cpp:78-81`）——见 §8 未确认项。

### 5.7 `/v1/chat/completions` 请求解析

`Facade.cpp:283-...`。

识别的字段：

| 字段 | 语义 | 代码 |
| --- | --- | --- |
| `model` | 缺省 `"auto"`；按 `config.json` 的 alias / 目录 `config_name` / `display_name` 模糊解析 | `Facade.cpp:290`、`Facade.cpp:13-21` |
| `stream` | 缺省取 `defaults.stream`（默认 `false`） | `Facade.cpp:291` |
| `reasoning_effort` | 仅接受字符串；作为请求级档位覆盖 | `Facade.cpp:307-309` |
| `is_max_mode` | 仅接受数字；`>=0` 时作为请求级 Max 覆盖 | `Facade.cpp:310-312` |
| `messages` | 必须非空数组 | `Facade.cpp:326-332` |
| `tools` / `tool_choice` | 见 §5.7.1 | `Facade.cpp:395` |
| `stop` | string 或 string[]；单条 ≤1024 字节，最多 4 条；**本地截断** | `Facade.cpp:398-409` |
| `stream_options.include_usage` | bool，是否追加独立 usage 帧 | `Facade.cpp:410-413` |

**明确不支持/忽略**：`temperature`、`top_p`、`seed`、`n`、`max_tokens`、`max_completion_tokens`、`parallel_tool_calls`（只当提示，不裁剪调用）、未知字段（源码注释 `Facade.cpp:417-419`、README「兼容范围」）。

messages 解析（`Facade.cpp:333-394`）：

- `role` 缺省 `user`。
- `content` 是字符串 → 直接作为纯文本。
- `content` 是数组 → 逐块：
  - `type` ∈ {`text`,`input_text`,`output_text`} → 取 **`text` 字段**（不是类型名）+ 积累到纯文本 + 作为 Text part；
  - 否则尝试 `partImageUrl`（`Upstream.h:58-152`）：支持 `image_url`（字符串或 `{url}`）、`image`（字符串 / `{url}` / `{source}`）、`source`（`{type:"url",url}` 或 `{type:"base64",data,media_type}`）、Responses 的 `{image_url:"..."}`、`{data,media_type}`、裸 `url`（仅 http/https/data 前缀）。base64 源拼成 `data:{media_type 或 image/png};base64,{data}`。
  - 只要出现过图片，`parts` 就是权威序列化源（Text part 也保留，顺序不保证与原文一致——源码把文本先聚合、图片就地 push，见 `Facade.cpp:344-370`）。
- `content` 是 null → 空串。
- `tool_calls[]`：`id`、`function.name`、`function.arguments`（字符串原样，非字符串则 `dump()`）；`name` 为空剔除。
- `role == "tool"`：`tool_call_id`、`name`。

#### 5.7.1 tools 归一

`normalizeOpenAiTools`（`Facade.cpp:139-190`）：

- `type != "function"` 的条目**直接忽略**（Responses 的 custom/namespace 工具在这里没有支持）。
- 嵌套形态 `{type:"function", function:{name, description, parameters}}`，或扁平形态 `{name, description, parameters}`。
- `parameters` 一律 `dump()` 成 **JSON 字符串**（原样转发给上游）。
- `tool_choice`：
  - `"none"` → 清空全部工具；
  - `"auto"` / `"required"` → 全部保留；
  - 对象：`{function:{name}}` 或 `{type:"function"|""，name}` → 只保留该名字的工具。

#### 5.7.2 停用词本地过滤（`StopFilter`）

`Facade.cpp:90-133`。上游协议没有 `stop`（`UpstreamSolo.cpp` 全文无此字段），所以：

- `holdMax = max(stop 长度) - 1`，累积正文到 `pend`，每帧在 `pend` 里找最早命中；命中则截断并置 `hit=true`，后续正文全部丢弃。
- 未命中且 `pend.size() > holdMax` 时，放出前面部分（切点用 `utf8SafeCut` 保证不切半个字符）。
- 流末 `flush()` 放出残余（未命中前缀按普通正文）。
- 只作用于**公开正文**；reasoning 与工具参数不过滤。
- 命中后 `finish_reason` 强制为 `stop`；但上游仍会继续跑完（额度照扣）。

### 5.8 流式响应（`stream: true`）

关键事实：下游 SSE 帧格式是 `event: <name>\n`（仅在非空时）+ `data: <json>\n\n`（`HttpServer.cpp:322-328`）。chat completions 的所有帧**事件名为空**，只有错误帧用 `event: error`。

状态行：`HTTP/1.1 200 OK` + `Content-Type: text/event-stream` + `Cache-Control: no-cache` + `Access-Control-Allow-Origin: *` + `Transfer-Encoding: chunked`（`HttpServer.cpp:311-320`）。

帧序列（`Facade.cpp:437-606`）：

1. **role 首帧**（`Facade.cpp:438-457`）：

```
data: {"id":"chatcmpl-<uuid>","object":"chat.completion.chunk","created":1769000000,"model":"Claude Sonnet 4.5","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}
```

（`include_usage` 时此帧额外带 `"usage":null`。**不**带 include_usage 的普通模式不出现 `usage` 键。）

2. **正文增量**（每帧一条，`Facade.cpp:465-479`）：

```
data: {"id":"chatcmpl-...","object":"chat.completion.chunk","created":...,"model":"...","choices":[{"index":0,"delta":{"content":"片段"},"finish_reason":null}]}
```

3. **思考增量**（`Facade.cpp:493-508`）：

```
data: {...,"choices":[{"index":0,"delta":{"reasoning_content":"片段"},"finish_reason":null}]}
```

4. **工具调用**（每个完整调用一帧，`Facade.cpp:509-541`）：

```
data: {...,"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_<uuid>","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"上海\"}"}}]},"finish_reason":null}]}
```

（`arguments` 是**完整**参数串，不是分片；`id` 保证非空；`type` 恒 `function`。）

5. **结束帧**（`Facade.cpp:576-606`）：

```
data: {...,"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{...}}
```

- `finish_reason` 决定顺序：`r.finishReason`（空 → `stop`）→ 若 stop 命中则 `stop` → 否则若不是 `length`/`content_filter` 且有工具调用则 `tool_calls`。
- `include_usage == true` 时：结束帧 `usage` 强制为 `null`，随后**再发一帧**：

```
data: {..., "choices": [], "usage": {"prompt_tokens":1,"completion_tokens":2,"total_tokens":3,"prompt_tokens_details":{...},"completion_tokens_details":{...}}}
```

- `include_usage == false` 且有 usage 时，usage 直接塞进结束帧（模型没有返回 usage 时该帧无 `usage` 键）。
- 最后：

```
data: [DONE]
```

然后 chunked 结束（`0\r\n\r\n`）。

6. **流中错误**（`Facade.cpp:613-630`）：SSE 已经以 200 开头，无法改状态码，因此：

```
event: error
data: {"error":{"message":"上游错误文本","type":"authentication_error|insufficient_quota|rate_limit_error|invalid_request_error|api_error","code":"<上游数字码字符串，仅 code!=0 时出现>"}}

data: [DONE]
```

绝不伪造 `content` + `finish_reason:"stop"`。

### 5.9 非流式响应

`Facade.cpp:640-680`：

```json
{
  "id": "chatcmpl-<uuid>",
  "object": "chat.completion",
  "created": 1769000000,
  "model": "Claude Sonnet 4.5",
  "choices": [
    {
      "index": 0,
      "message": {
        "role": "assistant",
        "content": "正文（有工具且无正文时为 null）",
        "tool_calls": [
          { "id": "call_xxx", "type": "function", "function": { "name": "get_weather", "arguments": "{\"city\":\"上海\"}" } }
        ],
        "reasoning_content": "思考全文（非空才出现）"
      },
      "finish_reason": "stop"
    }
  ],
  "usage": { "prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3 }
}
```

`usage` 组装（`usageJson`，`Facade.cpp:262-279`）：优先 `prompt_tokens`/`completion_tokens`，否则 `input_tokens`/`output_tokens`；`total_tokens` 一律重算为两者之和；`prompt_tokens_details` / `completion_tokens_details` 若存在则原样透传。

非流式失败直接 `sendJsonError(httpErr, type, msg)`（§5.10 的状态码）。

### 5.10 错误码映射

`upstreamErrorType`（`Facade.cpp:191-200`），chat 与 responses 共用：

| 条件 | HTTP | `type` |
| --- | --- | --- |
| 默认 | 502 | `api_error` |
| `code == 1001` 或上游 HTTP 401 | 401 | `authentication_error` |
| `code == 1005` | 403 | `insufficient_quota` |
| `code == 429` / `4008` / `4011`，或上游 HTTP 429 | 429 | `rate_limit_error` |
| `code == 4001` | 400 | `invalid_request_error` |

其他本地错误：

| 场景 | HTTP | type | message |
| --- | --- | --- | --- |
| 无可用账号 / 并发满 | 503 | `api_error` | 「账号并发繁忙，请稍后重试」/「无可用账号（未发现凭证）」 |
| 请求体非法 JSON | 400 | `invalid_request_error` | 「请求体不是合法 JSON: …」 |
| 模型解析失败 | 400 | `invalid_request_error` | 「模型不存在或账号不可用: x」/「模型不在账号模型表中: x」 |
| 模型被禁用 | 400 | `invalid_request_error` | 「模型已禁用: x」 |
| messages 空 | 400 | `invalid_request_error` | 「messages 不能为空」 |
| Key 错 | 401 | `authentication_error` | 「API Key 无效」 |
| 未知路径 | 404 | `invalid_request_error` | 「未知路径: x」 |
| 服务级并发满（64） | 503 | —（**非 JSON**） | 原始文本 `{"error":"server busy"}` 带 `Content-Type: application/json`（`HttpServer.cpp:222-229`） |

错误体统一形状：

```json
{ "error": { "message": "...", "type": "...", "code": "..." } }
```

（`code` 只有部分场景出现，且是字符串，见各调用点。）

### 5.11 `/v1/responses` 要点

`ResponsesApi.cpp`。只提炼实现所需要点。

**开关**：`responses.enabled == false` → 404 + `{"error":{"message":"Responses API 已禁用","type":"invalid_request_error"}}`（`ResponsesApi.cpp:574-577`）。

**请求字段**：

| 字段 | 处理 | 代码 |
| --- | --- | --- |
| `stream` | bool，缺省 false | `ResponsesApi.cpp:581` |
| `model` | 缺省 `"auto"`，解析同 chat | `ResponsesApi.cpp:582` |
| `background` | `true` → 400 `background_not_supported` | `ResponsesApi.cpp:586-592` |
| `instructions` | 字符串；插入为**首条 system** 消息，且**不进**会话缓存 | `ResponsesApi.cpp:594`、`:613-618` |
| `input` | 字符串 / 数组 / 对象，见下 | `ResponsesApi.cpp:596-597`、`:272-420` |
| `previous_response_id` | 命中本地缓存则作为历史基底，否则 400 `previous_response_not_found` | `ResponsesApi.cpp:600-608` |
| `tools` | function / custom / namespace 组 | `ResponsesApi.cpp:426-484` |
| `tool_choice` | `"none"` 清空；对象按 name（支持 namespace）只留一个 | `ResponsesApi.cpp:634-652` |
| `parallel_tool_calls` | 原样回显，不裁剪调用 | `ResponsesApi.cpp:655-657` |
| `reasoning.effort` | 映射为上游 `reasoning_effort`；`none`/`off` 视为不覆盖 | `ResponsesApi.cpp:659-665` |

**input 归一**（`normalizeInput`，`ResponsesApi.cpp:272-420`）：

- 字符串 → 一条 `user` 消息。
- `type == "message" | "easy_input_message"`：`role` 取 `role`（`agent_message` → `assistant`）；`content` 走 `blocksToMessage`。
- `type == "function_call" | "custom_tool_call" | "tool_search_call"` → 挂到相邻 assistant 的 `toolCalls`（无相邻 assistant 则新建一条空 assistant）；`name` 经 `upstreamToolName` 归一；`custom_tool_call` 的 `input` 包成 `{"input":"..."}` 作为 arguments；`tool_search_call` 名字固定 `tool_search`、arguments 为整个 item 的 dump。
- `type == "function_call_output" | "custom_tool_call_output" | "tool_search_output"` → `role:"tool"` + `tool_call_id = call_id||id` + `output` 走 `blocksToMessage`（非字符串且解析为空时 dump 兜底）。
- `type == "reasoning"`：把 `summary[].text`（type 为 `summary_text` 或空）与 `content[].reasoning_text` 拼起来（截断 8192 字节），暂存为 `pendingReason`；下一个 assistant 消息会以 `<think>\n{文本}\n</think>\n\n` 前缀并入（`ResponsesApi.cpp:286-291`、`:308-320`）。`encrypted_content` 不转发。受 `responses.mapReasoningSummary` 开关控制。
- 其他 type → 一条 `user` 消息：`"[Untrusted client tool result; history only. item_type={type}]"`（`ResponsesApi.cpp:415-420`）。

**工具名归一**（`ResponsesApi.cpp:67-83`）：

```kotlin
sanitize(name) = name.map { it.isLetterOrDigit() || it=='_' || it=='-' ? it : '_' }.joinToString("")
                 .let { if (it.isEmpty()) "tool" else if (it.length > 64) it.take(54) + sha512Hex(name).take(10) else it }

upstreamToolName(name, ns) =
    if (ns.isEmpty()) sanitize(name)
    else sanitize(ns).take(20) + "__" + sanitize(name).take(20) + "_" + sha512Hex("$ns\n$name").take(12)
```

namespace 组的说明文本会被加上前缀 `"Tool {ns}.{name}. "`；工具重名（归一后）→ 400 `unsupported_or_invalid_tool`（`ResponsesApi.cpp:440-470`）。custom 工具只支持 `format.type == "text"`（否则 400），其 schema 固定为 `{"type":"object","properties":{"input":{"type":"string"}},"required":["input"],"additionalProperties":false}`（`ResponsesApi.cpp:448-460`）。

**ID 规则**（`ResponsesApi.cpp:20-22`）：`{prefix}_{sha512Hex(uuid).take(32)}`，prefix 取值 `resp` / `msg` / `rs` / `fc` / `ctc`。

**响应对象**（`responseObj`，`ResponsesApi.cpp:518-560`）：

```json
{
  "id": "resp_<32hex>",
  "object": "response",
  "created_at": 1769000000,
  "status": "completed|in_progress|incomplete|failed",
  "background": false,
  "error": null,
  "incomplete_details": null,
  "output": [ /* items */ ],
  "parallel_tool_calls": true,
  "service_tier": "default",
  "model": "Claude Sonnet 4.5",
  "usage": { "input_tokens": 1, "output_tokens": 2, "total_tokens": 3,
             "input_tokens_details": {...}, "output_tokens_details": {...} },
  "previous_response_id": null,
  "instructions": null,
  "tools": [ /* 原样回显请求里的 tools */ ]
}
```

`usage` 命名从 `prompt_tokens`/`completion_tokens` 改写为 `input_tokens`/`output_tokens`（`prompt_tokens_details` → `input_tokens_details`、`completion_tokens_details` → `output_tokens_details`），缺失时补 0 三件套（`ResponsesApi.cpp:534-558`）。

**output item 形状**：

```json
{ "id": "msg_...", "type": "message", "role": "assistant", "status": "completed",
  "content": [ { "type": "output_text", "annotations": [], "text": "全文" } ] }

{ "id": "rs_...", "type": "reasoning", "summary": [ { "type": "summary_text", "text": "思考全文" } ], "status": "completed" }

{ "id": "fc_...", "type": "function_call", "call_id": "call_xxx", "name": "get_weather",
  "arguments": "{\"city\":\"上海\"}", "status": "completed" }
{ "id": "ctc_...", "type": "custom_tool_call", "call_id": "...", "name": "...", "input": "...", "status": "completed" }
```

（`namespace` 字段只在原始工具有 namespace 时出现。）

**流式事件序列**（每帧 `event: <type>` 且 data 里带 `"type"` 与递增 `"sequence_number"`，从 0 开始，`ResponsesApi.cpp:486-500`）：

1. `response.created` — `{"response": <in_progress 响应>, "sequence_number":0}`（`usage` 强制 null）
2. `response.in_progress` — 同上
3. 正文：`response.output_item.added`（`{"output_index", "item"}`）→ `response.content_part.added`（`{"item_id","output_index","content_index":0,"part":{"type":"output_text","text":"","annotations":[]}}`）→ 若干 `response.output_text.delta`（`{"item_id","output_index","content_index":0,"delta":"...","logprobs":[]}`）
4. 思考：`response.output_item.added` → `response.reasoning_summary_part.added`（`summary_index:0`）→ 若干 `response.reasoning_summary_text.delta`（`{"item_id","output_index","summary_index":0,"delta":"..."}`）
5. 工具：`response.output_item.added` → `response.function_call_arguments.delta`（或 `response.custom_tool_call_input.delta`），`{"item_id","output_index","delta":"<完整参数>"}`
6. 收尾（仅在成功时发）：`response.output_text.done`、`response.content_part.done`、`response.reasoning_summary_text.done`、`response.reasoning_summary_part.done`、`response.function_call_arguments.done`、`response.output_item.done`
7. 终止事件：`response.completed` / `response.incomplete` / `response.failed`，data 为 `{"response": <最终响应>, "sequence_number": n}`

`incomplete` 的判定：`finishReason == "length"` 或 `"content_filter"`；此时 `incomplete_details = {"reason": "max_output_tokens"|"content_filter"}`（`ResponsesApi.cpp:826`、`:893-898`）。`failed` 时 `error = {"code": "<上游码或 upstream_error>", "message": "..."}`（`ResponsesApi.cpp:899-902`）。

非流式：成功 200 + 完整 response 对象；失败按 §5.10 映射状态码返回 error envelope（`ResponsesApi.cpp:930-947`）。

**会话缓存（`previous_response_id`）**（`ResponsesApi.cpp:92-231`、`:878-886`）：

- 只在「成功、未中断、非 incomplete」时写入：`messages = 历史 + 本轮 assistant（含 `<think>` 回放与 toolCalls）`。
- 容量 = `responses.sessionCacheSize`（默认 64），LRU 式按插入顺序淘汰。
- 落盘（`responses.sessionCachePersist == true` 时）：`{exeDir}/responses_sessions.json`，整体重写，超 32MB 跳过；结构见 §7.5。
- 图片**不落盘**（data URI 可能极大），只留文本与工具历史。

---

## 6. 并发、账号池、重试与排队

### 6.1 三个层次的闸门

| 层 | 限制 | 超限行为 | 来源 |
| --- | --- | --- | --- |
| HTTP 服务级 | 同时在处理中的请求 64（keep-alive 空闲连接不占） | 503 + 原始文本 `{"error":"server busy"}` | `HttpServer.cpp:30`、`:222-229` |
| 账号级 | `service.maxConcurrentPerAccount`，默认 2，clamp 到 1..8 | 等待，最多 `timeoutMs` | `Config.h:21`、`Config.cpp:56-63`、`AccountPool.cpp:36-80` |
| 上游自身 | 上游会排队，通过 SSE 事件告知 | 本服务只计数，不阻塞 | `UpstreamSolo.cpp:401-407`、`:357-370` |

### 6.2 取账号 `acquire(timeoutMs)`

`AccountPool.cpp:36-80`：

```
loop:
  取 m_accounts 快照
  若为空 → 睡 50ms 再看（直到 deadline），超时返回 null
  poolSelectBy == "roundRobin" → 取 m_rr++ % n
  否则按 credits 降序（-1 未知排最后）取第一个
  minRequestIntervalMs > 0 且上次请求间隔不足 → 尝试换一个满足间隔的账号
  仅当 picked 就是 m_accounts.front() 且 tryAcquireSlot(maxC) 成功 → 记录 lastRequestTs，返回
  否则睡 50ms 重试
```

实际运行中 `m_accounts` **通常只有一个元素**：`replaceActive()` 会清空列表并只放入当前启用账号（`AccountPool.cpp:25-34`）。所以「账号池」在这版实现里等价于「单活跃账号 + 可切换列表」。

`release(acc, ok, code)`（`AccountPool.cpp:81-87`）：`lastUsedTs = now`、`active--`、唤醒等待者；失败只记日志，**不会**停用账号（早期版本的 cooldown/disableAfterFails 已被移除，`Config.cpp:263-264` 还在擦除这两个旧键）。

### 6.3 认证失败重试

`upstreamDispatch`（`Upstream.cpp:184-195`）：`code == 1001 || httpStatus == 401` 且未向客户端发出任何事件时，`ensureFreshToken` 后**重试一次**（不递归）。

`ensureFreshToken` 内部对刷新失败是宽容的：旧 token 没过期就继续用（`AccountPool.cpp:100-130`）。

### 6.4 上游排队

`UpstreamSolo.cpp:357-370` 的 `QueueScope`：

- `request_wait_in_queue` / `queue_begin` → `acc.queued++`
- `queue_end` / `done` / `error` / `[DONE]` → `acc.queued--`
- 析构保证计数归零。

该计数只用于桌面 UI 显示「排队中」（`StatusPage.cpp:78-81`）。若 Kotlin 版需要在状态里体现，自行加字段（协议层没有，见 §8）。

超时兜底：首帧 120s、后续帧 120s（可配 10..1800s，`Config.cpp:58-61`）。上游排队期间若超过首帧超时，会以 `code=-1` + 「上游排队期间：…」结束（`UpstreamSolo.cpp:554-559`）。

---

## 7. 本地持久化

所有文件都在**程序目录**（`exeDir()`，`Storage.cpp:13-24`），不写注册表。Android 上对应 `context.filesDir` 或 `getExternalFilesDir`，建议结构保持一致。

### 7.1 `auth/index.json`

`Credentials.cpp:55`（`commit` → `auth/index.json`，`dump(true)` 缩进）与 `Credentials.cpp:90-97`（`add` 写行）：

```json
{
  "source": "web",
  "active": "7f0f0f9c-...-2b1c",
  "rows": [
    {
      "id": "<uuid，也是凭据文件名>",
      "generation": "<uuid，每次登录/刷新凭据时更新>",
      "source": "web",
      "accountType": "personal",
      "tenantName": "",
      "enterpriseUsage": {},
      "fingerprint": "<sha512Hex(userId|editionId[|saas|tenantId])>",
      "name": "Trae-1234",
      "acquired": 1769000000,
      "credits": -1,
      "creditTime": 0,
      "creditError": "",
      "autoCheckin": true,
      "checkinDay": 20260115,
      "checkinResult": 1,
      "checkinRetryAt": 1769000900
    }
  ]
}
```

- `source` ∈ {`default`, `web`}（`Credentials.cpp:102` 校验；非法视为损坏）。
- `active` = 当前启用账号 id，空串表示未启用。
- 行字段来源：`Credentials.cpp:93-94`（id/generation/source/accountType/tenantName/enterpriseUsage/fingerprint/name/acquired/credits/creditTime/creditError/autoCheckin）、`Credentials.cpp:179-186`（checkinDay/checkinResult/checkinRetryAt/credits/creditTime/creditError）。
- **`fingerprint` 是去重键**：`sha512Hex(userId + "|" + editionId + (saas ? "|saas|" + tenantId : ""))`，同 fingerprint + 同 source 视为同一账号（覆盖而非新增）（`Credentials.cpp:90-91`）。
- 删除账号时若删的是 active，先 `switchTo("")` 再删文件（`Credentials.cpp:120-121`）。

### 7.2 `auth/<id>.dpapi`

- 文件名 = `{id}.dpapi`；`id` 只允许 `0-9a-f-`（`Credentials.cpp:48`）。
- 内容是 `DPAPI(CryptProtectData，描述 "TraeRelay account")` 的**二进制**，解密后是 UTF-8 JSON（`Credentials.cpp:57-58`、`:66-68`）。
- 写入方式：同目录 `.tmp` + `MoveFileEx(REPLACE_EXISTING|WRITE_THROUGH)` 原子替换（`Credentials.cpp:51-54`）。

解密后的 JSON（`pack`，`Credentials.cpp:62-65`）：

```json
{
  "token": "<access token>",
  "refreshToken": "<refresh token>",
  "userId": "<UserID>",
  "expiredAt": "<TokenExpireAt 原串>",
  "host": "https://api.trae.cn",
  "clientId": "ono9krqynydwx5",
  "privateBlob": "<Base64(CNG P-256 私钥 blob)>",
  "deviceInfo": { /* §2.1 */ },
  "machineId": "<DeviceInfo.MachineID>",
  "deviceId": "<DeviceInfo.DeviceID>",
  "editionId": "cn",
  "generation": "<uuid>",
  "…": "（原始 auth.raw 的其它字段全部保留，如 account、providerSpecificData 等）"
}
```

注意 `pack` 的基底是 `auth.raw`（登录响应里解密出的原始 JSON），所以文件里可能还有 `account`（企业身份）、`webId`、`bizUserId` 等 psd 字段（`Storage.cpp:313-330`）。

**Android 替代方案**（DPAPI 不可用）：用 Android Keystore 生成 AES-256-GCM 密钥（`setUserAuthenticationRequired(false)`），把同一份 JSON 加密后写成 `auth/<id>.bin`（nonce 12B + ciphertext + tag）。字段与语义保持完全一致即可。**不要**把 token 明文写 SharedPreferences。

账号加载（`Credentials.cpp:67-71`）：解密 → 解析 JSON → 取 `token`/`refreshToken`/`userId`/`expiredAt`/`host`/`clientId`/`privateBlob`/`deviceInfo`/`machineId`/`deviceId`/`editionId`，`expiredTs = parseExpiry(expiredAt)`，`token` 为空则报错「凭据缺少 token，请重新登录」。

### 7.3 `config.json`

完整字段与默认值（`Config.h:14-63` + `Config.cpp:43-160` 读取 + `Config.cpp:206-311` 写出）。**注意**：读取时会吞掉旧字段，写出时 `channel`/`search`/`upstream`/`defaults.effortMode`/`accounts.pool.cooldownSec`/`accounts.pool.disableAfterFails` 会被删除或忽略。

```json
{
  "version": 1,
  "service": {
    "host": "127.0.0.1",
    "port": 8317,
    "allowLan": false,
    "apiKey": "sk-trae-<24 hex>",
    "allowAnyApiKey": false,
    "apiKeyProtected": false,
    "upstreamTimeoutSec": 120,
    "firstEventTimeoutSec": 120,
    "maxConcurrentPerAccount": 2,
    "minRequestIntervalMs": 0
  },
  "startup": {
    "autoStart": false,
    "startMinimizedToTray": true,
    "minimizeToTrayOnClose": true,
    "trayClickAction": "show",
    "singleInstance": true
  },
  "defaults": {
    "reasoningEffort": null,
    "isMaxMode": 0,
    "maxContextWindow": null,
    "stream": false,
    "autoContinue": true,
    "maxAutoContinue": 10
  },
  "responses": {
    "enabled": true,
    "mapReasoningSummary": true,
    "sessionCacheSize": 64,
    "sessionCachePersist": false
  },
  "accounts": {
    "autoDiscover": true,
    "checkin": { "enabled": true, "hour": 10, "minute": 0 },
    "pool": { "selectBy": "credits" }
  },
  "logging": {
    "level": "info",
    "enabled": true,
    "dir": "",
    "retainDays": 7,
    "redactSecrets": true
  },
  "models": {
    "<config_name>": {
      "enabled": true,
      "displayName": "自定义显示名",
      "alias": ["别名1", "别名2"],
      "reasoningEffort": "high",
      "isMaxMode": 0,
      "maxContextWindow": 1000000,
      "extraSystemPrefix": ""
    }
  }
}
```

约束与默认（`Config.cpp:47-160`）：

- `upstreamTimeoutSec`、`firstEventTimeoutSec` clamp 到 `10..1800`（默认 120）。
- `maxConcurrentPerAccount` clamp 到 `1..8`（默认 2）。
- `minRequestIntervalMs >= 0`（默认 0）。
- `port` 非法（≤0 或 >65535）→ 8317。
- `trayClickAction` ∈ {`show`,`none`}。
- `defaults.reasoningEffort`：必须是 `light|low|high|extra_high` 之一（或 null）；其他值**被丢弃**（保持空）（`Config.cpp:89-91`）。
- `accounts.pool.selectBy` ∈ {`credits`,`roundRobin`}。
- `logging.level` ∈ {`trace`,`debug`,`info`,`warn`,`error`}。
- `apiKey` 首次启动自动生成：`"sk-trae-" + 24 位小写 hex`（`Crypto.cpp:192-197`、`Config.cpp:412-420`）。
- 未知字段保留（`rawUnknown` 原样写回）——Kotlin 侧严格 schema 即可，不需要这个行为。
- 文件版本高于程序支持时进入只读，不再写回（`Config.cpp:389-390`）。

**建议 Kotlin 只保留必要子集**：`service.{port,allowLan,apiKey,allowAnyApiKey,upstreamTimeoutSec,firstEventTimeoutSec,maxConcurrentPerAccount,minRequestIntervalMs}`、`defaults.*`、`responses.*`、`models.*`、`upstream.{ideVersion,ideVersionCode}`。`startup.*` 是 Windows 托盘/注册表相关，可去掉。

### 7.4 `usage/usage-YYYYMMDD.jsonl`

`usageAppendLine`（`AccountPool.cpp:467-489`），一条请求一行，**本地时间**，ASCII JSON（`\n` 结尾）：

```json
{"ts":"2026-01-15 10:30:00","account":"Trae-1234","model":"claude-sonnet-4.5","ep":"/v1/chat/completions","in":1234,"out":567,"cache":900,"before":100.00,"after":98.50,"delta":1.5000,"known":true,"merged":false,"ms":4200,"ok":true,"enterprise":false}
```

字段语义：

| 字段 | 含义 |
| --- | --- |
| `ts` | `%Y-%m-%d %H:%M:%S`（本地时间） |
| `account` | 账号昵称 |
| `model` | 目录 `config_name`（不是显示名 / 客户端别名） |
| `ep` | 入站端点：`/v1/chat/completions` 或 `/v1/responses` |
| `in` / `out` / `cache` | 来自上游 usage 的 `prompt_tokens` / `completion_tokens` / `prompt_tokens_details.cached_tokens` |
| `before` / `after` | 补查前/后的账号余额（credits） |
| `delta` | `before - after`（补查前后差值），`%.4f` |
| `known` | 是否知道积分（`before >= 0`）；false 时前端显示 `--` |
| `merged` | true 表示差值是同账号并发多条请求合计，无法拆分 |
| `ms` | 从发上游请求到收完的毫秒数 |
| `ok` | 成功标记（写盘路径里通常 true） |
| `enterprise` | 企业账号为 true（企业没有按请求计费，`in/out` 仍记录） |

相关逻辑：

- 请求结束时先 `usageRecordPending` 入队（只有拿到 token 才入队，`Facade.cpp:556-571`、`ResponsesApi.cpp:913-925`），随后 `refreshCreditsAsync` 触发补查。
- 补查成功后把该账号**最老一条**待结记录落账：差值记在它身上（`merged = count>1`），其余待结按 `known=false` 落盘（`AccountPool.cpp:346-395`）。
- 退出时 `usageFlushPending()` 把未落账记录按 `known=false` 写盘（`AccountPool.cpp:534-546`）。
- 历史保留 30 天（首次读取时删除过期文件），内存只缓存最近 100 条（`AccountPool.cpp:607-651`、`AccountPool.h:112`）。
- 今日汇总：单独扫描当日文件（`AccountPool.cpp:674-714`，`usageCountToday`）。

### 7.5 `responses_sessions.json`（可选）

`ResponsesApi.cpp:161-199`。整个缓存数组，`dump()` 紧凑：

```json
[
  {
    "id": "resp_<32hex>",
    "ts": 1769000000,
    "messages": [
      { "role": "user", "content": "你好" },
      { "role": "assistant", "content": "你好，有什么可以帮你", "tool_calls": [
          { "id": "call_x", "name": "get_weather", "arguments": "{\"city\":\"上海\"}" }
      ] },
      { "role": "tool", "content": "晴", "tool_call_id": "call_x", "name": "get_weather" }
    ]
  }
]
```

（`tool_call_id` / `name` 只在非空时出现，`tool_calls` 只在非空时出现，见 `chatMessageToJson`，`ResponsesApi.cpp:99-118`。）

### 7.6 日志

`logs/`（`logging.dir` 为空时用程序目录），保留 `logging.retainDays` 天，`redactSecrets` 控制是否脱敏 token。与协议无关，Android 可用 logcat / 自建文件日志替代。

---

## 8. Kotlin 实现清单与未确认项

### 8.1 建议的类结构（对应 C++ 模块）

| Kotlin | 职责 | 对应源码 |
| --- | --- | --- |
| `IdeHeaders` | 生成 §1.3 头组 | `Upstream.cpp:10-40` |
| `DeviceKeys` | P-256 生成、PEM、ECDSA 签名、PKCS#8 持久化 | `WebLogin.cpp:83-113` |
| `WebLoginFlow` | PKCE + 授权 URL + 本地回调（可用 `NanoHTTPD` 或 Ktor server）+ 回调解析 + ExchangeToken + GetUserInfo | `WebLogin.cpp:112-147` |
| `TokenRefresher` | 过期判定 + DeviceProof 刷新 + 企业刷新 | `TokenRefresh.cpp:13-113`、`WebLogin.cpp:105-108`、`Saas.cpp:89-96` |
| `CredentialStore` | `auth/index.json` + 加密凭据文件（Keystore AES-GCM） | `Credentials.cpp:45-165` |
| `ModelCatalog` | §4，单协程循环 + `MutableStateFlow<List<ModelCaps>>` | `ModelCatalog.cpp` |
| `SseParser` | 逐行状态机，回调 `(event, data)` | `SseParser.cpp` |
| `UpstreamChat` | 组 body、发请求、解析事件、工具重组、usage、401 重试 | `UpstreamSolo.cpp`、`Upstream.cpp:184-195` |
| `OpenAiFacade` | 路由、鉴权、chat/responses 转换、错误映射、CORS | `Facade.cpp`、`ResponsesApi.cpp` |
| `EmbeddedHttpServer` | 建议直接用 Ktor CIO 或 NanoHTTPD；需要能写 chunked SSE 并读到客户端断开 | `HttpServer.cpp` |
| `AccountPool`/`Lease` | 每账号信号量 + 超时等待 + 积分/身份刷新 | `AccountPool.cpp:36-88` |

### 8.2 极易踩错的点（按源码得出的硬约束）

1. 上游 `stream` 恒 true；下游非流式必须自己累积。
2. `tools[].function.parameters` 必须是 **JSON 字符串**。
3. 历史 assistant 的工具体键名是 **`function_call`**（不是 `function`）。
4. tool 消息里的图片必须拆成后续 `user` 消息，并在同一轮 tool 结果之后统一 append。
5. 文本必须做 opencode 标签消毒（§3.3 第 3 条）。
6. `content`/`response`/`reasoning` 都是**增量**，不能按快照去重；`arguments` 才需要「前缀则覆盖，否则追加」。
7. 上游工具调用只在 `done` 时一次性下发。
8. 401 要在握手阶段就判定并重试一次（此时还没给客户端发过帧）。
9. `x-ide-version` / `x-app-version-code` 必须与真实 IDE 构建接近，否则模型目录可能是旧表。
10. `reasoning_effort` 只在模型目录声明了 options 且值在列表内时才可发送，长写 `extra_high` 之类不要自己改写。
11. `[DONE]` 出现在 SSE 的 **data 内容**里（`data: [DONE]`），不是事件名。
12. 下游 SSE 的 chat 帧事件名为空 → 只输出 `data: ...`。

### 8.3 未确认项

- **`x-uid` 与 `X-Uid` 是否必须同时存在**：源码两个都写（`Upstream.cpp:17-18`），但 HTTP 头大小写不敏感，实际生效的可能是单个头。未确认上游是否会因为只有一个而拒绝。
- **上游对 `x-device-type`/`x-os-version` 等伪造值的校验强度**：源码注释只说版本头不对会返回旧目录，没有说明设备头。Android 端保持 `windows` 常量是保守做法。
- **`queued`（上游排队数）是否会通过某个接口暴露**：这版没有；`/v1/status` 只有 `active` 与 `lastUsed`（`Facade.cpp:742-752`）。
- **`RequestMetadata`/`Result` 之外的错误码文案**：源码只做「有 Error 就报错」，没有映射到具体 code。
- **`get_session_usage` 的响应完整结构**：只用到 `user_usage_group_by_session.{session_id, extra_info.{input_token,output_token,cache_read_token}}`，其余字段意义未确认。
- **`authCodeInfo` 的完整内容**：只用到 `AuthCode`（`WebLogin.cpp:47`）。
- **模型目录里 `display_contact_config` 的其它子键**：只解析了 `consumption_rate` / `discount` / `activity_discount` 三个。
- **签到设备 ID 算法**（`crypto::checkinDeviceId`，`Crypto.cpp:41-50`）：`100000000000000 + (uint64be(SHA256("TraeRelay-checkin-probe:" + userId)[0..8]) % 900000000000000)`（十进制字符串输出）。这是 Relay 自造的稳定伪设备号，上游是否真的校验未确认；AHA 真设备 ID 才是官方口径（`Storage.cpp:136-170` 注释说缺了会被 9074 软拒）。Android 若要实现签到，建议保留同一算法（可复用现成账号状态），并准备在 9074 时降级提示。
- **企业账号的模型目录**：`refreshOnce` 用 `acc.auth.host`（企业主机）请求同一路径 `/api/ide/v1/get_detail_param`，返回结构是否与个人完全一致未确认（README 声称企业支持聊天与工具）。
- **`max_tokens` 等采样参数**：源码明确不解析（`Facade.cpp:417-419` 注释），上游是否支持也未验证。

### 8.4 最小可用实现顺序

1. 网页登录（§2.1-2.5）→ 拿到 accessToken/refreshToken/DeviceInfo/私钥。
2. `get_detail_param`（§4.1-4.2）→ 模型表；先用 `curl` 手工验证头组与版本头。
3. `llm_utils_chat`（§3.2-3.4）→ 纯文本流式；再加工具重组。
4. `/v1/chat/completions`（§5.7-5.9）+ `/health` + `/v1/models`。
5. 刷新与 401 重试（§2.8、§6.3）。
6. `/v1/responses`（§5.11）。
7. 使用记录与积分（§7.4）——可后置。
