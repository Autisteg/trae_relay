package vip.traerelay.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号侧上游接口：每日签到与个人积分余额。
 *
 * 逐条对齐 Windows 版 src/accounts/AccountPool.cpp：doCheckin (820-895)、refreshCredits (318-350)，
 * 以及 src/common/Crypto.cpp:41 checkinDeviceId。
 *
 * 关键点：
 *  - 签到只对个人账号（非 SaaS）且 userId 非空。
 *  - 签到请求体是 {"req_source": 1|2}，不使用 device_id 字段；设备号写在 x-device-id 头上。
 *  - 已签到 / 9095 等业务码不当作失败；超时后不盲目重放 claim。
 *  - 积分优先取 usage_summary.total_amount（总量口径，签到前后相减即为本次获得）。
 */
object AccountApi {

    /** 100000000000000 + (uint64be(SHA256("TraeRelay-checkin-probe:" + userId)[0..8]) % 900000000000000)。 */
    fun checkinDeviceId(userId: String): String {
        require(userId.isNotEmpty()) { "Missing checkin user ID" }
        val digest = Crypto.sha256(("TraeRelay-checkin-probe:" + userId).toByteArray(Charsets.UTF_8))
        // 取前 8 字节按大端拼成无符号 64 位再取模；用 BigInteger 避免 Long 溢出。
        val v = java.math.BigInteger(1, digest.copyOfRange(0, 8))
        val mod = v.mod(java.math.BigInteger.valueOf(900000000000000L))
        return java.math.BigInteger.valueOf(100000000000000L).add(mod).toString()
    }

    fun isPersonal(a: Account): Boolean = !isSaas(a)

    private fun isSaas(a: Account): Boolean = a.edition.lowercase() in setOf("saas", "enterprise")

    fun host(a: Account): String {
        val h = a.host.trim()
        return if (h.startsWith("http")) h.trimEnd('/') else Device.DEFAULT_HOST
    }

    /** 账号接口前顺手续期令牌，失败不阻塞查询。 */
    fun ensureFresh(a: Account, cfg: Config) {
        try {
            Upstream.ensureFresh(a, cfg)
        } catch (e: Throwable) {
            Logs.add("令牌刷新失败，继续使用旧令牌：${e.message}")
        }
    }

    private fun post(
        a: Account,
        cfg: Config,
        path: String,
        body: JSONObject,
        extraHeaders: Map<String, String> = emptyMap()
    ): JSONObject? {
        val headers = Upstream.ideHeaders(a, cfg, sse = false).toMutableMap()
        headers["x-request-id"] = Crypto.uuid()
        extraHeaders.forEach { (k, v) -> headers[k] = v }
        val r = Http.post(host(a) + path, headers, body.toString(), 20000)
        if (r.code == 0) {
            Logs.add("$path 网络失败：${r.body.take(200)}")
            return null
        }
        if (r.code !in 200..299) {
            Logs.add("$path HTTP ${r.code}：${r.body.take(200)}")
            return null
        }
        return try {
            JSONObject(r.body)
        } catch (e: Throwable) {
            Logs.add("$path 响应不是合法 JSON")
            null
        }
    }

    // ---------------- 通用深度扫描 ----------------

