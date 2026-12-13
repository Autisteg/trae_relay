package vip.traerelay.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 简单的内存 + 文件日志。GUI 通过 listener 实时读取。 */
object Logs {
    private const val MAX = 400
    val lines = CopyOnWriteArrayList<String>()
    @Volatile var listener: ((String) -> Unit)? = null
    @Volatile var file: File? = null

    fun add(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$ts  $msg"
        lines.add(line)
        while (lines.size > MAX) lines.removeAt(0)
        try {
            file?.appendText(line + "\n")
        } catch (_: Throwable) {
        }
        listener?.invoke(line)
    }

    fun dump(): String = lines.joinToString("\n")
}

object Crypto {
    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    fun sha256Hex(s: String): String = hex(sha256(s.toByteArray(Charsets.UTF_8)))
    fun sha512Hex(s: String): String = hex(MessageDigest.getInstance("SHA-512").digest(s.toByteArray(Charsets.UTF_8)))
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun uuid(): String = UUID.randomUUID().toString()
    fun uuidNoDash(): String = uuid().replace("-", "")
    fun b64url(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    /** public.encoded 本身就是 SubjectPublicKeyInfo DER，等价于 Windows 版拼的前缀结构。 */
    fun publicKeyPem(encoded: ByteArray): String {
        val b64 = Base64.encodeToString(encoded, Base64.NO_WRAP)
        val sb = StringBuilder("-----BEGIN PUBLIC KEY-----\n")
        var i = 0
        while (i < b64.length) {
            sb.append(b64, i, minOf(i + 64, b64.length)).append('\n')
            i += 64
        }
        sb.append("-----END PUBLIC KEY-----\n")
        return sb.toString()
    }

    /** SHA256withECDSA 输出就是协议要求的 DER，不要再手工 raw→DER。 */
    fun sign(privatePkcs8B64: String, content: String): String {
        val der = Base64.decode(privatePkcs8B64, Base64.DEFAULT)
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(der))
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(priv)
        sig.update(content.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(sig.sign(), Base64.NO_WRAP)
    }

    fun aesEncrypt(plain: String): String {
        val key = keyStoreKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun aesDecrypt(blob: String): String {
        val all = Base64.decode(blob, Base64.NO_WRAP)
        val iv = all.copyOfRange(0, 12)
        val ct = all.copyOfRange(12, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyStoreKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    private fun keyStoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        if (ks.containsAlias(ALIAS)) {
            return (ks.getEntry(ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
        }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private const val ALIAS = "trae_relay_store"
}

data class Account(
    var nickname: String = "",
    var userId: String = "",
    var accessToken: String = "",
    var refreshToken: String = "",
    var expiredTs: Long = 0,
    var clientId: String = "ono9krqynydwx5",
    var host: String = "https://api.trae.cn",
    var deviceId: String = "",
    var machineId: String = "",
    var deviceInfo: String = "",
    var privateKey: String = "",
    var edition: String = "cn",
    var lastUsed: Long = 0,
    /** 请求设备注册资料（deviceId/installId/pcUuid/mac/activated），对应上游 requestDevice。 */
    var requestDevice: JSONObject = JSONObject()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("requestDevice", requestDevice)
        put("nickname", nickname); put("userId", userId); put("accessToken", accessToken)
        put("refreshToken", refreshToken); put("expiredTs", expiredTs); put("clientId", clientId)
        put("host", host); put("deviceId", deviceId); put("machineId", machineId)
        put("deviceInfo", deviceInfo); put("privateKey", privateKey)
        put("edition", edition); put("lastUsed", lastUsed)
    }

    companion object {
        fun fromJson(o: JSONObject): Account = Account().apply {
            nickname = o.optString("nickname"); userId = o.optString("userId")
            accessToken = o.optString("accessToken"); refreshToken = o.optString("refreshToken")
            expiredTs = o.optLong("expiredTs"); clientId = o.optString("clientId", "ono9krqynydwx5")
            host = o.optString("host", "https://api.trae.cn"); deviceId = o.optString("deviceId")
            machineId = o.optString("machineId"); deviceInfo = o.optString("deviceInfo")
            privateKey = o.optString("privateKey"); edition = o.optString("edition", "cn")
            lastUsed = o.optLong("lastUsed")
            requestDevice = o.optJSONObject("requestDevice") ?: JSONObject()
        }
    }
}

data class Config(
    var port: Int = 8317,
    var allowLan: Boolean = false,
    var allowAnyKey: Boolean = false,
    var apiKey: String = "",
    var ideVersion: String = "3.3.102",
    var ideVersionCode: String = "20260916",
    var maxConcurrent: Int = 2,
    var logEnabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("port", port); put("allowLan", allowLan); put("allowAnyKey", allowAnyKey)
        put("apiKey", apiKey); put("ideVersion", ideVersion)
        put("ideVersionCode", ideVersionCode); put("maxConcurrent", maxConcurrent)
        put("logEnabled", logEnabled)
    }

    companion object {
        fun fromJson(o: JSONObject): Config = Config().apply {
            port = o.optInt("port", 8317); allowLan = o.optBoolean("allowLan", false)
            allowAnyKey = o.optBoolean("allowAnyKey", false); apiKey = o.optString("apiKey")
            ideVersion = o.optString("ideVersion", "3.3.102").ifBlank { "3.3.102" }
            ideVersionCode = o.optString("ideVersionCode", "20260916").ifBlank { "20260916" }
            maxConcurrent = o.optInt("maxConcurrent", 2).coerceIn(1, 8)
            logEnabled = o.optBoolean("logEnabled", true)
        }
    }
}

/** 配置 + 账号 + 模型缓存，账号与模型用 Android Keystore AES-GCM 加密落盘。 */
object Store {
    private lateinit var dir: File
    private val lock = Any()

    @Volatile var config: Config = Config()
        private set

    @Volatile var account: Account? = null
        private set

    @Volatile var models: List<ModelCaps> = emptyList()
        private set
    @Volatile var modelsError: String = ""
    @Volatile var modelsAt: Long = 0

    /** 个人积分余额；null 表示未知（未查询或企业账号不支持）。 */
    @Volatile var credits: Double? = null
    @Volatile var creditsAt: Long = 0
    @Volatile var creditsError: String = ""

    /** 签到状态：""=未知，checkedIn=今日已签到，claimed=本次领取成功，error=失败。 */
    @Volatile var checkinState: String = ""
    @Volatile var checkinMessage: String = ""

    /** 会员身份（user_pay_identity）：-1 未知，0 Free。 */
    @Volatile var payIdentity: Int = -1

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "relay").apply { mkdirs() }
        Logs.file = File(dir, "relay.log")
        loadConfig()
        loadAccount()
        loadModels()
    }

    private fun cfgFile() = File(dir, "config.json")
    private fun accFile() = File(dir, "account.enc")
    private fun modelFile() = File(dir, "models.json")

    private fun loadConfig() {
        synchronized(lock) {
            config = try {
                val f = cfgFile()
                if (f.exists()) Config.fromJson(JSONObject(f.readText())) else Config()
            } catch (e: Throwable) {
                Config()
            }
            if (config.apiKey.isBlank()) {
                config.apiKey = "sk-trae-" + Crypto.uuidNoDash().take(24)
                saveConfig()
            }
        }
    }

    fun saveConfig() {
        synchronized(lock) {
            try {
                cfgFile().writeText(config.toJson().toString(2))
            } catch (e: Throwable) {
                Logs.add("保存配置失败: ${e.message}")
            }
        }
    }

    fun updateConfig(block: (Config) -> Unit) {
        synchronized(lock) {
            block(config)
            saveConfig()
        }
    }

    private fun loadAccount() {
        synchronized(lock) {
            val f = accFile()
            account = if (f.exists()) {
                try {
                    val loaded = Account.fromJson(JSONObject(Crypto.aesDecrypt(f.readText())))
                    // v0.22/v0.23：加载时准备请求设备；失败则停止启用该账号，
                    // 不保留旧 ID，避免把机器编号或空值当作设备 ID 发出。
                    if (!RequestDevice.validId(loaded.deviceId) || !loaded.requestDevice.optBoolean("activated", false)) {
                        try {
                            if (RequestDevice.ensure(loaded, config)) persistAccount(loaded)
                        } catch (e: Throwable) {
                            Logs.add("设备注册失败，账号未启用：${e.message}")
                            return@synchronized
                        }
                    }
                    Logs.add("请求设备：${loaded.deviceId}（${if (loaded.requestDevice.optBoolean("activated", false)) "已激活" else "未激活"}）")
                    loaded
                } catch (e: Throwable) {
                    Logs.add("读取账号失败: ${e.message}")
                    null
                }
            } else null
        }
    }

    /** 直接把账号写入加密文件，不改变内存中的活动账号。 */
    private fun persistAccount(a: Account) {
        try {
            accFile().writeText(Crypto.aesEncrypt(a.toJson().toString()))
        } catch (e: Throwable) {
            Logs.add("写入账号失败: ${e.message}")
        }
    }

    fun saveAccount(a: Account?) {
        synchronized(lock) {
            account = a
            try {
                if (a == null) {
                    accFile().delete()
                } else {
                    accFile().writeText(Crypto.aesEncrypt(a.toJson().toString()))
                }
            } catch (e: Throwable) {
                Logs.add("保存账号失败: ${e.message}")
            }
        }
    }

    fun loadModels() {
        synchronized(lock) {
            try {
                val f = modelFile()
                if (f.exists()) {
                    val root = JSONObject(f.readText())
                    models = ModelCaps.listFrom(root.optJSONArray("data") ?: JSONArray())
                    modelsAt = root.optLong("at")
                    modelsError = root.optString("error")
                }
            } catch (e: Throwable) {
                Logs.add("读取模型缓存失败: ${e.message}")
            }
        }
    }

    fun saveModels(list: List<ModelCaps>, error: String) {
        synchronized(lock) {
            models = list
            modelsError = error
            modelsAt = System.currentTimeMillis() / 1000
            try {
                val arr = JSONArray()
                list.forEach { arr.put(it.toJson()) }
                modelFile().writeText(
                    JSONObject().put("data", arr).put("at", modelsAt).put("error", error).toString()
                )
            } catch (e: Throwable) {
                Logs.add("写入模型缓存失败: ${e.message}")
            }
        }
    }

    /** 诊断用：保存最近一次大请求体，方便复现客户端调用（仅本机，覆盖写入）。 */
    fun saveLastRequest(body: String) {
        try {
            if (body.length > 40000) File(dir, "last_request.json").writeText(body)
        } catch (_: Throwable) {
        }
    }
}

/** 生成/读取设备密钥与 DeviceInfo（网页登录与刷新共用）。 */
object Device {
    const val CLIENT_ID = "ono9krqynydwx5"
    const val DEFAULT_HOST = "https://api.trae.cn"

    data class Keys(val privatePkcs8B64: String, val publicPem: String)

    fun generate(): Keys {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val priv = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP)
        return Keys(priv, Crypto.publicKeyPem(kp.public.encoded))
    }

    fun deviceInfo(cfg: Config, publicPem: String): JSONObject {
        val deviceId = Crypto.uuid()
        val machineId = Crypto.sha512Hex(Crypto.uuid())
        return JSONObject().apply {
            put("DeviceID", deviceId)
            put("MachineID", machineId)
            put("PlatformCode", "IDE_PC")
            put("DeviceType", "PC")
            put("DeviceName", "TraeRelay")
            put("DeviceModel", "")
            put("DeviceBrand", "")
            put("DeviceCPU", "")
            put("OSInfo", "Windows")
            put("OSVersion", "")
            put("ClientVersion", cfg.ideVersion.ifBlank { "3.4.0" })
            put("DevicePublicKey", publicPem)
        }
    }

    fun parseExpiry(raw: String): Long {
        if (raw.isBlank()) return 0
        val t = raw.trim()
        t.toDoubleOrNull()?.let { v ->
            return if (v > 1e12) (v / 1000).toLong() else v.toLong()
        }
        // ISO 8601，按 UTC 解释后加偏移
        return try {
            val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2}):(\\d{2})(?:\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})?$")
                .find(t) ?: return 0
            val g = m.groupValues
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
            }
            var ts = cal.timeInMillis / 1000
            val zone = g[7]
            if (zone.isNotEmpty() && zone != "Z") {
                val sign = if (zone[0] == '-') -1 else 1
                val hh = zone.substring(1, 3).toIntOrNull() ?: 0
                val mm = zone.substring(if (zone.length > 5) 4 else 3).toIntOrNull() ?: 0
                ts -= sign * (hh * 3600L + mm * 60L)
            }
            ts
        } catch (e: Throwable) {
            0
        }
    }

    fun needsRefresh(a: Account): Boolean {
        if (a.refreshToken.isBlank()) return false
        if (a.expiredTs == 0L) return true
        return System.currentTimeMillis() / 1000 >= a.expiredTs - 1800
    }
}

fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")
fun JSONObject.obj(key: String): JSONObject? = optJSONObject(key)
fun JSONObject.arr(key: String): JSONArray? = optJSONArray(key)
fun BigInteger.toHex(): String = toString(16)
