package vip.traerelay.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * 本机 OpenAI 兼容 HTTP 服务。
 * 只做协议需要的最小实现：HTTP/1.1、Content-Length 请求体、JSON 与 chunked SSE 响应。
 */
class RelayServer {
    @Volatile private var server: ServerSocket? = null
    @Volatile var running = false
        private set
    @Volatile var lastError = ""
        private set
    @Volatile var listenHost = "127.0.0.1"
        private set

    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool()
    private val gate = Semaphore(4)

    private data class Req(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: String
    )

    fun start(cfg: Config): Boolean {
        if (running) return true
        return try {
            val addr = InetAddress.getByName(if (cfg.allowLan) "0.0.0.0" else "127.0.0.1")
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(addr, cfg.port), 50)
            server = s
            listenHost = if (cfg.allowLan) "0.0.0.0" else "127.0.0.1"
            running = true
            lastError = ""
            acceptThread = Thread({ acceptLoop(s) }, "relay-accept").apply { isDaemon = true; start() }
            Logs.add("服务已启动：http://$listenHost:${cfg.port}/v1")
            true
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            Logs.add("服务启动失败：$lastError")
            running = false
            false
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        server = null
        acceptThread?.interrupt()
        acceptThread = null
        Logs.add("服务已停止")
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val client = try {
                s.accept()
            } catch (e: Throwable) {
                if (running) Logs.add("accept 失败：${e.message}")
                break
            }
            pool.execute { handle(client) }
        }
    }

    private fun readLine(input: InputStream, limit: Int = 8192): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > limit) return null
        }
    }

    private fun readChunkedBytes(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: break
            val size = line.trim().substringBefore(';').toIntOrNull(16) ?: break
            if (size <= 0) {
                readLine(input)
                break
            }
            var remaining = size
            val buf = ByteArray(8192)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) return out.toByteArray()
                out.write(buf, 0, n)
                remaining -= n
            }
            readLine(input)
            if (out.size() > 32 * 1024 * 1024) break
        }
        return out.toByteArray()
    }

    private fun readRequest(client: Socket, out: OutputStream): Req? {
        val input = BufferedInputStream(client.getInputStream())
        val line = readLine(input) ?: return null
        val parts = line.split(" ")
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val q = target.indexOf('?')
        val path = (if (q >= 0) target.substring(0, q) else target).ifEmpty { "/" }
        val query = if (q >= 0) target.substring(q + 1) else ""
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        if ((headers["expect"] ?: "").contains("100-continue", true)) {
            try {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Throwable) {
            }
        }
        var bytes = ByteArray(0)
        if ((headers["transfer-encoding"] ?: "").contains("chunked", true)) {
            bytes = readChunkedBytes(input)
        } else {
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            if (len > 0 && len <= 32 * 1024 * 1024) {
                val buf = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(buf, read, len - read)
                    if (n < 0) break
                    read += n
                }
                bytes = buf.copyOf(read)
            }
        }
        if ((headers["content-encoding"] ?: "").contains("gzip", true) && bytes.isNotEmpty()) {
            bytes = try {
                java.util.zip.GZIPInputStream(bytes.inputStream()).readBytes()
            } catch (e: Throwable) {
                Logs.add("请求体 gzip 解压失败：${e.message}")
                bytes
            }
        }
        val body = String(bytes, Charsets.UTF_8)
        return Req(method, path, query, headers, body)
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 30000
            val out = client.getOutputStream()
            val req = readRequest(client, out) ?: run { client.close(); return }
            val cfg = Store.config
            val started = System.currentTimeMillis()
            route(req, out, cfg)
            val ms = System.currentTimeMillis() - started
            if (req.path != "/health") {
                Logs.add(
                    "${req.method} ${req.path} body=${req.body.length}B " +
                        "te=${req.headers["transfer-encoding"] ?: "-"} " +
                        "ce=${req.headers["content-encoding"] ?: "-"} ${ms}ms"
                )
            }
            out.flush()
        } catch (e: Throwable) {
            Logs.add("请求处理异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                client.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun jsonHeaders(): Map<String, String> = mapOf(
        "Content-Type" to "application/json; charset=utf-8",
        "Access-Control-Allow-Origin" to "*",
        "Cache-Control" to "no-store",
        "Connection" to "close"
    )

    private fun respond(out: OutputStream, code: Int, body: String, contentType: String = "application/json; charset=utf-8", extra: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(bytes.size).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Cache-Control: no-store\r\n")
        extra.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        403 -> "Forbidden"; 404 -> "Not Found"; 429 -> "Too Many Requests"
        500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"
        else -> "OK"
    }

    private fun route(req: Req, out: OutputStream, cfg: Config) {
        val path = req.path
        if (req.method == "GET" && path == "/health") {
            respond(out, 200, JSONObject().put("status", "ok")
                .put("time", System.currentTimeMillis() / 1000).toString())
            return
        }
        if (req.method == "OPTIONS" && path.startsWith("/v1/")) {
            respond(
                out, 204, "", "text/plain", mapOf(
                    "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
                    "Access-Control-Allow-Headers" to
                        (req.headers["access-control-request-headers"] ?: "Authorization, Content-Type, X-API-Key"),
                    "Access-Control-Max-Age" to "600"
                )
            )
            return
        }
        if (!checkAuth(req, cfg)) {
            respond(
                out, 401,
                OpenAI.errorBody("API Key 无效", "authentication_error", "invalid_api_key").toString()
            )
            return
        }
        when {
            req.method == "GET" && path == "/v1/models" -> models(out, cfg)
            req.method == "GET" && path == "/v1/status" -> status(out, cfg)
            req.method == "POST" && path == "/v1/chat/completions" -> chat(out, req, cfg)
            path == "/v1/responses" -> respond(
                out, 404,
                OpenAI.errorBody("Android 版暂不支持 Responses API，请使用 /v1/chat/completions", "invalid_request_error").toString()
            )
            else -> respond(
                out, 404,
                OpenAI.errorBody("未知路径: $path", "invalid_request_error").toString()
            )
        }
    }

    private fun checkAuth(req: Req, cfg: Config): Boolean {
        if (cfg.allowAnyKey) return true
        if (cfg.apiKey.isBlank()) return false
        val auth = req.headers["authorization"] ?: ""
        val bearer = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else auth.trim()
        if (bearer == cfg.apiKey) return true
        return (req.headers["x-api-key"] ?: "").trim() == cfg.apiKey
    }

    private fun models(out: OutputStream, cfg: Config) {
        if (Store.models.isEmpty()) refreshModels(cfg)
        val arr = JSONArray()
        val created = System.currentTimeMillis() / 1000
        for (m in Store.models) {
            arr.put(
                JSONObject()
                    .put("id", m.configName)
                    .put("object", "model")
                    .put("created", created)
                    .put("owned_by", "trae")
                    .put("display_name", m.displayName.ifBlank { m.configName })
                    .put("max_mode", m.maxMode)
                    .put("context_window_size", JSONObject()
                        .put("default", m.cwDefault)
                        .put("max", JSONArray().also { a -> m.cwMax.forEach { a.put(it) } }))
                    .put("reasoning_effort_options", JSONArray().also { a ->
                        (m.effortOptions + m.effortOptionsExt).distinct().forEach { a.put(it) }
                    })
                    .put("multimodal", m.vision)
                    .put("multiplier", Catalog.rateView(m, Store.payIdentity).rate)
                    .put("rate_label", Catalog.rateLabel(m, Store.payIdentity))
                    .put("rate_base", m.rateBase)
                    .put("rate_member", m.rateMember)
                    .put("rate_activity", m.rateActivity)
                    .put("rate_tag", Catalog.rateView(m, Store.payIdentity).tag)
            )
        }
        val body = JSONObject().put("object", "list").put("data", arr)
        if (Store.modelsError.isNotBlank()) body.put("warning", Store.modelsError)
        respond(out, 200, body.toString())
    }

    private fun status(out: OutputStream, cfg: Config) {
        val a = Store.account
        val accounts = JSONArray()
        if (a != null) {
            accounts.put(
                JSONObject()
                    .put("nickname", a.nickname)
                    .put("edition", a.edition)
                    .put("accountType", "personal")
                    .put("credits", Store.credits ?: JSONObject.NULL)
                    .put("creditsCheckedAt", Store.creditsAt)
                    .put("creditsError", Store.creditsError)
                    .put("payIdentity", Store.payIdentity)
                    .put("checkinState", Store.checkinState)
                    .put("checkinMessage", Store.checkinMessage)
                    .put("active", 1)
                    .put("lastUsed", a.lastUsed)
            )
        }
        val body = JSONObject()
            .put("service", JSONObject().put("host", listenHost).put("port", cfg.port).put("allowLan", cfg.allowLan))
            .put("settings", JSONObject().put("reasoningEffort", JSONObject.NULL).put("isMaxMode", 0))
            .put("accounts", accounts)
            .put("models", Store.models.size)
        respond(out, 200, body.toString())
    }

    @Synchronized
    fun refreshModels(cfg: Config): Boolean {
        val a = Store.account ?: run {
            Store.saveModels(emptyList(), "无可用账号")
            return false
        }
        return try {
            val list = Upstream.fetchCatalog(a, cfg)
            Store.saveModels(list, "")
            Logs.add("模型目录已刷新：${list.size} 个模型")
            true
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            Store.saveModels(Store.models, msg)
            Logs.add("模型目录刷新失败：$msg")
            false
        }
    }

    private fun chat(out: OutputStream, req: Req, cfg: Config) {
        if (!gate.tryAcquire()) {
            respond(out, 503, OpenAI.errorBody("账号并发繁忙，请稍后重试", "api_error").toString())
            return
        }
        try {
            val body = try {
                JSONObject(req.body)
            } catch (e: Throwable) {
                respond(out, 400, OpenAI.errorBody("请求体不是合法 JSON: ${e.message}", "invalid_request_error").toString())
                return
            }
            if (Store.models.isEmpty()) refreshModels(cfg)
            var modelName = body.optString("model", "auto").ifBlank { "auto" }
            var caps = if (modelName == "auto") Store.models.firstOrNull() else Catalog.resolve(modelName)
            if (caps == null) {
                refreshModels(cfg)
                caps = if (modelName == "auto") Store.models.firstOrNull() else Catalog.resolve(modelName)
            }
            if (caps == null) {
                respond(out, 400, OpenAI.errorBody("模型不存在或账号不可用: $modelName", "invalid_request_error").toString())
                return
            }
            val msgArr = body.optJSONArray("messages")
            if (msgArr == null || msgArr.length() == 0) {
                respond(out, 400, OpenAI.errorBody("messages 不能为空", "invalid_request_error").toString())
                return
            }
            val messages = OpenAI.parseMessages(msgArr)
            val tools = OpenAI.parseTools(body)
            val stream = body.optBoolean("stream", false)
            val effort = body.optString("reasoning_effort")
            val maxMode = body.optInt("is_max_mode", 0) > 0
            val includeUsage = body.optJSONObject("stream_options")?.optBoolean("include_usage", false) ?: false
            val chatReq = ChatReq(caps, messages, tools, effort, maxMode)
            Logs.add(
                "chat model=${caps.configName} stream=$stream msgs=${messages.size} " +
                    "tools=${tools.size} effort=$effort max=$maxMode body=${req.body.length}B"
            )
            Store.saveLastRequest(req.body)
            if (stream) streamChat(out, chatReq, cfg, includeUsage)
            else plainChat(out, chatReq, cfg)
        } finally {
            gate.release()
        }
    }

    private fun streamChat(out: OutputStream, chatReq: ChatReq, cfg: Config, includeUsage: Boolean) {
        val id = "chatcmpl-" + Crypto.uuid()
        val created = System.currentTimeMillis() / 1000
        val model = chatReq.model.displayName.ifBlank { chatReq.model.configName }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: text/event-stream; charset=utf-8\r\n")
        sb.append("Cache-Control: no-cache\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Transfer-Encoding: chunked\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.flush()

        fun send(data: String) {
            val b = ("data: " + data + "\n\n").toByteArray(Charsets.UTF_8)
            out.write((Integer.toHexString(b.size) + "\r\n").toByteArray(Charsets.UTF_8))
            out.write(b)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun sendEvent(name: String, data: String) {
            val b = ("event: " + name + "\ndata: " + data + "\n\n").toByteArray(Charsets.UTF_8)
            out.write((Integer.toHexString(b.size) + "\r\n").toByteArray(Charsets.UTF_8))
            out.write(b)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        var sawTool = false
        try {
            send(
                OpenAI.deltaFrame(
                    id, created, model,
                    JSONObject().put("role", "assistant").put("content", ""),
                    withUsageKey = includeUsage
                ).toString()
            )
            val result = Upstream.chat(chatReq, cfg) { ev ->
                when (ev.type) {
                    UpEvent.Type.TEXT -> send(
                        OpenAI.deltaFrame(id, created, model, JSONObject().put("content", ev.text)).toString()
                    )
                    UpEvent.Type.REASON -> send(
                        OpenAI.deltaFrame(id, created, model, JSONObject().put("reasoning_content", ev.text)).toString()
                    )
                    UpEvent.Type.TOOL -> {
                        sawTool = true
                        val tc = JSONObject()
                            .put("index", ev.toolIndex.coerceAtLeast(0))
                            .put("id", ev.toolId)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", ev.toolName).put("arguments", ev.toolArgs))
                        send(
                            OpenAI.deltaFrame(
                                id, created, model,
                                JSONObject().put("tool_calls", JSONArray().put(tc))
                            ).toString()
                        )
                    }
                    else -> {
                    }
                }
                true
            }
            if (!result.ok) {
                Logs.add(
                    "上游失败 code=${result.code} http=${result.httpStatus} " +
                        "msg=${result.error.take(400)}"
                )
                val type = OpenAI.upstreamErrorType(result.code, result.httpStatus).second
                sendEvent("error", OpenAI.errorBody(result.error, type, if (result.code != 0) result.code.toString() else null).toString())
                send("[DONE]")
                return
            }
            var finish = result.finishReason.ifBlank { "stop" }
            if (sawTool && finish != "length" && finish != "content_filter") finish = "tool_calls"
            val usage = result.usage
            val finishFrame = OpenAI.deltaFrame(
                id, created, model, JSONObject(), finish,
                usage = if (includeUsage) null else usage,
                withUsageKey = includeUsage
            )
            send(finishFrame.toString())
            if (includeUsage && usage != null) send(OpenAI.usageFrame(id, created, model, usage).toString())
            send("[DONE]")
        } catch (e: Throwable) {
            Logs.add("流式发送失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                out.write("0\r\n\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Throwable) {
            }
        }
    }

    private fun plainChat(out: OutputStream, chatReq: ChatReq, cfg: Config) {
        val id = "chatcmpl-" + Crypto.uuid()
        val created = System.currentTimeMillis() / 1000
        val model = chatReq.model.displayName.ifBlank { chatReq.model.configName }
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val calls = ArrayList<JSONObject>()
        val result = Upstream.chat(chatReq, cfg) { ev ->
            when (ev.type) {
                UpEvent.Type.TEXT -> text.append(ev.text)
                UpEvent.Type.REASON -> reasoning.append(ev.text)
                UpEvent.Type.TOOL -> calls.add(
                    JSONObject().put("id", ev.toolId).put("type", "function")
                        .put("function", JSONObject().put("name", ev.toolName).put("arguments", ev.toolArgs))
                )
                else -> {
                }
            }
            true
        }
        if (!result.ok) {
            Logs.add(
                "上游失败 code=${result.code} http=${result.httpStatus} " +
                    "msg=${result.error.take(400)}"
            )
            val (http, type) = OpenAI.upstreamErrorType(result.code, result.httpStatus)
            respond(
                out, http,
                OpenAI.errorBody(result.error, type, if (result.code != 0) result.code.toString() else null).toString()
            )
            return
        }
        val message = JSONObject().put("role", "assistant")
        message.put("content", if (text.isEmpty() && calls.isNotEmpty()) JSONObject.NULL else text.toString())
        if (calls.isNotEmpty()) message.put("tool_calls", JSONArray(calls))
        if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning.toString())
        var finish = result.finishReason.ifBlank { "stop" }
        if (calls.isNotEmpty() && finish != "length" && finish != "content_filter") finish = "tool_calls"
        val choice = JSONObject().put("index", 0).put("message", message).put("finish_reason", finish)
        val body = JSONObject()
            .put("id", id)
            .put("object", "chat.completion")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
        result.usage?.let { u ->
            val fixed = JSONObject()
                .put("prompt_tokens", u.optLong("prompt_tokens", 0))
                .put("completion_tokens", u.optLong("completion_tokens", 0))
                .put("total_tokens", u.optLong("total_tokens",
                    u.optLong("prompt_tokens", 0) + u.optLong("completion_tokens", 0)))
            u.optJSONObject("prompt_tokens_details")?.let { fixed.put("prompt_tokens_details", it) }
            u.optJSONObject("completion_tokens_details")?.let { fixed.put("completion_tokens_details", it) }
            body.put("usage", fixed)
        }
        respond(out, 200, body.toString())
    }

    fun awaitIdle(ms: Long) {
        pool.shutdown()
        pool.awaitTermination(ms, TimeUnit.MILLISECONDS)
    }
}
