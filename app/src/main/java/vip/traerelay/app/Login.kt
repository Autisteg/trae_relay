package vip.traerelay.app

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/** 网页登录：PKCE + 本地回调 + AuthCode 换 Token + GetUserInfo。 */
object Login {
    const val AUTH_PAGE = "https://www.trae.cn/authorization"

    class Session(
        val verifier: String,
        val traceId: String,
        val deviceInfo: JSONObject,
        val privateKey: String,
        val clientId: String,
        val callback: CallbackServer
    ) {
        val port: Int get() = callback.port
        val deviceId: String get() = deviceInfo.optString("DeviceID")
        val machineId: String get() = deviceInfo.optString("MachineID")
        @Volatile var finished = false
    }

    fun begin(cfg: Config): Session {
        val keys = Device.generate()
        val deviceInfo = Device.deviceInfo(cfg, keys.publicPem)
        val verifier = Crypto.b64url(Crypto.randomBytes(48))
        val challenge = Crypto.b64url(Crypto.sha256(verifier.toByteArray(Charsets.UTF_8)))
        val traceId = Crypto.uuid()
        val session = Session(
            verifier = verifier,
            traceId = traceId,
            deviceInfo = deviceInfo,
            privateKey = keys.privatePkcs8B64,
            clientId = Device.CLIENT_ID,
            callback = CallbackServer()
        )
        session.callback.start()
        return session
    }

    fun authUrl(s: Session, cfg: Config): String {
        val p = LinkedHashMap<String, String>()
        p["login_version"] = "1"
        p["auth_from"] = "trae"
        p["login_channel"] = "native_ide"
        p["plugin_version"] = "2.3.90286"
        p["auth_type"] = "local"
        p["client_id"] = s.clientId
        p["redirect"] = "0"
        p["login_trace_id"] = s.traceId
        p["auth_callback_url"] = "http://127.0.0.1:${s.port}/authorize"
        p["machine_id"] = s.machineId
        p["device_id"] = s.deviceId
        p["x_app_version"] = cfg.ideVersion.ifBlank { "3.4.0" }
        p["x_app_type"] = "stable"
        p["x_device_type"] = "Windows"
        p["code_challenge"] = Crypto.b64url(Crypto.sha256(s.verifier.toByteArray(Charsets.UTF_8)))
        p["code_challenge_method"] = "S256"
        p["x_device_id"] = s.deviceId
        p["x_machine_id"] = s.machineId
        val sb = StringBuilder(AUTH_PAGE).append('?')
        var first = true
        for ((k, v) in p) {
            if (!first) sb.append('&')
            first = false
            sb.append(k).append('=').append(URLEncoder.encode(v, "UTF-8"))
        }
        return sb.toString()
    }

