package vip.traerelay.app

import org.json.JSONArray
import org.json.JSONObject

/** 模型能力表，对应 Windows 版 ModelCaps。 */
data class ModelCaps(
    var configName: String = "",
    var modelName: String = "",
    var displayName: String = "",
    var configSource: Int = 1,
    var provider: String = "",
    var maxMode: Boolean = false,
    var cwDefault: Long = 200000,
    var cwMax: MutableList<Long> = mutableListOf(),
    var promptMaxTokens: Long = 936000,
    var maxTokens: Long = 64000,
    var maxTurn: Int = 500,
    var supportThinking: Boolean = false,
    var effortOptions: MutableList<String> = mutableListOf(),
    var effortOptionsExt: MutableList<String> = mutableListOf(),
    var effortDefault: String = "",
    var vision: Boolean = true,
    var ideChatCapable: Boolean = false,
    var ideFunction: String = "chat_v3",
    var maxModelName: String = "",
    /** 计费倍率（display_contact_config）。0 表示上游未给。 */
    var rateBase: Double = 0.0,
    var rateActivity: Double = 0.0,
    var rateActivityBefore: Double = 0.0,
    var rateActivityMember: Double = 0.0,
    var rateMember: Double = 0.0,
    var memberDiscountOff: Double = 0.0,
    var activityType: String = "",
    var offPeakWindows: MutableList<OffPeak> = mutableListOf()
) {
    data class OffPeak(val weekdays: List<Int>, val startMinute: Int, val endMinute: Int)

    fun toJson(): JSONObject = JSONObject().apply {
        put("configName", configName); put("modelName", modelName)
        put("displayName", displayName); put("configSource", configSource)
        put("provider", provider); put("maxMode", maxMode); put("cwDefault", cwDefault)
        put("cwMax", JSONArray().also { a -> cwMax.forEach { a.put(it) } })
        put("promptMaxTokens", promptMaxTokens); put("maxTokens", maxTokens)
        put("maxTurn", maxTurn); put("supportThinking", supportThinking)
        put("effortOptions", JSONArray().also { a -> effortOptions.forEach { a.put(it) } })
        put("effortOptionsExt", JSONArray().also { a -> effortOptionsExt.forEach { a.put(it) } })
        put("effortDefault", effortDefault); put("vision", vision)
        put("ideChatCapable", ideChatCapable); put("ideFunction", ideFunction)
        put("maxModelName", maxModelName)
        put("rateBase", rateBase); put("rateActivity", rateActivity)
        put("rateActivityBefore", rateActivityBefore); put("rateActivityMember", rateActivityMember)
        put("rateMember", rateMember); put("memberDiscountOff", memberDiscountOff)
        put("activityType", activityType)
        put("offPeakWindows", JSONArray().also { a ->
            offPeakWindows.forEach { w ->
                a.put(JSONObject().put("weekdays", JSONArray().also { d -> w.weekdays.forEach { d.put(it) } })
                    .put("start", w.startMinute).put("end", w.endMinute))
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): ModelCaps = ModelCaps().apply {
            configName = o.optString("configName"); modelName = o.optString("modelName")
            displayName = o.optString("displayName", configName)
            configSource = o.optInt("configSource", 1); provider = o.optString("provider")
            maxMode = o.optBoolean("maxMode"); cwDefault = o.optLong("cwDefault", 200000)
            cwMax = o.optJSONArray("cwMax")?.let { a -> (0 until a.length()).map { a.optLong(it) }.toMutableList() }
                ?: mutableListOf()
            promptMaxTokens = o.optLong("promptMaxTokens", 936000)
            maxTokens = o.optLong("maxTokens", 64000)
            maxTurn = o.optInt("maxTurn", 500)
            supportThinking = o.optBoolean("supportThinking")
            effortOptions = o.optJSONArray("effortOptions")?.let { a -> (0 until a.length()).map { a.optString(it) }.toMutableList() }
                ?: mutableListOf()
            effortOptionsExt = o.optJSONArray("effortOptionsExt")?.let { a -> (0 until a.length()).map { a.optString(it) }.toMutableList() }
                ?: mutableListOf()
            effortDefault = o.optString("effortDefault"); vision = o.optBoolean("vision", true)
            ideChatCapable = o.optBoolean("ideChatCapable"); ideFunction = o.optString("ideFunction", "chat_v3")
            maxModelName = o.optString("maxModelName")
            rateBase = o.optDouble("rateBase", 0.0)
            rateActivity = o.optDouble("rateActivity", 0.0)
            rateActivityBefore = o.optDouble("rateActivityBefore", 0.0)
            rateActivityMember = o.optDouble("rateActivityMember", 0.0)
            rateMember = o.optDouble("rateMember", 0.0)
            memberDiscountOff = o.optDouble("memberDiscountOff", 0.0)
            activityType = o.optString("activityType")
            offPeakWindows = o.optJSONArray("offPeakWindows")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val w = arr.optJSONObject(i) ?: return@mapNotNull null
                    val days = w.optJSONArray("weekdays")?.let { d ->
                        (0 until d.length()).mapNotNull { d.optInt(it).takeIf { v -> v in 1..7 } }
                    } ?: emptyList()
                    OffPeak(days, w.optInt("start"), w.optInt("end"))
                }.toMutableList()
            } ?: mutableListOf()
        }

        fun listFrom(a: JSONArray?): List<ModelCaps> {
            if (a == null) return emptyList()
            val out = ArrayList<ModelCaps>(a.length())
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { out.add(fromJson(it)) }
            return out
        }
    }
}

