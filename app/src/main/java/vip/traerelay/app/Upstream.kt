package vip.traerelay.app

import org.json.JSONArray
import org.json.JSONObject

data class Part(val text: String? = null, val imageUrl: String? = null)
data class ToolCallOut(var id: String = "", var name: String = "", var args: String = "")
data class Msg(
    var role: String = "user",
    var text: String = "",
    var parts: List<Part> = emptyList(),
    var toolCalls: List<ToolCallOut> = emptyList(),
    var toolCallId: String = "",
    var toolName: String = ""
)
data class ToolDef(val name: String, val description: String, val parameters: String)
data class ChatReq(
    val model: ModelCaps,
    val messages: List<Msg>,
    val tools: List<ToolDef>,
    val effort: String,
    val maxMode: Boolean
)

data class UpEvent(
    val type: Type,
    val text: String = "",
    val code: Int = 0,
    val toolIndex: Int = -1,
    val toolId: String = "",
    val toolName: String = "",
    val toolArgs: String = "",
    val finishReason: String = "",
    val model: String = ""
) {
    enum class Type { TEXT, REASON, TOOL, FINISH, ERROR, META }
}

data class UpResult(
    val ok: Boolean,
    val clientAborted: Boolean = false,
    val error: String = "",
    val code: Int = 0,
    val httpStatus: Int = 0,
    val finishReason: String = "",
    val usage: JSONObject? = null
)

object Upstream {
    const val SOLO_HOST = "https://trae-api-cn.mchost.guru"
    const val API_HOST = "https://api.trae.cn"
    const val EXCHANGE_PATH = "/trae/api/v3/oauth/ExchangeToken"
    private const val APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"

