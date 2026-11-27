package vip.traerelay.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var accountView: TextView
    private lateinit var modelsView: TextView
    private lateinit var keyView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var portEdit: EditText
    private lateinit var lanSwitch: Switch

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(applicationContext)
        buildUi()
        Logs.listener = { line ->
            handler.post {
                logView.append(line + "\n")
                while (logView.lineCount > 300) {
                    val text = logView.text.toString()
                    val idx = text.indexOf('\n')
                    if (idx < 0) break
                    logView.setText(text.substring(idx + 1))
                }
                (logScroll)?.fullScroll(View.FOCUS_DOWN)
            }
        }
        logView.text = Logs.lines.joinToString("\n").ifBlank { "（暂无日志）" }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
        ensureBatteryWhitelist()
    }

    /** ColorOS / MIUI 等会即时冻结后台进程，必须让系统别优化本应用，否则服务会卡住不 accept。 */
    private fun ensureBatteryWhitelist() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                i.data = android.net.Uri.parse("package:$packageName")
                startActivity(i)
            }
        } catch (e: Throwable) {
            Logs.add("请求忽略电池优化失败：${e.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        Store.init(applicationContext)
        portEdit.setText(Store.config.port.toString())
        lanSwitch.isChecked = Store.config.allowLan
        refreshStatus()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        Logs.listener = null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.WHITE)
        }
        val scroll = ScrollView(this)
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)

        root.addView(label("Trae Relay", 22f, true))
        root.addView(label("手机上的 Trae → OpenAI 兼容接口", 13f, false).apply {
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, dp(2), 0, dp(12))
        })

        statusView = label("", 15f, true)
        root.addView(statusView)

        keyView = label("", 12f, false).apply { setTextIsSelectable(true) }
        root.addView(keyView)

        root.addView(row(
            button("复制 API Key") { copyKey() },
            button("网页登录") {
                startActivity(Intent(this@MainActivity, LoginActivity::class.java))
            }
        ))

        root.addView(section("服务设置"))
        val portRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        portRow.addView(label("端口", 14f, false).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(8), 0)
        })
        portEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Store.config.port.toString())
            textSize = 14f
        }
        portRow.addView(portEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(portRow)

        lanSwitch = Switch(this).apply {
            text = "允许局域网访问（0.0.0.0）"
            textSize = 14f
            isChecked = Store.config.allowLan
        }
        root.addView(lanSwitch)

        root.addView(row(
            button("启动服务") { startServiceNow() },
            button("停止服务") { stopServiceNow() }
        ))
        root.addView(row(
            button("系统后台设置") { openAppSettings() },
            button("复制 Base URL") { copyBaseUrl() }
        ))

        root.addView(section("账号"))
        accountView = label("", 13f, false)
        root.addView(accountView)
        root.addView(row(
            button("立即签到领积分") { checkinNow() },
            button("刷新积分") { refreshCredits() }
        ))
        root.addView(row(
            button("刷新模型目录") { refreshModels() },
            button("查看模型倍率") { showModelRates() }
        ))
        root.addView(row(
            button("退出登录") { logout() }
        ))

        root.addView(section("模型"))
        modelsView = label("", 13f, false)
        root.addView(modelsView)

        root.addView(section("日志"))
        logScroll = ScrollView(this)
        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.parseColor("#F5F5F5"))
        }
        logScroll.addView(logView)
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280)))

        root.addView(label(
            "客户端配置：Base URL = http://127.0.0.1:<端口>/v1 ，API Key 见上方。\n" +
                "手机本机使用 127.0.0.1；其他设备用手机局域网 IP（需开启局域网访问）。\n" +
                "仅监听 HTTP，请在可信网络内使用。",
            12f, false
        ).apply {
            setTextColor(Color.parseColor("#777777"))
            setPadding(0, dp(16), 0, dp(24))
        })
    }

    private fun label(text: String, size: Float, bold: Boolean): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun section(title: String): TextView = label(title, 14f, true).apply {
        setPadding(0, dp(18), 0, dp(6))
        setTextColor(Color.parseColor("#333333"))
    }

    private fun button(text: String, action: () -> Unit): Button = Button(this).apply {
        this.text = text
        textSize = 13f
        setOnClickListener { action() }
    }

    private fun row(vararg children: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, dp(4))
        children.forEach { addView(it) }
    }

    private fun refreshStatus() {
        val cfg = Store.config
        val running = RelayService.running
        statusView.text = if (running) "● 服务运行中" else "○ 服务未启动"
        statusView.setTextColor(if (running) Color.parseColor("#1B8A3A") else Color.parseColor("#999999"))
        keyView.text = "Base URL: http://${if (cfg.allowLan) "0.0.0.0" else "127.0.0.1"}:${cfg.port}/v1\nAPI Key: ${cfg.apiKey}"
        val a = Store.account
        accountView.text = if (a == null) {
            "未登录。点击「网页登录」在授权页完成 Trae 账号登录。"
        } else {
            val exp = if (a.expiredTs > 0) {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(a.expiredTs * 1000))
            } else {
                "未知"
            }
            val creditLine = when {
                !AccountApi.isPersonal(a) -> "积分：企业账号不提供"
                Store.credits != null -> "积分：${AccountApi.fmt(Store.credits!!)}"
                Store.creditsError.isNotBlank() -> "积分：未知（${Store.creditsError}）"
                else -> "积分：未查询"
            }
            val memberLine = when (Store.payIdentity) {
                0 -> "会员档位：Free"
                1 -> "会员档位：Pro"
                2 -> "会员档位：Pro+"
                3 -> "会员档位：Ultra"
                4 -> "会员档位：Trial"
                5 -> "会员档位：Lite"
                100 -> "会员档位：Express"
                else -> "会员档位：未知"
            }
            val checkinLine = if (Store.checkinMessage.isNotBlank()) "\n签到：${Store.checkinMessage}" else ""
            "账号：${a.nickname}\nUserID：${a.userId}\n令牌有效期至：$exp\n设备 ID：${a.deviceId}\n$creditLine\n$memberLine$checkinLine"
        }
        val err = Store.modelsError
        modelsView.text = buildString {
            append("已加载 ").append(Store.models.size).append(" 个模型")
            if (Store.modelsAt > 0) {
                val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(Store.modelsAt * 1000))
                append("（更新时间 ").append(t).append("）")
            }
            if (err.isNotBlank()) append("\n最近错误：").append(err)
            if (Store.models.isNotEmpty()) {
                append("\n").append(Store.models.take(6).joinToString("、") { it.configName })
                if (Store.models.size > 6) append(" …")
            }
        }
    }

    private fun saveSettings(): Int? {
        val port = portEdit.text.toString().toIntOrNull()
        if (port == null || port !in 1..65535) {
            toast("端口必须在 1-65535 之间")
            return null
        }
        Store.updateConfig {
            it.port = port
            it.allowLan = lanSwitch.isChecked
        }
        return port
    }

    private fun startServiceNow() {
        if (saveSettings() == null) return
        RelayService.start(this)
        toast("正在启动服务…")
        handler.postDelayed({ refreshStatus() }, 800)
    }

    private fun stopServiceNow() {
        RelayService.stop(this)
        toast("服务已停止")
        handler.postDelayed({ refreshStatus() }, 400)
    }

    private fun refreshModels() {
        if (Store.account == null) {
            toast("请先登录")
            return
        }
        toast("正在拉取模型目录…")
        Thread({
            val cfg = Store.config
            val a = Store.account ?: return@Thread
            try {
                Upstream.ensureFresh(a, cfg)
                val list = Upstream.fetchCatalog(a, cfg)
                Store.saveModels(list, "")
                Logs.add("模型目录已刷新：${list.size} 个")
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                Store.saveModels(Store.models, msg)
                Logs.add("模型目录刷新失败：$msg")
            }
            handler.post { refreshStatus() }
        }, "refresh-models").start()
    }

    private fun refreshCredits() {
        val a = Store.account
        if (a == null) {
            toast("请先登录")
            return
        }
        Thread({
            val cfg = Store.config
            try {
                AccountApi.ensureFresh(a, cfg)
                val v = AccountApi.refreshCredits(a, cfg)
                if (v != null) AccountApi.payIdentity(a, cfg)
            } catch (e: Throwable) {
                Logs.add("积分查询失败：${e.message ?: e.javaClass.simpleName}")
            }
            handler.post { refreshStatus() }
        }, "refresh-credits").start()
    }

    private fun checkinNow() {
        val a = Store.account
        if (a == null) {
            toast("请先登录")
            return
        }
        toast("正在签到…")
        Thread({
            val cfg = Store.config
            try {
                AccountApi.ensureFresh(a, cfg)
                AccountApi.claim(a, cfg)
                AccountApi.payIdentity(a, cfg)
            } catch (e: Throwable) {
                Store.checkinState = "error"
                Store.checkinMessage = "签到失败：${e.message ?: e.javaClass.simpleName}"
                Logs.add(Store.checkinMessage)
            }
            handler.post {
                refreshStatus()
                if (Store.checkinMessage.isNotBlank()) toast(Store.checkinMessage)
            }
        }, "checkin").start()
    }

    private fun showModelRates() {
        val list = Store.models
        if (list.isEmpty()) {
            toast("请先刷新模型目录")
            return
        }
        val pay = Store.payIdentity
        val text = list.joinToString("\n") { m ->
            "${m.configName} · ${Catalog.rateLabel(m, pay)}"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("模型倍率（${list.size}）")
            .setMessage(text)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun logout() {
        Store.saveAccount(null)
        Store.saveModels(emptyList(), "未登录")
        toast("已清除账号")
        refreshStatus()
    }

    private fun copyKey() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("api key", Store.config.apiKey))
        toast("API Key 已复制")
    }

    private fun copyBaseUrl() {
        val cfg = Store.config
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("base url", "http://${if (cfg.allowLan) "0.0.0.0" else "127.0.0.1"}:${cfg.port}/v1"))
        toast("Base URL 已复制")
    }

    /** ColorOS / MIUI 的省电策略会冻结后台进程，需要用户在本应用的系统设置里允许后台运行。 */
    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            toast("请在「耗电管理 / 电池」里选择「允许后台活动」")
        } catch (e: Throwable) {
            toast("无法打开系统设置：${e.message}")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
