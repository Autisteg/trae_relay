package vip.traerelay.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

data class Resp(val code: Int, val body: String)

/** 极简 HTTPS 客户端，只处理本服务需要的场景（JSON POST + SSE 行读取）。 */
object Http {
    private fun open(url: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Int, method: String = "POST"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = minOf(timeoutMs, 20000)
        c.readTimeout = timeoutMs
        c.doInput = true
        c.doOutput = body != null
        c.instanceFollowRedirects = true
        c.setRequestProperty("Accept-Encoding", "identity")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) {
            c.setRequestProperty("Content-Length", body.size.toString())
            c.outputStream.use { it.write(body) }
        }
        return c
    }

    private fun exec(c: HttpURLConnection): Resp {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        return Resp(code, text)
    }

    fun get(url: String, headers: Map<String, String>, timeoutMs: Int = 60000): Resp {
        var c: HttpURLConnection? = null
        return try {
            c = open(url, headers, null, timeoutMs, "GET")
            exec(c)
        } catch (e: Throwable) {
            Resp(0, e.message ?: e.javaClass.simpleName)
        } finally {
            c?.disconnect()
        }
    }

    fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Int = 60000): Resp {
        var c: HttpURLConnection? = null
        return try {
            c = open(url, headers, body.toByteArray(Charsets.UTF_8), timeoutMs)
            exec(c)
        } catch (e: Throwable) {
            Resp(0, e.message ?: e.javaClass.simpleName)
        } finally {
            c?.disconnect()
        }
    }

    /**
     * POST 后按行读取响应体。返回 HTTP 状态码；onLine 返回 false 时提前断开。
     * 非 2xx 时同样把错误体按行交给 onLine（调用方按状态码判断）。
     */
    fun streamPost(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Int = 180000,
        onLine: (String) -> Boolean
    ): Int {
        var c: HttpURLConnection? = null
        return try {
            c = open(url, headers, body.toByteArray(Charsets.UTF_8), timeoutMs)
            val code = c.responseCode
            val raw = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            if (raw != null) {
                val stream = if ((c.contentEncoding ?: "").contains("gzip", true)) GZIPInputStream(raw) else raw
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!onLine(line)) break
                    }
                }
            }
            code
        } catch (e: Throwable) {
            onLine("__ERROR__" + (e.message ?: e.javaClass.simpleName))
            -1
        } finally {
            c?.disconnect()
        }
    }

    fun writeBody(out: OutputStream, bytes: ByteArray) {
        out.write(bytes)
        out.flush()
    }
}
