package vip.traerelay.app

import org.json.JSONObject

/**
 * 请求设备注册，移植自上游 Windows 版 v0.22/v0.23：
 *   include/accounts/RequestDevice.h
 *   src/accounts/RequestDevice.cpp
 *
 * 要点：
 *  - 请求头里的 x-device-id 必须是纯数字、非全零、长度 ≤ 20 的上游注册设备号。
 *  - 复用已保存并已激活的注册资料；缺失时按账号注册并激活，随后持久化。
 *  - 注册或激活失败时抛出异常并停止启用账号，不发送伪造的设备 ID。
 *  - 逻辑设备按账号固定（edition + userId 派生），同一账号重新登录仍复用同一份资料。
 */
object RequestDevice {

    /** 上游认可的设备号格式：纯数字、非空、长度不超过 20、非全零。 */
    fun validId(id: String): Boolean {
        if (id.isEmpty() || id.length > 20) return false
        if (id.any { it !in '0'..'9' }) return false
        return id.any { it != '0' }
    }

    private const val REGISTER_URL = "https://log.snssdk.com/service/2/desktop/device_register/"
    private const val ACTIVATE_URL = "https://log.snssdk.com/service/2/app_alert_check/"
    private const val AID = 787976

    /** 设备注册服务请求：固定 UA，非 2xx 或非 JSON 对象都视为失败。 */
    private fun request(method: String, url: String, body: String?): JSONObject {
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to "TraeClient/TTNet"
        )
        val resp = if (method == "GET") Http.get(url, headers, 30000) else Http.post(url, headers, body ?: "", 30000)
        if (resp.code !in 200..299) {
            throw IllegalStateException("设备注册服务请求失败，HTTP ${resp.code}" +
                if (resp.code == 0) "（${resp.body.take(160)}）" else "")
        }
        val json = try {
            JSONObject(resp.body)
        } catch (e: Throwable) {
            throw IllegalStateException("设备注册服务响应格式错误")
        }
        return json
    }

    /**
     * 按账号派生稳定的 pcUuid 与 mac；同一账号重新登录得到同一份资料。
     * 与 OAuth DeviceInfo、设备私钥完全独立。
     */
    private fun deriveProfile(edition: String, userId: String): Pair<String, String> {
        val seed = Crypto.sha512Hex("TraeRelay/request-device/v1|$edition|$userId")
        val uuid = seed.substring(0, 8) + "-" + seed.substring(8, 12) + "-4" + seed.substring(13, 16) +
            "-8" + seed.substring(17, 20) + "-" + seed.substring(20, 32)
        val mac = StringBuilder("02")
        for (i in 32 until 42 step 2) mac.append(':').append(seed, i, i + 2)
        return uuid to mac.toString()
    }

    /**
     * 确保账号具备可用的请求设备 ID。
     *
     * @param account 需要准备设备资料的账号；会直接改写 deviceId 与 requestDevice。
     * @return 账号资料是否被更新（调用方据此决定是否落盘）。
     * @throws IllegalStateException 注册/激活失败时抛出，调用方必须停止启用该账号。
     */
    fun ensure(account: Account, cfg: Config): Boolean {
        val profile = account.requestDevice
        val savedId = profile.optString("deviceId")
        val savedInstall = profile.optString("installId")
        if (validId(savedId) && validId(savedInstall) && profile.optBoolean("activated", false)) {
            val changed = account.deviceId != savedId
            account.deviceId = savedId
            return changed
        }
        if (account.userId.isEmpty()) throw IllegalStateException("设备注册缺少账号标识")

        val edition = account.edition.ifBlank { "cn" }
        if (profile.optString("pcUuid").isEmpty()) {
            val (uuid, mac) = deriveProfile(edition, account.userId)
            profile.put("pcUuid", uuid)
            profile.put("mac", mac)
        }

        var version = cfg.ideVersion.ifBlank { "3.4.32" }
        if (version.any { it !in '0'..'9' && it != '.' }) {
            throw IllegalStateException("设备注册需要数字点分格式的 IDE 版本")
        }
        // 安卓没有 Windows 版本信息，沿用与请求头一致的固定系统标识。
        val os = "10.0.22631"
        val query = "?aid=$AID&channel=stable&os=Windows&os_version=$os" +
            "&device_platform=PC&version_code=$version" +
            "&pc_uuid=${profile.optString("pcUuid")}&pc_serial="

        if (!validId(savedId) || !validId(savedInstall)) {
            val header = JSONObject().apply {
                put("device_id", 0); put("install_id", 0); put("aid", AID)
                put("os", "Windows"); put("device_platform", "PC")
                put("mc", profile.optString("mac")); put("channel", "stable")
                put("package", "com.trae.app"); put("language", "zh-CN")
                put("app_version", version); put("os_version", os); put("device_model", "PC")
                put("time_zone", 8); put("tz_name", "Asia/Shanghai"); put("tz_offset", 28800)
                put("app_region", "CN"); put("app_language", "zh-CN"); put("display_name", "Trae CN")
                put("pc_uuid", profile.optString("pcUuid")); put("pc_serial", "")
            }
            val body = JSONObject()
                .put("header", header)
                .put("magic_tag", "ss_app_log")
                .put("_gen_time", System.currentTimeMillis())
            val registered = request("POST", REGISTER_URL + query, body.toString())
            val deviceId = registered.optString("device_id_str")
            val installId = registered.optString("install_id_str")
            if (!validId(deviceId) || !validId(installId)) {
                throw IllegalStateException("设备注册未返回有效的设备 ID")
            }
            profile.put("deviceId", deviceId)
            profile.put("installId", installId)
            profile.put("activated", false)
        }

        val activated = request(
            "GET",
            ACTIVATE_URL + query + "&app_name=Trae%20CN&device_id=${profile.optString("deviceId")}" +
                "&iid=${profile.optString("installId")}",
            null
        )
        if (activated.optString("message") != "success" && !activated.optBoolean("is_activated", false)) {
            throw IllegalStateException("设备激活失败，请稍后重试")
        }
        profile.put("activated", true)
        account.requestDevice = profile
        account.deviceId = profile.optString("deviceId")
        return true
    }
}
