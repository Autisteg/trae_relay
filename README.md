# Trae Relay（Android 版）

把手机上的 Trae 账号变成 **OpenAI 兼容的本地 API**。移植自 Windows 原生项目
[Trae-Relay](https://github.com/Santonin205/Trae-Relay)（C++/Win32），这里是 Android 原生 Kotlin 重写。

> 本项目由 AI 辅助（vibe coding）完成：需求由用户提出，代码、协议核对、构建与验证由 AI 智能体直接完成。

应用内启动一个前台服务，在本机监听 `http://127.0.0.1:8317/v1`，任何 OpenAI 客户端
（ChatBox、NextChat、LobeChat、各种 SDK）都能直接连。账号通过 App 内 WebView 的
Trae 官方网页登录获得，不需要在手机上安装 Trae。

## 已实现

- 网页登录（PKCE + 本地回调 + AuthCode → ExchangeToken + GetUserInfo）
- 设备密钥（ECDSA P-256）与 DeviceProof 签名，支持 RefreshToken 自动续期
- 模型目录拉取（`/api/ide/v1/get_detail_param`，`chat_v3` + `solo_agent` 两份合并）
- `GET /health`、`GET /v1/models`、`GET /v1/status`、`POST /v1/chat/completions`
- 流式 SSE 与一次性响应、`reasoning_content`、函数工具（`tool_calls`）、图片输入
- 思考档位（`reasoning_effort`）、Max 模式（`is_max_mode`）
- 每请求鉴权（`Authorization: Bearer` / `X-API-Key`）、CORS 预检
- 前台服务 + WakeLock，退到后台也可继续提供接口
- 后台保活：前台服务声明 `dataSync|mediaPlayback`，并循环播放 8kHz 静音（音量为 0，不申请音频焦点）。
  这是为了避开 ColorOS / MIUI 的「即时冻结」策略——实测息屏 70 秒后仍能正常返回流式响应
- 允许局域网访问、端口可改、日志面板

## 请求设备（对齐 Windows 版 v0.22 / v0.23）

请求头里的 `x-device-id` 必须是上游注册的设备号：**纯数字、非全零、长度不超过 20**。
旧实现会把 UUID 或机器编号当作设备 ID 发出，上游会拒绝或返回旧目录。

- 登录时与启动加载时都会准备请求设备：优先复用已保存且已激活的资料，缺失时向
  `log.snssdk.com` 注册并激活，随后加密落盘。
- 逻辑设备按账号固定（由 edition + userId 派生 pcUuid / mac），同一账号重新登录仍复用同一份资料。
- 注册或激活失败时**停止启用该账号**，不会发送伪造的设备 ID。
- 请求头不再用机器码回退设备 ID；IDE 请求统一带 `User-Agent: TraeClient/TTNet`。
- 账号原有的 OAuth 登录资料与续期设备资料保持不变，二者互相独立。

## 与 Windows 版的差异

- 没有 `/v1/responses`（Android 版暂不实现，调用返回 404 并提示用 chat completions）
- 不支持企业 SaaS 账号、托盘、开机自启动、使用记录报表
- 支持每日签到（个人账号）与积分查询，见下方「签到与积分」
- 支持模型计费倍率展示（消费倍率 \/ 会员价 \/ 活动价 \/ 闲时窗口）
- 账号凭据用 Android Keystore AES-GCM 加密保存，不再是 Windows DPAPI
- 不读取本机 Trae 安装目录（Android 上没有该数据源）

## 签到与积分

账号区块提供两个入口，都走个人账号接口（企业 SaaS 不支持，会直接提示）：

| 按钮 | 上游接口 | 行为 |
| --- | --- | --- |
| 立即签到领积分 | `POST /trae/api/v2/ug/checkin_credits/status` 再 `claim` | 先查状态，未签才领取；已签到显示「今日已签到」，不重复领取 |
| 刷新积分 | `POST /trae/api/v2/pay/ide_user_ent_usage` | 取**剩余**积分：`usage_summary.remaining_amount`/`available_amount`，否则 `total_amount - consumed_amount`，再退回 `credits_remain_info.ide_credits`，最后汇总权益包 `credits_limit - credits_amount` |

签到请求体为 `{"req_source":1}`，设备号写在 `x-device-id` 头，算法与 Windows 版一致：
`100000000000000 + (SHA256("TraeRelay-checkin-probe:" + userId)[0..8] % 900000000000000)`。
签到成功后会用签到前后的总量差显示「获得 N 积分」；如果请求超时，只回查状态确认，不盲目重放 claim。
上游若返回 9095（设备校验），会明确提示可能要求真实设备号，而不是假装成功。

## 模型倍率

「查看模型倍率」会逐条列出模型的计费倍率，数据来自模型目录的 `display_contact_config`：

- 基础倍率 `consumption_rate.data.rate`
- 会员全天价 `discount.data.consumption_rate`（Free 用户会额外提示会员价）
- 活动价 `activity_discount.data.current.consumption_rate`，原价取 `before_consumption_rate`
- 闲时折扣 `off_peak.time_windows`，按北京时间判断是否在窗口内
- 会员身份来自 `ide_user_pay_status` 的 `user_pay_identity`（-1 未知按非会员保守处理）

生效算法与 Windows 版 `modelRateView` 一致。`/v1/models` 同时输出 `multiplier`、`rate_label`、`rate_base`、
`rate_member`、`rate_activity`、`rate_tag`，方便客户端直接展示。上游没给倍率时显示「倍率：上游未提供」，不做任何猜测。

## 构建

需要 JDK 17+、Android SDK 34。

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties
gradle assembleRelease          # 或 ./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`。

签名固定在 `ci/release.keystore`（storePassword / keyAlias / keyPassword 均为 `traerelay`），
所以后续版本可以覆盖安装。**这个 keystore 是公开的，只适合自用，不要拿去上架。**

## 使用

1. 安装 APK，打开应用。
2. 点「网页登录」，在弹出的 Trae 授权页完成登录（验证码 / 扫码都可以），成功后自动返回。
3. 点「启动服务」。
4. 客户端填：

| 配置项 | 值 |
| --- | --- |
| Base URL | `http://127.0.0.1:8317/v1` |
| API Key | 应用首页显示的本地密钥 |
| 模型 | `/v1/models` 返回的 `id` |

其他设备访问：开启「允许局域网访问」，用 `http://<手机局域网 IP>:8317/v1`。

## 兼容范围

支持文本、多轮、图片、工具调用、SSE、`reasoning_content`、`is_max_mode`、`reasoning_effort`。

忽略（与上游一致，不保证语义）：`temperature`、`top_p`、`seed`、`n`、`max_tokens`、
`max_completion_tokens`、`stop`、严格 JSON Schema、`/v1/responses`。

## 已知风险

- Trae 没有 Android 客户端，登录伪装成 Windows IDE（`x-device-type: windows` 等头），
  上游若加强设备校验，需要同步调整 `Upstream.kt`。
- `x-ide-version` / `x-app-version-code` 默认 `3.3.102` / `20260916`；版本过旧时模型目录
  可能是旧表，需要在代码或配置里更新。
- 服务只提供 HTTP，没有 TLS；只在可信网络内监听。
- 仅供个人学习与自用，请遵守 Trae 的服务条款。

## 已在真机验证

设备为 Android 16（SDK 36），实测通过：

| 项目 | 结果 |
| --- | --- |
| 网页登录（WebView + PKCE） | 成功，账号昵称 `Trae-xxxx`，凭据 AES-GCM 加密落盘 |
| 模型目录 | 20 个模型（Doubao-Seed / GLM 等） |
| `GET /health` | `{"status":"ok",...}` |
| `POST /v1/chat/completions`（非流式） | 正常，含 `reasoning_content` 与 `usage` |
| 同上（`stream: true`） | chunked SSE 逐帧，`finish_reason` + `usage` + `[DONE]` 完整 |
| 函数工具 | 正确返回 `tool_calls` 与 `finish_reason: "tool_calls"` |
| 后台 / 息屏 | Home 40 秒、息屏 70 秒后仍可对话 |

ColorOS 用户额外建议：打开应用里的「系统后台设置」，在耗电管理里选择「允许后台活动」。