    private fun findNumber(node: Any?, keys: Set<String>, depth: Int = 0): Double? {
        if (depth > 10) return null
        when (node) {
            is JSONObject -> {
                for (k in keys) {
                    if (!node.has(k) || node.isNull(k)) continue
                    val d = when (val v = node.opt(k)) {
                        is Number -> v.toDouble()
                        is String -> v.toDoubleOrNull()
                        else -> null
                    }
                    if (d != null) return d
                }
                for (k in node.keys()) findNumber(node.opt(k), keys, depth + 1)?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                findNumber(node.opt(i), keys, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun findBoolean(node: Any?, keys: Set<String>, depth: Int = 0): Boolean? {
        if (depth > 10) return null
        when (node) {
            is JSONObject -> {
                for (k in keys) {
                    if (!node.has(k) || node.isNull(k)) continue
                    when (val v = node.opt(k)) {
                        is Boolean -> return v
                        is Number -> return v.toInt() != 0
                        is String -> if (v.lowercase() in setOf("true", "1", "yes")) return true
                    }
                }
                for (k in node.keys()) findBoolean(node.opt(k), keys, depth + 1)?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                findBoolean(node.opt(i), keys, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun findCode(node: Any?, depth: Int = 0): Int? {
        if (depth > 10) return null
        if (node is JSONObject) {
            val direct = node.opt("code")
            val v = when (direct) {
                is Number -> direct.toInt()
                is String -> direct.toIntOrNull()
                else -> null
            }
            if (v != null) return v
            for (k in node.keys()) findCode(node.opt(k), depth + 1)?.let { return it }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) findCode(node.opt(i), depth + 1)?.let { return it }
        }
        return null
    }

    // ---------------- 积分 ----------------

    /**
     * 积分取「剩余」而非「总量」，三级来源与 Windows 版 AccountPool.cpp:134-240 一致：
     *  1) usage_summary.remaining_amount / available_amount（优先），否则 total_amount - consumed_amount
     *  2) cn_credits_remain_info / credits_remain_info / creditsRemainInfo 下的 ide_credits / remaining_amount
     *  3) user_entitlement_pack_list：Σ max(0, quota.credits_limit - usage.credits_amount)，跳过已过期与权益包
     */
    fun parseCredits(root: JSONObject): Double? {
        usageSummaryCredits(root)?.let { return it }
        creditsEventCredits(root)?.let { return it }
        creditsPackCredits(root)?.let { return it }
        return null
    }

    /** 数字或纯数字字符串。 */
    private fun asNumber(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun usageSummaryCredits(node: Any?, depth: Int = 0): Double? {
        if (depth > 8) return null
        if (node is JSONObject) {
            val summary = node.optJSONObject("usage_summary")
            if (summary != null) {
                (asNumber(summary.opt("remaining_amount")) ?: asNumber(summary.opt("available_amount")))
                    ?.let { return it.coerceAtLeast(0.0) }
                val total = asNumber(summary.opt("total_amount"))
                val used = asNumber(summary.opt("consumed_amount"))
                if (total != null && used != null) return (total - used).coerceAtLeast(0.0)
            }
            for (k in node.keys()) usageSummaryCredits(node.opt(k), depth + 1)?.let { return it }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) usageSummaryCredits(node.opt(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun creditsEventCredits(node: Any?, depth: Int = 0): Double? {
        if (depth > 10) return null
        if (node is JSONObject) {
            for (key in listOf("cn_credits_remain_info", "credits_remain_info", "creditsRemainInfo")) {
                val info = node.optJSONObject(key) ?: continue
                for (field in listOf("ide_credits", "ideCredits", "remaining_amount", "available_amount")) {
                    asNumber(info.opt(field))?.let { return it.coerceAtLeast(0.0) }
                }
            }
            for (field in listOf("ide_credits", "ideCredits")) {
                asNumber(node.opt(field))?.let { return it.coerceAtLeast(0.0) }
            }
            for (k in node.keys()) creditsEventCredits(node.opt(k), depth + 1)?.let { return it }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) creditsEventCredits(node.opt(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun creditsPackCredits(node: Any?, depth: Int = 0): Double? {
        if (depth > 8) return null
        if (node is JSONObject) {
            val packs = node.optJSONArray("user_entitlement_pack_list")
            if (packs != null && packs.length() > 0) {
                val now = System.currentTimeMillis() / 1000
                var sum = 0.0
                var found = false
                for (i in 0 until packs.length()) {
                    val item = packs.optJSONObject(i) ?: continue
                    val base = item.optJSONObject("entitlement_base_info") ?: continue
                    var expiry = (asNumber(item.opt("expire_time")) ?: 0.0).toLong()
                    if (expiry == 0L) expiry = (asNumber(base.opt("end_time")) ?: 0.0).toLong()
                    if (expiry > 0 && expiry <= now) continue
                    val quota = base.optJSONObject("quota") ?: continue
                    val limit = asNumber(quota.opt("credits_limit")) ?: continue
                    if (limit < 0) continue // 权益包，不是积分包
                    val usage = item.optJSONObject("usage") ?: base.optJSONObject("usage")
                    val used = asNumber(usage?.opt("credits_amount")) ?: 0.0
                    sum += (limit - used).coerceAtLeast(0.0)
                    found = true
                }
                if (found) return sum
            }
            for (k in node.keys()) creditsPackCredits(node.opt(k), depth + 1)?.let { return it }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) creditsPackCredits(node.opt(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun deepObject(node: Any?, key: String, depth: Int = 0): JSONObject? {
        if (depth > 10) return null
        if (node is JSONObject) {
            if (node.optJSONObject(key) != null) return node.optJSONObject(key)
            for (k in node.keys()) deepObject(node.opt(k), key, depth + 1)?.let { return it }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) deepObject(node.opt(i), key, depth + 1)?.let { return it }
        }
        return null
    }

    /** 查询个人积分余额；失败返回 null 并写入 creditsError。 */
    fun refreshCredits(a: Account, cfg: Config): Double? {
        if (!isPersonal(a)) {
            Store.creditsError = "企业账号不提供个人积分"
            Store.credits = null
            return null
        }
        val body = JSONObject().put("require_usage", true).put("req_source", 0)
        val root = post(a, cfg, "/trae/api/v2/pay/ide_user_ent_usage", body)
        if (root == null) {
            Store.creditsError = "积分查询失败"
            return null
        }
        val code = findCode(root)
        if (code != null && code != 0) {
            Store.creditsError = "积分查询业务错误 $code"
            return null
        }
        val value = parseCredits(root)
        if (value == null) {
            Store.creditsError = "响应里没有可识别积分字段"
            return null
        }
        val clamped = value.coerceAtLeast(0.0)
        Store.credits = clamped
        Store.creditsAt = System.currentTimeMillis() / 1000
        Store.creditsError = ""
        return clamped
    }

    /** 签到前后用的总量查询；失败返回 null。 */
    private fun totalAmount(a: Account, cfg: Config): Double? {
        val root = post(a, cfg, "/trae/api/v2/pay/ide_user_ent_usage",
            JSONObject().put("require_usage", true).put("req_source", 0)) ?: return null
        val code = findCode(root)
        if (code != null && code != 0) return null
        // 用总量口径比较签到前后；上游若没给总量，退回剩余积分口径。
        return deepObject(root, "usage_summary")?.let { s ->
            (s.opt("total_amount") as? Number)?.toDouble()
        } ?: parseCredits(root)
    }

    // ---------------- 签到 ----------------

    /** 签到状态：1=已签到，2=未签到，-1=查询失败，-2=设备/账号被拒。 */
    fun checkinStatus(a: Account, cfg: Config): Int {
        if (isSaas(a) || a.userId.isEmpty()) return -1
        val body = JSONObject().put("req_source", 1)
        val headers = mapOf("x-device-id" to checkinDeviceId(a.userId))
        val root = post(a, cfg, "/trae/api/v2/ug/checkin_credits/status", body, headers) ?: return -1
        return stateOf(root)
    }

    private fun stateOf(root: JSONObject): Int {
        val code = findCode(root)
        if (code != null && code != 0) return if (code == 9095) -2 else -1
        val checked = findBoolean(root, setOf("checked_in", "checkedIn", "is_checked_in", "isCheckedIn", "has_checked_in"))
            ?: return -1
        if (!checked) return 2
        val flag = root.opt("checked_in")
        if (flag is Boolean && !flag) return -2
        return 1
    }

    /**
     * 领取今日签到积分。`Store.checkinState` ∈ {claimed, checkedIn, error}。
     * 返回是否处于「已领取 / 已签到」状态。
     */
    fun claim(a: Account, cfg: Config): Boolean {
        if (isSaas(a) || a.userId.isEmpty()) {
            Store.checkinState = "error"
            Store.checkinMessage = if (isSaas(a)) "企业账号不支持签到" else "账号信息不完整，请重新登录"
            return false
        }
        val body = JSONObject().put("req_source", 1)
        val headers = mapOf("x-device-id" to checkinDeviceId(a.userId))
        val status0 = checkinStatus(a, cfg)
        when (status0) {
            1 -> {
                Store.checkinState = "checkedIn"
                Store.checkinMessage = "今日已签到"
                refreshCredits(a, cfg)
                return true
            }
            -2 -> {
                Store.checkinState = "error"
                Store.checkinMessage = "签到被拒绝（设备校验 9095），上游可能要求真实设备号"
                return false
            }
            -1 -> {
                Store.checkinState = "error"
                Store.checkinMessage = "签到状态查询失败，请稍后重试"
                return false
            }
        }
        val before = totalAmount(a, cfg)
        val root = post(a, cfg, "/trae/api/v2/ug/checkin_credits/claim", body, headers)
        if (root == null) {
            // 超时不重放 claim，只回查状态确认是否其实成功。
            val confirm = checkinStatus(a, cfg)
            if (confirm == 1) {
                Store.checkinState = "checkedIn"
                Store.checkinMessage = "签到已完成（请求超时，已确认到账）"
                refreshCredits(a, cfg)
                return true
            }
            Store.checkinState = "error"
            Store.checkinMessage = "签到请求失败（网络或超时）"
            return false
        }
        val code = findCode(root)
        if (code != null && code != 0) {
            Store.checkinState = if (code == 9095) "error" else "error"
            Store.checkinMessage = if (code == 9095)
                "签到被拒绝（设备校验 9095）"
            else
                "签到被拒绝（业务码 $code）：${root.optString("message").take(120)}"
            Logs.add(Store.checkinMessage)
            return false
        }
        val confirmed = checkinStatus(a, cfg) == 1
        val after = totalAmount(a, cfg)
        refreshCredits(a, cfg)
        val gained = if (before != null && after != null && after > before) after - before else null
        Store.checkinState = "claimed"
        Store.checkinMessage = when {
            gained != null -> "签到成功，获得 ${fmt(gained)} 积分"
            confirmed -> "签到成功"
            else -> "签到已提交，积分到账待确认"
        }
        Logs.add(Store.checkinMessage)
        return true
    }

    /** 会员身份：0=Free，1=Pro，2=Pro+，3=Ultra，4=Trial，5=Lite，100=Express；-1=未知。 */
    fun payIdentity(a: Account, cfg: Config): Int {
        val body = JSONObject().put("trae_client", "IDE")
            .put("device_id", a.deviceId.ifBlank { a.machineId })
        val root = post(a, cfg, "/trae/api/v2/pay/ide_user_pay_status", body) ?: return -1
        val v = root.opt("user_pay_identity")
        val id = when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: -1
            else -> -1
        }
        if (id >= 0) Store.payIdentity = id
        return id
    }

    fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(java.util.Locale.US, "%.1f", v)
}
