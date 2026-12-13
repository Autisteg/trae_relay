package vip.traerelay.app

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** 在 WebView 里完成 Trae 官方网页登录，拦截 127.0.0.1 授权回调。 */
class LoginActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var hint: TextView
    private var session: Login.Session? = null
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(applicationContext)
        try {
            val s = Login.begin(Store.config)
            session = s
            s.callback.onQuery = { query ->
                handleAsync(query)
                "<h1>登录信息已收到</h1><p>请返回 Trae Relay 查看结果。</p>"
            }
            buildUi()
            web.loadUrl(Login.authUrl(s, Store.config))
            Logs.add("网页登录已打开，是否成功取决于授权页登录")
        } catch (e: Throwable) {
            hint.text = "初始化登录失败：${e.message}"
            Logs.add("登录初始化失败：${e.message}")
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        setContentView(root)

        hint = TextView(this).apply {
            text = "请在下方完成 Trae 账号登录，成功后会自动返回。"
            textSize = 12f
            setTextColor(Color.parseColor("#555555"))
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }
        root.addView(hint)

        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                val s = session ?: return false
                val prefix = "http://127.0.0.1:${s.port}/authorize"
                if (url.startsWith(prefix)) {
                    val q = if (url.contains('?')) url.substringAfter('?') else ""
                    handleAsync(q)
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("http")) {
                    hint.text = "正在加载登录页…如页面空白请点「重新加载」"
                }
            }
        }
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        bar.addView(Button(this).apply {
            text = "取消"
            textSize = 13f
            setOnClickListener { finish() }
        })
        bar.addView(Button(this).apply {
            text = "重新加载"
            textSize = 13f
            setOnClickListener {
                session?.let { web.loadUrl(Login.authUrl(it, Store.config)) }
            }
        })
        root.addView(bar)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun handleAsync(query: String) {
        if (busy) return
        busy = true
        val s = session ?: return
        main.post { hint.text = "已收到授权回调，正在换取令牌…" }
        Thread({
            try {
                val a = Login.finish(s, query, Store.config)
                // v0.22/v0.23：登录时注册/复用请求设备，失败则停止启用，不发送伪造设备 ID。
                try {
                    if (RequestDevice.ensure(a, Store.config)) {
                        Logs.add("请求设备已就绪：" + a.deviceId)
                    } else {
                        Logs.add("请求设备已复用：" + a.deviceId)
                    }
                } catch (e: Throwable) {
                    Logs.add("设备注册失败：" + e.message)
                    main.post {
                        Toast.makeText(this, "设备注册失败，账号未启用：" + e.message, Toast.LENGTH_LONG).show()
                        setResult(RESULT_CANCELED)
                        finish()
                    }
                    return@Thread
                }
                Store.saveAccount(a)
                Logs.add("网页登录成功：${a.nickname}（${a.userId}）")
                Thread({
                    try {
                        val list = Upstream.fetchCatalog(a, Store.config)
                        Store.saveModels(list, "")
                        Logs.add("模型目录已加载：${list.size} 个")
                    } catch (e: Throwable) {
                        Logs.add("模型目录加载失败：${e.message}")
                    }
                }, "catalog-after-login").start()
                main.post {
                    Toast.makeText(this, "登录成功：${a.nickname}", Toast.LENGTH_SHORT).show()
                    if (!RelayService.running) RelayService.start(this)
                    setResult(RESULT_OK)
                    finish()
                }
            } catch (e: Throwable) {
                busy = false
                val msg = e.message ?: e.javaClass.simpleName
                Logs.add("网页登录失败：$msg")
                main.post {
                    hint.text = "登录失败：$msg\n可点下方「重新加载」再试一次。"
                    Toast.makeText(this, "登录失败：$msg", Toast.LENGTH_LONG).show()
                }
            }
        }, "login-finish").start()
    }

    override fun onDestroy() {
        session?.callback?.stop()
        try {
            web.stopLoading()
            web.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