    fun parseQuery(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var pos = 0
        while (pos < query.length) {
            val amp = query.indexOf('&', pos)
            val pair = query.substring(pos, if (amp < 0) query.length else amp)
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                out[k] = v
            }
            if (amp < 0) break
            pos = amp + 1
        }
        return out
    }

    fun extractAuthCode(fields: Map<String, String>): String {
        val info = fields["authCodeInfo"] ?: return ""
        return try {
            JSONObject(info).optString("AuthCode")
        } catch (e: Throwable) {
            ""
        }
    }

    /** 处理回调；抛异常表示登录失败。阻塞调用，请在后台线程执行。 */
    fun finish(s: Session, query: String, cfg: Config): Account {
        val fields = parseQuery(query)
        val scope = fields["scope"] ?: ""
        if (scope == "saas") throw IllegalStateException("Android 版暂不支持企业 SaaS 账号登录")
        if (scope.isNotEmpty() && scope != "trae" && scope != "marscode") {
            throw IllegalStateException("当前仅支持个人账号")
        }
        val code = extractAuthCode(fields)
        if (code.isEmpty()) throw IllegalStateException("未收到授权码，请重新登录")
        Logs.add("收到授权码，正在换取令牌")
        val result = Upstream.exchangeWithAuthCode(
            cfg, s.clientId, code, s.verifier, s.deviceInfo
        ) ?: throw IllegalStateException("换取令牌失败，请查看日志")
        val token = result.optString("Token")
        if (token.isEmpty()) throw IllegalStateException("未取得有效登录令牌")
        val refresh = result.optString("RefreshToken")
        val exp = result.opt("TokenExpireAt")
        val expiredTs = when (exp) {
            is Number -> Device.parseExpiry(exp.toString())
            is String -> Device.parseExpiry(exp)
            else -> 0
        }
        val a = Account()
        a.accessToken = token
        a.refreshToken = refresh
        a.expiredTs = expiredTs
        a.clientId = s.clientId
        a.host = Upstream.API_HOST
        a.deviceId = s.deviceId
        a.machineId = s.machineId
        a.deviceInfo = s.deviceInfo.toString()
        a.privateKey = s.privateKey
        a.edition = "cn"

        val info = fetchUserInfo(token, cfg)
        a.userId = info?.optString("UserID") ?: ""
        if (a.userId.isEmpty()) throw IllegalStateException("账号查询未通过验证")
        val infoObj = info
        a.nickname = if (infoObj == null) "" else
            infoObj.optString("Username").ifBlank { infoObj.optString("Name") }
        if (a.nickname.isBlank()) a.nickname = "Trae-" + a.userId.takeLast(4)
        s.finished = true
        return a
    }

    private fun fetchUserInfo(token: String, cfg: Config): JSONObject? {
        val body = JSONObject().put("ReqSource", "IDE").put("IDEVersion", cfg.ideVersion.ifBlank { "3.4.0" })
        val r = Http.post(
            Upstream.API_HOST + "/cloudide/api/v3/trae/GetUserInfo",
            mapOf("Content-Type" to "application/json", "x-cloudide-token" to token),
            body.toString(), 30000
        )
        if (r.code !in 200..299) {
            Logs.add("GetUserInfo HTTP ${r.code} ${r.body.take(200)}")
            return null
        }
        return try {
            val root = JSONObject(r.body)
            root.optJSONObject("Result") ?: root.optJSONObject("Data") ?: root
        } catch (e: Throwable) {
            null
        }
    }

    /** 监听 http://127.0.0.1:port/authorize，作为 WebView 拦截的兜底。 */
    class CallbackServer {
        private var socket: ServerSocket? = null
        private var thread: Thread? = null
        private val handled = AtomicBoolean(false)

        @Volatile var onQuery: ((String) -> String)? = null

        val port: Int
            get() = socket?.localPort ?: 0

        fun start() {
            if (socket != null) return
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 10)
            socket = s
            thread = Thread({
                while (s.isClosed.not()) {
                    val client = try {
                        s.accept()
                    } catch (e: Throwable) {
                        break
                    }
                    Thread { serve(client) }.start()
                }
            }, "login-callback").apply { isDaemon = true; start() }
        }

        fun stop() {
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            socket = null
        }

        private fun serve(client: Socket) {
            try {
                client.soTimeout = 15000
                val input = BufferedInputStream(client.getInputStream())
                val first = readLine(input) ?: return
                val parts = first.split(" ")
                val target = parts.getOrNull(1) ?: "/"
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                }
                val q = target.indexOf('?')
                val query = if (q >= 0) target.substring(q + 1) else ""
                val html = if (handled.compareAndSet(false, true)) {
                    onQuery?.invoke(query) ?: "<h1>登录回调已收到</h1>"
                } else {
                    "<h1>该登录链接已处理</h1>"
                }
                val bytes = ("<meta charset='utf-8'>" + html).toByteArray(Charsets.UTF_8)
                val out: OutputStream = client.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.UTF_8)
                )
                out.write(bytes)
                out.flush()
            } catch (_: Throwable) {
            } finally {
                try {
                    client.close()
                } catch (_: Throwable) {
                }
            }
        }

        private fun readLine(input: java.io.InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) {
                    if (sb.isNotEmpty() && sb.last() == '\r') sb.setLength(sb.length - 1)
                    return sb.toString()
                }
                sb.append(b.toChar())
                if (sb.length > 8192) return null
            }
        }

        fun markHandled(): Boolean = handled.compareAndSet(false, true)
    }
}