object Catalog {
    private val INTERNAL_EXACT = setOf(
        "doubao-for-auto", "glm-4.7", "glm-4.6", "minimax-m2", "minimax-m2.1", "kimi-k2-0905",
        "summary", "fast_apply", "fast_apply_new", "title_generation", "input_optimization", "context_selection"
    )
    private val INTERNAL_PREFIX = listOf(
        "custom_", "search_agent", "browser_use", "computer_use", "file_search", "explore_"
    )

    fun isInternal(name: String): Boolean {
        val n = name.lowercase()
        if (n in INTERNAL_EXACT) return true
        if (n.endsWith("-auto")) return true
        return INTERNAL_PREFIX.any { n.startsWith(it) }
    }

    /** 解析 get_detail_param 的一次响应（function=chat_v3 或 solo_agent）。 */
    fun parse(root: JSONObject, functionName: String): List<ModelCaps> {
        val data = root.optJSONObject("data") ?: root
        val list = data.optJSONArray("config_info_list") ?: return emptyList()
        val out = ArrayList<ModelCaps>()
        for (i in 0 until list.length()) {
            val ci = list.optJSONObject(i) ?: continue
            val configName = ci.optString("config_name")
            if (configName.isBlank()) continue
            if (ci.optBoolean("is_invisible_to_user", false)) continue
            if (!ci.optBoolean("config_switch", true)) continue
            val display = ci.optJSONObject("display_config")
            if (display?.optBoolean("is_custom_model", false) == true) continue
            val parentMax = ci.optBoolean("max_mode", false) || display?.optBoolean("max_mode", false) == true
            val configSource = ci.optInt("config_source", 1)
            if (configSource != 1) continue
            val details = ci.optJSONArray("model_detail_list") ?: continue
            for (j in 0 until details.length()) {
                val d = details.optJSONObject(j) ?: continue
                val c = ModelCaps()
                c.configName = configName
                capsFrom(ci, c)
                capsFrom(d, c)
                c.configName = configName
                c.ideChatCapable = true
                c.ideFunction = d.optString("raw_chat_function").ifBlank { functionName }
                if (isInternal(configName)) continue
                if (c.configSource != 1) continue
                if (parentMax) c.maxMode = true
                val detailModelName = d.optString("model_name")
                if (d.optBoolean("max_mode", false) || detailModelName.endsWith("__max")) {
                    if (c.maxModelName.isBlank()) c.maxModelName = detailModelName
                }
                merge(out, c)
            }
        }
        return out
    }

    private fun num(o: JSONObject?, key: String): Long? {
        if (o == null || !o.has(key)) return null
        return when (val v = o.opt(key)) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }

    private fun boolish(o: JSONObject?, key: String): Boolean {
        if (o == null || !o.has(key)) return false
        return when (val v = o.opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v.lowercase() in setOf("true", "1", "yes")
            else -> false
        }
    }

    private fun jsonObjectOf(v: Any?): JSONObject? = when (v) {
        is JSONObject -> v
        is String -> try { JSONObject(v) } catch (e: Throwable) { null }
        else -> null
    }

