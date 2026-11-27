package vip.traerelay.app

import org.json.JSONArray
import org.json.JSONObject

/** OpenAI 兼容层的解析与帧构造。 */
object OpenAI {
    fun parseMessages(arr: JSONArray): List<Msg> {
        val out = ArrayList<Msg>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val m = Msg()
            m.role = o.optString("role", "user").ifBlank { "user" }
            val content = o.opt("content")
            when (content) {
                is String -> {
                    m.text = content
                    m.parts = if (content.isNotEmpty()) listOf(Part(text = content)) else emptyList()
                }
                is JSONArray -> {
                    val parts = ArrayList<Part>()
                    val sb = StringBuilder()
                    for (k in 0 until content.length()) {
                        val p = content.optJSONObject(k) ?: continue
                        val type = p.optString("type")
                        if (type == "text" || type == "input_text" || type == "output_text") {
                            val t = p.optString("text")
                            if (t.isNotEmpty()) {
                                parts.add(Part(text = t))
                                sb.append(t)
                            }
                            continue
                        }
                        imageUrl(p)?.let { parts.add(Part(imageUrl = it)) }
                    }
                    m.parts = parts
                    m.text = sb.toString()
                }
                else -> {
                }
            }
            val calls = o.optJSONArray("tool_calls")
            if (calls != null) {
                val list = ArrayList<ToolCallOut>()
                for (k in 0 until calls.length()) {
                    val tc = calls.optJSONObject(k) ?: continue
                    val fn = tc.optJSONObject("function") ?: continue
                    val name = fn.optString("name")
                    if (name.isBlank()) continue
                    val args = when (val a = fn.opt("arguments")) {
                        is String -> a
                        null -> "{}"
                        else -> a.toString()
                    }
                    list.add(ToolCallOut(tc.optString("id"), name, args))
                }
                m.toolCalls = list
            }
            if (m.role == "tool") {
                m.toolCallId = o.optString("tool_call_id")
                m.toolName = o.optString("name")
            }
            out.add(m)
        }
        return out
    }

    private fun imageUrl(p: JSONObject): String? {
        val direct = p.opt("image_url")
        when (direct) {
            is String -> if (direct.isNotBlank()) return direct
            is JSONObject -> direct.optString("url").takeIf { it.isNotBlank() }?.let { return it }
        }
        val image = p.opt("image")
        when (image) {
            is String -> if (image.isNotBlank()) return image
            is JSONObject -> {
                image.optString("url").takeIf { it.isNotBlank() }?.let { return it }
                (image.opt("source") as? JSONObject)?.let { s -> fromSource(s)?.let { return it } }
            }
        }
        (p.opt("source") as? JSONObject)?.let { s -> fromSource(s)?.let { return it } }
        val data = p.optString("data")
        if (data.isNotBlank()) {
            val mime = p.optString("media_type").ifBlank { "image/png" }
            return "data:$mime;base64,$data"
        }
        val url = p.optString("url")
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("data:")) return url
        return null
    }

    private fun fromSource(s: JSONObject): String? {
        val type = s.optString("type")
        val u = s.optString("url")
        if ((type == "url" || type.isEmpty()) && u.isNotBlank()) return u
        val d = s.optString("data")
        if ((type == "base64" || type.isEmpty()) && d.isNotBlank()) {
            val mime = s.optString("media_type").ifBlank { "image/png" }
            return "data:$mime;base64,$d"
        }
        return null
    }

    fun parseTools(o: JSONObject): List<ToolDef> {
        val arr = o.optJSONArray("tools") ?: return emptyList()
        val out = ArrayList<ToolDef>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: if (t.has("name")) t else continue
            val name = fn.optString("name")
            if (name.isBlank()) continue
            val params = when (val p = fn.opt("parameters")) {
                null -> "{}"
                is String -> p
                else -> p.toString()
            }
            out.add(ToolDef(name, fn.optString("description"), params))
        }
        if (out.isEmpty()) return out
        val choice = o.opt("tool_choice")
        if (choice is String) {
            when (choice) {
                "none" -> return emptyList()
                "auto", "required" -> return out
            }
        }
        if (choice is JSONObject) {
            val name = choice.optJSONObject("function")?.optString("name")
                ?: choice.optString("name")
            if (!name.isNullOrBlank()) return out.filter { it.name == name }
        }
        return out
    }

    fun deltaFrame(
        id: String, created: Long, model: String, delta: JSONObject,
        finish: String? = null, usage: JSONObject? = null, withUsageKey: Boolean = false
    ): JSONObject {
        val choice = JSONObject()
            .put("index", 0)
            .put("delta", delta)
            .put("finish_reason", finish ?: JSONObject.NULL)
        val o = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
        if (usage != null) o.put("usage", usage)
        else if (withUsageKey) o.put("usage", JSONObject.NULL)
        return o
    }

    fun usageFrame(id: String, created: Long, model: String, usage: JSONObject): JSONObject =
        JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray())
            .put("usage", usage)

    fun errorBody(message: String, type: String, code: String? = null): JSONObject {
        val err = JSONObject().put("message", message).put("type", type)
        if (!code.isNullOrBlank()) err.put("code", code)
        return JSONObject().put("error", err)
    }

    fun upstreamErrorType(code: Int, http: Int): Pair<Int, String> = when {
        code == 1001 || http == 401 -> 401 to "authentication_error"
        code == 1005 -> 403 to "insufficient_quota"
        code == 429 || code == 4008 || code == 4011 || http == 429 -> 429 to "rate_limit_error"
        code == 4001 -> 400 to "invalid_request_error"
        else -> 502 to "api_error"
    }
}