    fun ideHeaders(a: Account, cfg: Config, sse: Boolean): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["Content-Type"] = "application/json"
        // IDE 接口按客户端标识校验请求；通用 HTTP 层继续使用程序自身的 UA。
        map["User-Agent"] = "TraeClient/TTNet"
        map["Authorization"] = "Cloud-IDE-JWT " + a.accessToken
        map["X-Cloudide-Token"] = a.accessToken
        map["X-Ide-Token"] = a.accessToken
        map["X-Uid"] = a.userId
        map["x-uid"] = a.userId
        map["x-app-id"] = APP_ID
        map["x-app-version"] = "default"
        map["x-app-version-code"] = cfg.ideVersionCode
        // v0.23：不再用机器码回退设备 ID，避免把机器编号当成设备 ID 发送。
        map["x-device-id"] = a.deviceId
        map["x-machine-id"] = a.machineId.ifBlank { "0" }
        map["x-request-id"] = Crypto.uuid()
        map["x-ide-version"] = cfg.ideVersion
        map["x-ide-version-code"] = cfg.ideVersionCode
        map["x-ide-version-type"] = "stable"
        map["x-device-cpu"] = "AMD"
        map["x-device-brand"] = "83DG"
        map["x-device-type"] = "windows"
        map["x-os-version"] = "Windows 11 Pro"
        map["x-system-type"] = "Windows"
        map["Accept"] = if (sse) "text/event-stream" else "application/json"
        map["Connection"] = "keep-alive"
        return map
    }

    private fun plainHeaders(token: String = ""): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "x-cloudide-token" to token
    )

    // ---------------- 登录 / 刷新 ----------------

    fun deriveProof(a: Account, privateKeyB64: String, refreshToken: String): JSONObject {
        val stamp = System.currentTimeMillis() / 1000
        val nonce = Crypto.uuidNoDash()
        val clientId = a.clientId.ifBlank { Device.CLIENT_ID }
        val content = "POST\n$EXCHANGE_PATH\n$clientId\n$refreshToken\n$stamp\n$nonce"
        val signature = Crypto.sign(privateKeyB64, content)
        return JSONObject().apply {
            put("Signature", signature)
            put("Timestamp", stamp)
            put("Nonce", nonce)
        }
    }

    fun exchangeWithAuthCode(
        cfg: Config, clientId: String, authCode: String, verifier: String, deviceInfo: JSONObject
    ): JSONObject? {
        val body = JSONObject().apply {
            put("ClientID", clientId)
            put("AuthCode", authCode)
            put("CodeVerifier", verifier)
            put("DeviceInfo", deviceInfo)
            put("IDEVersion", cfg.ideVersion.ifBlank { "3.4.0" })
        }
        val r = Http.post(API_HOST + EXCHANGE_PATH, plainHeaders(), body.toString(), 30000)
        return unwrap(r, "登录")
    }

    fun refresh(a: Account, cfg: Config): Boolean {
        if (a.refreshToken.isBlank() || a.privateKey.isBlank()) return false
        val deviceInfo = try {
            JSONObject(a.deviceInfo)
        } catch (e: Throwable) {
            null
        } ?: return false
        val body = JSONObject().apply {
            put("ClientID", a.clientId.ifBlank { Device.CLIENT_ID })
            put("ClientSecret", "")
            put("RefreshToken", a.refreshToken)
            put("DeviceInfo", deviceInfo)
            put("DeviceProof", deriveProof(a, a.privateKey, a.refreshToken))
            put("IDEVersion", cfg.ideVersion.ifBlank { "3.4.0" })
        }
        val r = Http.post(API_HOST + EXCHANGE_PATH, plainHeaders(a.accessToken), body.toString(), 30000)
        val result = unwrap(r, "刷新令牌") ?: return false
        val token = result.optString("Token")
        if (token.isBlank()) {
            Logs.add("刷新令牌失败：未返回 Token")
            return false
        }
        a.accessToken = token
        result.optString("RefreshToken").takeIf { it.isNotBlank() }?.let { a.refreshToken = it }
        val exp = result.opt("TokenExpireAt")
        a.expiredTs = when (exp) {
            is Number -> Device.parseExpiry(exp.toString())
            is String -> Device.parseExpiry(exp)
            else -> 0
        }
        Store.saveAccount(a)
        Logs.add("令牌已刷新，有效期至 ${if (a.expiredTs > 0) a.expiredTs else 0}")
        return true
    }

    private fun unwrap(r: Resp, what: String): JSONObject? {
        if (r.code !in 200..299) {
            Logs.add("$what 失败：HTTP ${r.code} ${r.body.take(300)}")
            return null
        }
        val root = try {
            JSONObject(r.body)
        } catch (e: Throwable) {
            Logs.add("$what 失败：响应不是 JSON")
            return null
        }
        val meta = root.optJSONObject("ResponseMetadata")?.opt("Error") ?: root.opt("Error")
        if (meta != null && meta != JSONObject.NULL) {
            Logs.add("$what 被服务器拒绝：${meta.toString().take(300)}")
            return null
        }
        return root.optJSONObject("Result") ?: root.optJSONObject("Data") ?: root
    }

    fun ensureFresh(a: Account, cfg: Config): Boolean {
        if (!Device.needsRefresh(a)) return true
        return refresh(a, cfg)
    }

    // ---------------- 模型目录 ----------------

    fun fetchCatalog(a: Account, cfg: Config): List<ModelCaps> {
        val merged = LinkedHashMap<String, ModelCaps>()
        var anyOk = false
        for (fn in listOf("chat_v3", "solo_agent")) {
            val body = JSONObject().apply {
                put("function", fn)
                put("config_names", JSONObject.NULL)
                put("need_prompt", false)
                put("current_config_info", JSONObject.NULL)
                put("poly_prompt", true)
                put("mode_type", JSONObject.NULL)
                put("agent_type", JSONObject.NULL)
            }
            val r = Http.post(
                SOLO_HOST + "/api/ide/v1/get_detail_param",
                ideHeaders(a, cfg, sse = false), body.toString(), 30000
            )
            if (r.code !in 200..299) {
                Logs.add("模型目录($fn) HTTP ${r.code}")
                continue
            }
            val root = try {
                JSONObject(r.body)
            } catch (e: Throwable) {
                Logs.add("模型目录($fn) 不是合法 JSON")
                continue
            }
            val part = Catalog.parse(root, fn)
            if (part.isEmpty()) {
                Logs.add("模型目录($fn) 为空")
                continue
            }
            anyOk = true
            for (c in part) {
                val key = c.configName.lowercase()
                val old = merged[key]
                if (old == null) merged[key] = c else merged[key] = mergeCaps(old, c)
            }
        }
        if (!anyOk) throw IllegalStateException("模型表获取失败（账号未登录或上游不可达）")
        val list = merged.values.toList()
        if (list.isEmpty()) throw IllegalStateException("模型表为空（账号未登录或上游不可达）")
        return list
    }

    private fun mergeCaps(t: ModelCaps, c: ModelCaps): ModelCaps {
        if (c.modelName.isNotBlank() && (c.modelName.contains("__dev") || t.modelName.isBlank())) t.modelName = c.modelName
        if (c.displayName.isNotBlank()) t.displayName = c.displayName
        if (c.provider.isNotBlank()) t.provider = c.provider
        t.maxMode = t.maxMode || c.maxMode
        t.cwDefault = maxOf(t.cwDefault, c.cwDefault)
        t.cwMax = (t.cwMax + c.cwMax).distinct().toMutableList()
        t.promptMaxTokens = maxOf(t.promptMaxTokens, c.promptMaxTokens)
        t.maxTokens = maxOf(t.maxTokens, c.maxTokens)
        t.maxTurn = maxOf(t.maxTurn, c.maxTurn)
        t.supportThinking = t.supportThinking || c.supportThinking
        if (t.effortOptions.isEmpty()) t.effortOptions = c.effortOptions
        if (t.effortOptionsExt.isEmpty()) t.effortOptionsExt = c.effortOptionsExt
        if (t.effortDefault.isBlank()) t.effortDefault = c.effortDefault
        t.vision = t.vision || c.vision
        t.ideChatCapable = t.ideChatCapable || c.ideChatCapable
        if (c.ideFunction.isNotBlank()) t.ideFunction = c.ideFunction
        if (t.maxModelName.isBlank()) t.maxModelName = c.maxModelName
        return t
    }

    // ---------------- 聊天 ----------------

    private fun sanitize(text: String): String {
        var s = text
        s = s.replace("</opencode_tool_call>", "</tool_invoke>")
        s = s.replace("<opencode_tool_call>", "<tool_invoke>")
        s = s.replace("</opencode_tool_result>", "</tool_result>")
        s = s.replace("<opencode_tool_result", "<tool_result")
        return s
    }

    private fun partsOf(m: Msg): List<Part> =
        if (m.parts.isNotEmpty()) m.parts else if (m.text.isNotEmpty()) listOf(Part(text = m.text)) else emptyList()

    private fun soloContent(m: Msg): JSONArray {
        val arr = JSONArray()
        for (p in partsOf(m)) {
            if (p.text != null) {
                val t = sanitize(p.text)
                if (t.isEmpty()) continue
                arr.put(JSONObject().put("type", "text").put("text", t))
            } else if (!p.imageUrl.isNullOrEmpty()) {
                arr.put(
                    JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url", p.imageUrl))
                )
            }
        }
        return arr
    }

    private fun soloMessages(messages: List<Msg>): JSONArray {
        val out = JSONArray()
        val pendingImages = ArrayList<JSONObject>()

        fun flushImages() {
            pendingImages.forEach { out.put(it) }
            pendingImages.clear()
        }

        for (m in messages) {
            val role = if (m.role == "developer") "system" else m.role
            if (role != "tool") flushImages()
            if (role == "tool") {
                val text = JSONArray()
                val images = ArrayList<JSONObject>()
                for (p in partsOf(m)) {
                    if (p.text != null) {
                        val t = sanitize(p.text)
                        if (t.isNotEmpty()) text.put(JSONObject().put("type", "text").put("text", t))
                    } else if (!p.imageUrl.isNullOrEmpty()) {
                        images.add(
                            JSONObject().put("type", "image_url")
                                .put("image_url", JSONObject().put("url", p.imageUrl))
                        )
                    }
                }
                val toolMsg = JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", m.toolCallId.ifBlank { "unknown" })
                    if (m.toolName.isNotBlank()) put("name", m.toolName)
                    put("content", text)
                }
                out.put(toolMsg)
                if (images.isNotEmpty()) {
                    val marker = JSONObject().put("tool_call_id", m.toolCallId).put("tool_name", m.toolName)
                    val u = JSONArray()
                    u.put(JSONObject().put("type", "text").put("text", "Tool result image: $marker"))
                    images.forEach { u.put(it) }
                    pendingImages.add(JSONObject().put("role", "user").put("content", u))
                }
                continue
            }
            if (role == "assistant" && m.toolCalls.isNotEmpty()) {
                val calls = JSONArray()
                for (tc in m.toolCalls) {
                    if (tc.name.isBlank()) continue
                    val id = tc.id.ifBlank { "call_" + Crypto.uuid() }
                    calls.put(
                        JSONObject().put("id", id).put("type", "function")
                            .put("function_call", JSONObject().put("name", tc.name)
                                .put("arguments", tc.args.ifBlank { "{}" }))
                    )
                }
                val content = soloContent(m)
                if (content.length() > 0 || calls.length() > 0) {
                    val msg = JSONObject().put("role", "assistant")
                    msg.put("content", content)
                    if (calls.length() > 0) msg.put("tool_calls", calls)
                    out.put(msg)
                }
                continue
            }
            val content = soloContent(m)
            if (content.length() > 0) {
                out.put(JSONObject().put("role", role).put("content", content))
            }
        }
        flushImages()
        if (out.length() == 0) {
            out.put(
                JSONObject().put("role", "user").put(
                    "content", JSONArray().put(JSONObject().put("type", "text").put("text", ""))
                )
            )
        }
        return out
    }

    private fun buildBody(req: ChatReq, cfg: Config): JSONObject {
        val caps = req.model
        val sessionId = Crypto.uuid()
        val (isMax, window) = Catalog.clampMax(caps, req.maxMode)
        val body = JSONObject()
        body.put("session_id", sessionId)
        body.put("conversation_id", sessionId)
        body.put("messages", soloMessages(req.messages))
        body.put("function", caps.ideFunction.ifBlank { "chat_v3" })
        body.put("stream", true)
        body.put("config_name", caps.configName)
        if (isMax) {
            body.put("mode_type", 1)
            body.put("context_window_size", window)
        }
        var modelName = if (caps.ideChatCapable && caps.modelName.isNotBlank()) caps.modelName else caps.configName
        if (isMax && caps.maxModelName.isNotBlank()) modelName = caps.maxModelName
        body.put("model", modelName)
        body.put("model_name", modelName)
        body.put("config_source", caps.configSource)
        body.put("is_custom_model", false)
        body.put("provider", caps.provider)
        val effort = Catalog.clampEffort(caps, req.effort)
        if (effort.isNotBlank()) body.put("reasoning_effort", effort)
        if (req.tools.isNotEmpty()) {
            val tools = JSONArray()
            for (t in req.tools) {
                if (t.name.isBlank()) continue
                tools.put(
                    JSONObject().put("type", "function").put(
                        "function", JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parameters", t.parameters.ifBlank { "{}" })
                    )
                )
            }
            if (tools.length() > 0) {
                body.put("tools", tools)
                body.put("tool_choice", "auto")
            }
        }
        return body
    }

    fun chat(req: ChatReq, cfg: Config, emit: (UpEvent) -> Boolean): UpResult {
        val acc = Store.account ?: return UpResult(false, error = "无可用账号", code = 0)
        if (!ensureFresh(acc, cfg)) {
            Logs.add("令牌刷新失败，继续使用旧令牌尝试")
        }
        var result = runOnce(req, cfg, acc, emit)
        if (!result.ok && !result.clientAborted && (result.code == 1001 || result.httpStatus == 401)) {
            Logs.add("上游认证失败，刷新令牌后重试一次")
            if (refresh(acc, cfg)) result = runOnce(req, cfg, acc, emit)
        }
        acc.lastUsed = System.currentTimeMillis() / 1000
        Store.saveAccount(acc)
        return result
    }

    private fun runOnce(req: ChatReq, cfg: Config, acc: Account, emit: (UpEvent) -> Boolean): UpResult {
        val body = buildBody(req, cfg)
        val headers = ideHeaders(acc, cfg, sse = true)

        var eventName = ""
        val data = StringBuilder()
        var sawDone = false
        var stopped = false
        var aborted = false
        var upstreamError = ""
        var upstreamCode = 0
        var finishReason = ""
        var usage: JSONObject? = null
        var reasoning = ""
        val pendingTools = LinkedHashMap<Int, ToolCallOut>()
        var emitted = false

        fun flushTools() {
            for ((idx, tc) in pendingTools.entries.sortedBy { it.key }) {
                if (tc.name.isBlank()) continue
                emit(
                    UpEvent(
                        UpEvent.Type.TOOL, toolIndex = idx,
                        toolId = tc.id.ifBlank { "call_" + Crypto.uuid() },
                        toolName = tc.name, toolArgs = tc.args.ifBlank { "{}" },
                        model = req.model.configName
                    )
                )
            }
            pendingTools.clear()
        }

        fun dispatch() {
            if (stopped) return
            val raw = data.toString()
            val name = eventName.ifBlank { "message" }.lowercase()
            eventName = ""
            data.setLength(0)
            if (raw.isEmpty()) return
            if (raw.trim() == "[DONE]") {
                sawDone = true
                stopped = true
                return
            }
            val obj = try {
                JSONObject(raw)
            } catch (e: Throwable) {
                return
            }
            when (name) {
                "error" -> {
                    upstreamCode = obj.optInt("code", 0)
                    upstreamError = "trae $upstreamCode: " + obj.optString("message")
                    stopped = true
                }
                "done" -> {
                    flushTools()
                    finishReason = jstr(obj, "finish_reason").ifBlank { "stop" }
                    stopped = true
                }
                "token_usage", "notify_usage", "usage" -> {
                    usage = parseUsage(obj, usage)
                }
                "output", "message", "text" -> {
                    val c = jstr(obj, "content")
                    if (c.isNotEmpty()) {
                        emitted = true
                        if (!emit(UpEvent(UpEvent.Type.TEXT, text = c, model = req.model.configName))) aborted = true
                    }
                    if (aborted) return
                    val r2 = jstr(obj, "response")
                    if (r2.isNotEmpty()) {
                        emitted = true
                        if (!emit(UpEvent(UpEvent.Type.TEXT, text = r2, model = req.model.configName))) aborted = true
                    }
                    if (aborted) return
                    val rsn = jstr(obj, "reasoning").ifBlank { jstr(obj, "reasoning_content") }
                    if (rsn.isNotEmpty()) {
                        reasoning += rsn
                        emitted = true
                        if (!emit(UpEvent(UpEvent.Type.REASON, text = rsn, model = req.model.configName))) aborted = true
                    }
                    if (aborted) return
                    obj.optJSONArray("tool_calls")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val tc = arr.optJSONObject(i) ?: continue
                            val idx = tc.optInt("index", i)
                            val slot = pendingTools.getOrPut(idx) { ToolCallOut() }
                            val id = jstr(tc, "id")
                            if (id.isNotBlank()) slot.id = id
                            val fn = tc.optJSONObject("function_call") ?: tc.optJSONObject("function")
                            if (fn != null) {
                                val n = jstr(fn, "name")
                                if (n.isNotBlank()) slot.name = n
                                val partial = jstr(fn, "partial_arguments")
                                val args = jstr(fn, "arguments")
                                if (partial.isNotEmpty()) slot.args += partial
                                else if (args.isNotEmpty()) {
                                    slot.args = when {
                                        slot.args.isEmpty() -> args
                                        args.startsWith(slot.args) && args.length > slot.args.length -> args
                                        args == slot.args -> slot.args
                                        else -> slot.args + args
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                }
            }
        }

        val url = SOLO_HOST + "/api/agent/v3/llm_utils_chat"
        val code = Http.streamPost(url, headers, body.toString(), 180000) { line ->
            if (stopped || aborted) return@streamPost false
            if (line.startsWith("__ERROR__")) {
                upstreamError = line.removePrefix("__ERROR__")
                stopped = true
                return@streamPost false
            }
            if (line.isEmpty()) {
                dispatch()
                return@streamPost !(stopped || aborted)
            }
            if (line.startsWith(":")) return@streamPost true
            val colon = line.indexOf(':')
            if (colon < 0) return@streamPost true
            val field = line.substring(0, colon).trim()
            var value = line.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            when (field) {
                "event" -> eventName = value.trim()
                "data" -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(value)
                }
            }
            true
        }

        if (!stopped && data.isNotEmpty()) dispatch()
        if (aborted) return UpResult(false, clientAborted = true, error = "客户端断开")

        if (code == -1) {
            return UpResult(false, error = upstreamError.ifBlank { "上游连接失败" }, code = upstreamCode, httpStatus = 0)
        }
        if (code !in 200..299) {
            val status = code
            return UpResult(
                false,
                error = "solo chat HTTP $status: " + upstreamError.take(400),
                code = if (status == 401) 1001 else upstreamCode,
                httpStatus = status
            )
        }
        if (upstreamError.isNotEmpty()) {
            return UpResult(false, error = upstreamError, code = upstreamCode, httpStatus = code)
        }
        if (!sawDone && finishReason.isEmpty()) {
            return UpResult(
                false,
                error = "上游提前关闭流，未收到结束事件",
                code = -1, httpStatus = code
            )
        }
        if (!emitted && finishReason.isEmpty()) finishReason = "stop"
        return UpResult(
            ok = true, finishReason = finishReason.ifBlank { "stop" },
            usage = usage, httpStatus = code
        )
    }

    private fun jstr(o: JSONObject, key: String): String =
        if (o.isNull(key)) "" else o.optString(key)

    private fun parseUsage(o: JSONObject, old: JSONObject?): JSONObject {
        val inner = o.optJSONObject("usage")
        if (inner != null) return inner
        val prompt = o.optLong("prompt_tokens", 0)
        val completion = o.optLong("completion_tokens", 0)
        val total = o.optLong("total_tokens", 0)
        if (prompt <= 0 && completion <= 0 && total <= 0) return old ?: JSONObject()
        val u = JSONObject()
        u.put("prompt_tokens", prompt)
        u.put("completion_tokens", completion)
        u.put("total_tokens", if (total > 0) total else prompt + completion)
        val cached = o.optLong("cache_read_input_tokens", 0)
        val cacheCreate = o.optLong("cache_creation_input_tokens", 0)
        if (cached > 0 || cacheCreate > 0) {
            u.put(
                "prompt_tokens_details", JSONObject()
                    .put("cached_tokens", cached)
                    .put("cache_creation_input_tokens", cacheCreate)
            )
        }
        val reasoning = o.optLong("reasoning_tokens", 0)
        if (reasoning > 0) {
            u.put("completion_tokens_details", JSONObject().put("reasoning_tokens", reasoning))
        }
        return u
    }
}