    private fun capsFrom(o: JSONObject, c: ModelCaps) {
        fun putStr(key: String, value: String) {
            if (value.isNotBlank()) when (key) {
                "modelName" -> c.modelName = value
                "displayName" -> c.displayName = value
                "provider" -> c.provider = value
            }
        }
        putStr("modelName", o.optString("model_name").ifBlank { o.optString("raw_model_name") })
        putStr("displayName", o.optString("display_model_name").ifBlank { o.optString("display_name") })
        o.optJSONObject("display_config")?.let { d ->
            putStr("displayName", d.optString("display_name"))
            if (d.optBoolean("max_mode", false)) c.maxMode = true
        }
        num(o, "config_source")?.let { c.configSource = it.toInt() }
        putStr("provider", o.optString("provider"))
        if (boolish(o, "max_mode") || boolish(o, "is_dollar_max")) c.maxMode = true

        val cw = o.optJSONObject("context_window_size")
        num(cw, "default")?.let { if (it > 0) c.cwDefault = it }
        cw?.opt("max")?.let { mx ->
            val values = when (mx) {
                is JSONArray -> (0 until mx.length()).mapNotNull { k -> mx.opt(k).let { if (it is Number) it.toLong() else null } }
                is Number -> listOf(mx.toLong())
                else -> emptyList()
            }.filter { it > 0 }
            if (values.isNotEmpty()) c.cwMax = values.toMutableList()
        }
        o.optJSONObject("context_window_tokens")?.let { t ->
            num(t, "dev")?.let { if (it > 0) c.cwDefault = it }
            t.opt("max")?.let { mx ->
                if (mx is Number && mx.toLong() > 0) c.cwMax = mutableListOf(mx.toLong())
            }
        }
        num(o, "prompt_max_tokens")?.let { if (it > 0) c.promptMaxTokens = it }
        num(o, "max_tokens")?.let { if (it > 0) c.maxTokens = it }
        num(o, "max_turn")?.let { if (it > 0) c.maxTurn = it.toInt() }

        // features 可能是 JSON 字符串
        val features = jsonObjectOf(o.opt("features"))
        if (features != null) {
            val cwNode = features.optJSONObject("context_windows")?.optJSONObject("data")
            num(cwNode, "dev_context")?.let { if (it > 0) c.cwDefault = it }
            num(cwNode, "max_context")?.let { if (it > 0) c.cwMax = mutableListOf(it) }
            cwNode?.optJSONArray("max_context_list")?.let { a ->
                val vals = (0 until a.length()).mapNotNull { k -> (a.opt(k) as? Number)?.toLong() }.filter { it > 0 }
                if (vals.isNotEmpty()) c.cwMax = vals.toMutableList()
            }
            num(cwNode, "max_turns")?.let { if (it > 0) c.maxTurn = it.toInt() }
        }

        // 思考档位
        val rec = o.optJSONObject("reasoning_effort_config")
        if (rec != null) {
            val opts = rec.optJSONArray("options")
            val vals = ArrayList<String>()
            if (opts != null) for (k in 0 until opts.length()) {
                val s = opts.optString(k).lowercase()
                if (s.isNotBlank() && s !in vals) vals.add(s)
            }
            if (rec.optBoolean("support_thinking", false) && vals.isNotEmpty()) {
                c.supportThinking = true
                c.effortOptions = vals
                val def = rec.optString("default_level").lowercase()
                c.effortDefault = if (def in vals) def else vals[0]
            }
        }
        val ext = o.optJSONArray("reasoning_effort_options")
        if (ext != null) {
            val vals = ArrayList<String>()
            for (k in 0 until ext.length()) {
                val s = ext.optString(k).lowercase()
                if (s.isNotBlank() && s !in vals) vals.add(s)
            }
            if (vals.isNotEmpty()) {
                c.supportThinking = true
                c.effortOptionsExt = vals
                val def = o.optString("default_reasoning_effort").lowercase()
                if (def.isNotBlank()) c.effortDefault = def
            }
        }

        c.vision = c.vision || detectVision(o, features)
        parseRate(o, c)
    }

    /** 计费倍率：display_contact_config 可能是 JSON 字符串或对象（ModelCatalog.cpp:135-208）。 */
    private fun parseRate(o: JSONObject, c: ModelCaps) {
        val root = jsonObjectOf(o.opt("display_contact_config")) ?: return
        fun num2(node: JSONObject?, key: String): Double? {
            if (node == null || !node.has(key)) return null
            val d = when (val v = node.opt(key)) {
                is Number -> v.toDouble()
                is String -> v.toDoubleOrNull()
                else -> null
            }
            return if (d != null && d > 0) d else null
        }
        val consumption = root.optJSONObject("consumption_rate")
        num2(consumption?.optJSONObject("data") ?: consumption, "rate")?.let { c.rateBase = it }
        val discount = root.optJSONObject("discount")?.optJSONObject("data")
        num2(discount, "consumption_rate")?.let { c.rateMember = it }
        num2(discount, "original_consumption_rate")?.let { if (c.rateBase <= 0) c.rateBase = it }
        num2(discount, "member_discount")?.let { c.memberDiscountOff = it }
        val activity = root.optJSONObject("activity_discount")?.optJSONObject("data")
        val current = activity?.optJSONObject("current")
        num2(current, "consumption_rate")?.let { c.rateActivity = it }
        num2(current, "before_consumption_rate")?.let { c.rateActivityBefore = it }
        num2(activity?.optJSONObject("member"), "after_consumption_rate")?.let { c.rateActivityMember = it }
        current?.optString("discount_type")?.takeIf { it.isNotBlank() }?.let { c.activityType = it }
        val windows = activity?.optJSONObject("off_peak")?.optJSONArray("time_windows")
        if (windows != null) {
            val list = ArrayList<ModelCaps.OffPeak>()
            for (i in 0 until windows.length()) {
                val w = windows.optJSONObject(i) ?: continue
                val start = w.optInt("start_minute", -1)
                val end = w.optInt("end_minute", -1)
                if (start < 0 || end <= start) continue
                val days = w.optJSONArray("weekdays")?.let { d ->
                    (0 until d.length()).mapNotNull { d.optInt(it).takeIf { v -> v in 1..7 } }
                } ?: emptyList()
                list.add(ModelCaps.OffPeak(days, start, end))
            }
            if (list.isNotEmpty()) c.offPeakWindows = list
        }
    }

    private fun detectVision(o: JSONObject, features: JSONObject?): Boolean {
        val flags = listOf(
            "support_vision", "vision_support", "vision_enabled", "support_image",
            "support_image_input", "image_input_enabled", "multimodal", "is_multimodal",
            "support_multimodal", "vision"
        )
        var signal = false
        var value = false
        for (f in flags) {
            if (o.has(f) || features?.has(f) == true) {
                signal = true
                if (boolish(o, f) || boolish(features, f)) value = true
            }
        }
        val arrays = listOf("capabilities", "modalities", "tags", "features_list")
        for (k in arrays) {
            val a = o.optJSONArray(k) ?: features?.optJSONArray(k) ?: continue
            signal = true
            for (i in 0 until a.length()) {
                val s = a.optString(i).lowercase()
                if (s.contains("vision") || s.contains("image") || s.contains("multimodal")) value = true
            }
        }
        return if (!signal) true else value
    }

    private fun merge(list: MutableList<ModelCaps>, c: ModelCaps) {
        val idx = list.indexOfFirst { it.configName.equals(c.configName, ignoreCase = true) }
        if (idx < 0) {
            list.add(c)
            return
        }
        val t = list[idx]
        if (c.modelName.isNotBlank()) {
            if (c.modelName.contains("__dev") || t.modelName.isBlank()) t.modelName = c.modelName
        }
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
        // 倍率字段只在为 0 时填充，闲时窗口只在为空时填充（ModelCatalog.cpp:150-235 合并规则）。
        if (t.rateBase <= 0) t.rateBase = c.rateBase
        if (t.rateActivity <= 0) t.rateActivity = c.rateActivity
        if (t.rateActivityBefore <= 0) t.rateActivityBefore = c.rateActivityBefore
        if (t.rateActivityMember <= 0) t.rateActivityMember = c.rateActivityMember
        if (t.rateMember <= 0) t.rateMember = c.rateMember
        if (t.memberDiscountOff <= 0) t.memberDiscountOff = c.memberDiscountOff
        if (t.activityType.isBlank()) t.activityType = c.activityType
        if (t.offPeakWindows.isEmpty()) t.offPeakWindows = c.offPeakWindows
    }

    /** 生效倍率展示（纯展示用，算法对齐 Upstream.cpp:78-131 modelRateView）。 */
    data class RateView(val rate: Double, val tag: String, val teaser: Boolean, val original: Double)

    /**
     * @param payIdentity 会员身份：0=Free，-1=未知（按非会员处理）。
     */
    fun rateView(c: ModelCaps, payIdentity: Int, atMillis: Long = System.currentTimeMillis()): RateView {
        val member = payIdentity > 0
        val original = if (c.rateActivityBefore > 0) c.rateActivityBefore else c.rateBase
        var effective = original
        var tag = ""
        if (c.rateActivity > 0) {
            val offPeakKind = c.offPeakWindows.isNotEmpty() || c.activityType == "off_peak"
            val label = when (c.activityType) {
                "limited" -> "限时折扣"
                "subsidy" -> "专属补贴"
                else -> if (offPeakKind) "闲时折扣" else "专属补贴"
            }
            val candidate: Double = if (offPeakKind) {
                if (member) {
                    if (c.rateActivityMember > 0) c.rateActivityMember else c.rateActivity
                } else {
                    if (inOffPeak(c, atMillis)) c.rateActivity else 0.0
                }
            } else {
                if (member && c.rateActivityMember in 0.0001..(c.rateActivity - 0.0001)) c.rateActivityMember else c.rateActivity
            }
            if (candidate > 0 && (effective <= 0 || candidate < effective)) {
                effective = candidate
                tag = label
            }
        }
        if (member && c.rateMember > 0 && (effective <= 0 || c.rateMember < effective)) {
            effective = c.rateMember
            tag = ""
        }
        return RateView(effective, tag, !member && c.rateMember > 0, original)
    }

    private fun inOffPeak(c: ModelCaps, atMillis: Long): Boolean {
        if (c.offPeakWindows.isEmpty()) return false
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai")).apply { timeInMillis = atMillis }
        // ISO：周一=1 … 周日=7
        val day = cal.get(java.util.Calendar.DAY_OF_WEEK).let { if (it == java.util.Calendar.SUNDAY) 7 else it - 1 }
        val minute = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        return c.offPeakWindows.any { w ->
            (w.weekdays.isEmpty() || day in w.weekdays) && minute >= w.startMinute && minute < w.endMinute
        }
    }

    /** 供界面/接口使用的一行倍率文案；上游没给倍率时明确标注，不猜测。 */
    fun rateLabel(c: ModelCaps, payIdentity: Int): String {
        if (c.rateBase <= 0 && c.rateActivity <= 0 && c.rateMember <= 0 && c.rateActivityBefore <= 0) return "倍率：上游未提供"
        val v = rateView(c, payIdentity)
        val base = if (v.original > 0) "原价 ${trim(v.original)}x" else ""
        val eff = if (v.rate > 0) "现价 ${trim(v.rate)}x" else ""
        val tag = if (v.tag.isNotBlank()) "（${v.tag}）" else ""
        val teaser = if (v.teaser) " · 会员价 ${trim(c.rateMember)}x" else ""
        return listOf(base, eff + tag).filter { it.isNotBlank() }.joinToString(" → ").ifBlank { "倍率：上游未提供" } + teaser
    }

    fun trim(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')

    fun resolve(name: String): ModelCaps? {
        val list = Store.models
        if (list.isEmpty()) return null
        list.firstOrNull { it.configName.equals(name, ignoreCase = true) }?.let { return it }
        return list.firstOrNull { it.displayName.contains(name, ignoreCase = true) }
            ?: list.firstOrNull { it.configName.contains(name, ignoreCase = true) }
    }

    fun clampEffort(c: ModelCaps, want: String): String {
        if (!c.supportThinking) return ""
        val w = want.lowercase()
        if (w.isBlank()) return c.effortDefault
        val all = c.effortOptions + c.effortOptionsExt
        if (all.isEmpty()) return ""
        return if (w in all) w else ""
    }

    fun clampMax(c: ModelCaps, want: Boolean): Pair<Boolean, Long> {
        if (!want || !c.maxMode) return false to (if (c.cwDefault > 0) c.cwDefault else 200000)
        val best = c.cwMax.maxOrNull() ?: 1000000
        return true to if (best > 0) best else 1000000
    }
}
