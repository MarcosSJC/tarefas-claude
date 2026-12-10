package br.marcos.tarefasclaude

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject

/**
 * Duas WebViews:
 *  - [ui]   : interface local (assets/index.html) que desenha a lista.
 *  - [auth] : sessão do claude.ai. Fica visível só durante o login; depois roda,
 *             na origem claude.ai, o fetch de /v1/code/triggers com o cookie da sessão.
 */
class MainActivity : Activity() {

    private lateinit var ui: WebView
    private lateinit var auth: WebView
    private val main = Handler(Looper.getMainLooper())
    private var loginShown = false
    private var authPageReady = false
    private var pendingFetch = false
    private var uiReady = false
    private var last: String? = null
    private var pendingNew = false
    private var pendingTask: String? = null   // "LOGIN" ou o JSON do último resultado

    companion object {
        const val BASE = "https://claude.ai"
        const val ACTION_NEW = "br.marcos.tarefasclaude.NEW"
        const val EXTRA_TASK = "task"
        // User-Agent sem o marcador "; wv" para o login do claude.ai aceitar a WebView.
        const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        applyBars()
        val root = FrameLayout(this)
        ui = WebView(this)
        auth = WebView(this)
        root.addView(ui, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(auth, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)
        // Android 15+ desenha o app sob as barras do sistema: empurra o conteúdo para dentro delas.
        root.setOnApplyWindowInsetsListener { v, ins ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val b = ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            }
            android.view.WindowInsets.CONSUMED
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(auth, true)

        ui.settings.javaScriptEnabled = true
        ui.settings.domStorageEnabled = true
        ui.setBackgroundColor(Color.TRANSPARENT)
        ui.addJavascriptInterface(UiBridge(), "App")
        ui.webChromeClient = WebChromeClient()
        ui.loadUrl("file:///android_asset/index.html")

        with(auth.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = UA
            javaScriptCanOpenWindowsAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        auth.addJavascriptInterface(AuthBridge(), "Bridge")
        auth.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage) = true
        }
        auth.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = false
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                checkSession()
            }
            override fun onPageFinished(view: WebView, url: String) {
                CookieManager.getInstance().flush()
                val onClaude = url.startsWith(BASE)
                val onLoginPage = url.contains("/login") || url.contains("/logout") ||
                    url.contains("magic-link") || !onClaude
                if (loginShown) { checkSession(); return }
                if (onClaude && !onLoginPage) {
                    authPageReady = true
                    runFetch()
                } else {
                    authPageReady = false
                    if (!loginShown) needLogin()
                }
            }
        }
        auth.visibility = View.GONE
        // Página leve do claude.ai só para ter a origem certa (cookies + same-origin fetch).
        pendingNew = intent?.action == ACTION_NEW
        pendingTask = intent?.getStringExtra(EXTRA_TASK)
        if (hasSession()) auth.loadUrl("$BASE/code/scheduled") else needLogin()
    }

    private fun hasSession(): Boolean =
        CookieManager.getInstance().getCookie(BASE)?.split(";")?.any { it.trim().startsWith("sessionKey=") } == true

    /** Enquanto a tela de login está aberta, verifica a cada 1,5 s se o cookie de sessão apareceu. */
    private val poll = object : Runnable {
        override fun run() {
            if (!loginShown) return
            if (!checkSession()) main.postDelayed(this, 1500)
        }
    }

    private fun checkSession(): Boolean {
        if (loginShown && hasSession()) {
            CookieManager.getInstance().flush()
            hideLogin()
            pendingFetch = true
            auth.loadUrl("$BASE/code/scheduled")
            return true
        }
        return false
    }

    private var lastFetch = 0L

    private fun runFetch(force: Boolean = false) {
        pendingFetch = false
        val now = System.currentTimeMillis()
        if (!force && now - lastFetch < 8000) return   // a página dispara vários "finished"
        lastFetch = now
        if (!authPageReady) { pendingFetch = true; return }
        ui.evaluateJavascript("window.onLoading && onLoading()", null)
        auth.evaluateJavascript(FETCH_JS, null)
    }

    private fun showLogin() {
        loginShown = true
        authPageReady = false
        auth.visibility = View.VISIBLE
        auth.loadUrl("$BASE/login")
        main.postDelayed(poll, 1500)
    }

    private fun hideLogin() {
        loginShown = false
        auth.visibility = View.GONE
    }

    private fun needLogin() {
        last = "LOGIN"
        if (uiReady) ui.evaluateJavascript("window.onNeedLogin && onNeedLogin()", null)
    }

    private fun deliver(raw: String) {
        val json = Notifier.withArchive(this, raw)
        last = json
        runCatching { Notifier.saveTasks(this, json) }
        if (!uiReady) return
        val quoted = JSONObject.quote(json)
        ui.evaluateJavascript("window.onData && onData($quoted)", null)
    }

    /** Chamado pelo JS que roda dentro do claude.ai. */
    inner class AuthBridge {
        @JavascriptInterface
        fun api(id: String, json: String) {
            main.post { ui.evaluateJavascript("window.onApi && onApi(${JSONObject.quote(id)}, ${JSONObject.quote(json)})", null) }
        }

        @JavascriptInterface
        fun result(json: String) {
            main.post {
                val needsLogin = try { JSONObject(json).optBoolean("login") } catch (_: Exception) { false }
                if (needsLogin) needLogin() else {
                    deliver(json)
                }
            }
        }
    }

    /** Chamado pela interface local. */
    inner class UiBridge {
        /** Chamada à API de tarefas do claude.ai, feita dentro da página (mesma sessão). */
        @JavascriptInterface fun api(id: String, method: String, path: String, body: String?) = main.post {
            val m = method.uppercase()
            if (!(path.startsWith("/v1/code/triggers") || path == "/cowork/scheduled_tasks") || m !in setOf("GET", "POST", "DELETE")) {
                ui.evaluateJavascript("window.onApi && onApi(${JSONObject.quote(id)}, ${JSONObject.quote("{\"status\":0,\"body\":\"caminho recusado\"}")})", null)
                return@post
            }
            if (!authPageReady) {
                ui.evaluateJavascript("window.onApi && onApi(${JSONObject.quote(id)}, ${JSONObject.quote("{\"status\":0,\"body\":\"Sem conexão com o claude.ai. Toque em atualizar e tente de novo.\"}")})", null)
                return@post
            }
            val org = getSharedPreferences("avisos", MODE_PRIVATE).getString("org", "") ?: ""
            val js = API_JS.replace("__ID__", JSONObject.quote(id))
                .replace("__M__", JSONObject.quote(m))
                .replace("__PATH__", JSONObject.quote(path))
                .replace("__ORG__", JSONObject.quote(org))
                .replace("__BODY__", if (body.isNullOrEmpty()) "undefined" else JSONObject.quote(body))
            auth.evaluateJavascript(js, null)
        }
        @JavascriptInterface fun forget(id: String) = Notifier.forget(this@MainActivity, id)
        @JavascriptInterface fun usage(): String = Usage.json(this@MainActivity)
        @JavascriptInterface fun openUsage() = main.post {
            runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("$BASE/settings/usage"))) }
        }
        @JavascriptInterface fun themeMode(): String = Theme.mode(this@MainActivity)
        @JavascriptInterface fun sysDark(): Boolean = Theme.systemDark(this@MainActivity)
        @JavascriptInterface fun setTheme(m: String) = main.post {
            Theme.setMode(this@MainActivity, m)
            applyBars()
            TaskWidget.updateAll(this@MainActivity)
            UsageWidget.updateAll(this@MainActivity)
        }
        @JavascriptInterface fun widgetChanged() = main.post { TaskWidget.updateAll(this@MainActivity) }
        @JavascriptInterface fun pinWidget(): Boolean = pin(TaskWidget::class.java)
        @JavascriptInterface fun pinUsageWidget(): Boolean = pin(UsageWidget::class.java)
        private fun pin(cls: Class<*>): Boolean {
            val m = android.appwidget.AppWidgetManager.getInstance(this@MainActivity)
            if (!m.isRequestPinAppWidgetSupported) return false
            main.post { m.requestPinAppWidget(android.content.ComponentName(this@MainActivity, cls), null, null) }
            return true
        }
        @JavascriptInterface fun notifSettings(): String = Notifier.settings(this@MainActivity).toString()
        @JavascriptInterface fun setNotifSettings(json: String) { Notifier.saveSettings(this@MainActivity, json) }
        @JavascriptInterface fun notifStatus(): String = notifStatusJson()
        @JavascriptInterface fun upcoming(): String = Notifier.upcomingJson(this@MainActivity)
        @JavascriptInterface fun testNotif() = main.post { if (Notifier.canNotify(this@MainActivity)) Notifier.test(this@MainActivity) else askNotif() }
        @JavascriptInterface fun askNotif() = main.post { askNotifPermission() }
        @JavascriptInterface fun askExact() = main.post {
            if (android.os.Build.VERSION.SDK_INT >= 31)
                runCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:$packageName"))) }
        }
        @JavascriptInterface fun ready() = main.post {
            uiReady = true
            when (val l = last) { null -> {}; "LOGIN" -> needLogin(); else -> deliver(l) }
            if (pendingNew) { pendingNew = false; ui.evaluateJavascript("window.openEditor && openEditor()", null) }
            pendingTask?.let { pendingTask = null; focusTask(it) }
        }
        @JavascriptInterface fun refresh() = main.post { if (authPageReady) runFetch(force = true) else { pendingFetch = true; auth.loadUrl("$BASE/code/scheduled") } }
        @JavascriptInterface fun copy(text: String) = main.post {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Tarefa", text))
        }
        @JavascriptInterface fun login() = main.post { showLogin() }
        @JavascriptInterface fun logout() = main.post {
            CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
            auth.clearCache(true)
            android.webkit.WebStorage.getInstance().deleteAllData()
            authPageReady = false
            needLogin()
        }
    }

    private fun notifStatusJson() = JSONObject()
        .put("notif", Notifier.canNotify(this))
        .put("exact", Notifier.canExact(this)).toString()

    private fun askNotifPermission() {
        if (Notifier.canNotify(this)) { pushNotifStatus(); return }
        val p = getSharedPreferences("ui", MODE_PRIVATE)
        val perm = android.Manifest.permission.POST_NOTIFICATIONS
        val granted = android.os.Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted && (!p.getBoolean("askedNotif", false) || shouldShowRequestPermissionRationale(perm))) {
            p.edit().putBoolean("askedNotif", true).apply()
            requestPermissions(arrayOf(perm), 7)
        } else {
            // já negado antes, ou desligado nas configurações: abre a tela de notificações do app
            startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        pushNotifStatus()
    }

    private fun pushNotifStatus() {
        if (uiReady) ui.evaluateJavascript("window.onNotifStatus && onNotifStatus(${JSONObject.quote(notifStatusJson())})", null)
    }

    private fun focusTask(id: String) = ui.evaluateJavascript("window.focusTask && focusTask(${JSONObject.quote(id)})", null)

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_NEW) {
            if (uiReady) ui.evaluateJavascript("window.openEditor && openEditor()", null) else pendingNew = true
        }
        intent.getStringExtra(EXTRA_TASK)?.let { if (uiReady) focusTask(it) else pendingTask = it }
    }

    /** Barra de navegação e fundo da janela acompanham o tema (claro/escuro). */
    @Suppress("DEPRECATION")
    private fun applyBars() {
        val dark = Theme.isDark(this)
        val bg = if (dark) 0xFF121617.toInt() else 0xFFF6F1EA.toInt()
        window.navigationBarColor = bg
        window.statusBarColor = if (dark) 0xFF1A1918.toInt() else 0xFFF7EBE3.toInt()
        window.decorView.setBackgroundColor(bg)
        val d = window.decorView
        var f = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            window.navigationBarDividerColor = 0
            f = f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        d.systemUiVisibility = if (dark) d.systemUiVisibility and f.inv() else d.systemUiVisibility or f
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyBars()
        if (uiReady) ui.evaluateJavascript("window.applyTheme && applyTheme()", null)
        TaskWidget.updateAll(this)
        UsageWidget.updateAll(this)
    }

    override fun onResume() {
        super.onResume()
        Notifier.reschedule(this)
        pushNotifStatus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (uiReady && !loginShown) {
            ui.evaluateJavascript("window.onBack ? onBack() : false") { r ->
                if (r != "true") finish()
            }
            return
        }
        if (loginShown) {
            if (auth.canGoBack()) auth.goBack() else hideLogin()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onPause() { super.onPause(); CookieManager.getInstance().flush() }
}

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

/**
 * Roda na origem https://claude.ai. Usa o cookie da sessão do usuário.
 * 1) /api/organizations -> descobre a organização (ou detecta que precisa de login)
 * 2) /v1/code/triggers   -> lista as tarefas, página a página
 */
private val API_JS = """
(async () => {
  const id = __ID__;
  try {
    const ck = document.cookie.match(/(?:^|; )lastActiveOrg=([^;]+)/);
    const org = ck ? decodeURIComponent(ck[1]) : __ORG__;
    const path = __PATH__.startsWith('/cowork/') ? '/api/organizations/' + encodeURIComponent(org) + __PATH__ : __PATH__;
    const r = await fetch(path, { method: __M__, credentials: 'include', body: __BODY__,
      headers: { 'anthropic-version': '2023-06-01', 'anthropic-beta': 'ccr-triggers-2026-01-30', 'x-organization-uuid': org, 'content-type': 'application/json' } });
    Bridge.api(id, JSON.stringify({ status: r.status, body: await r.text() }));
  } catch (e) { Bridge.api(id, JSON.stringify({ status: 0, body: String(e) })); }
})();
""".trimIndent()

internal val FETCH_JS = """
(async () => {
  const send = (o) => Bridge.result(JSON.stringify(o));
  try {
    const or = await fetch('/api/organizations', { credentials: 'include' });
    if (or.status === 401 || or.status === 403) return send({ login: true });
    if (!or.ok) return send({ error: 'organizations HTTP ' + or.status, body: (await or.text()).slice(0, 400) });
    const orgs = await or.json();
    const ck = document.cookie.match(/(?:^|; )lastActiveOrg=([^;]+)/);
    const orgIds = [];
    if (ck) orgIds.push(decodeURIComponent(ck[1]));
    for (const o of (orgs || [])) if (o && o.uuid && !orgIds.includes(o.uuid)) orgIds.push(o.uuid);
    if (!orgIds.length) return send({ error: 'Nenhuma organização encontrada na conta.' });

    const betas = ['ccr-triggers-2026-01-30', null];
    let lastErr = null;
    for (const org of orgIds) {
      for (const beta of betas) {
        const h = { 'anthropic-version': '2023-06-01', 'x-organization-uuid': org, 'content-type': 'application/json' };
        if (beta) h['anthropic-beta'] = beta;
        const seen = new Map();
        let cursor = null, param = 'cursor', ok = true;
        for (let page = 0; page < 40; page++) {
          let url = '/v1/code/triggers?limit=100&omit_system_prompts=true';
          if (cursor) url += '&' + param + '=' + encodeURIComponent(cursor);
          const r = await fetch(url, { credentials: 'include', headers: h });
          if (r.status === 401) return send({ login: true });
          if (!r.ok) { ok = false; lastErr = 'HTTP ' + r.status + ' — ' + (await r.text()).slice(0, 400); break; }
          const j = await r.json();
          const list = j.data || j.triggers || [];
          let added = 0;
          for (const t of list) if (t && t.id && !seen.has(t.id)) { seen.set(t.id, t); added++; }
          const next = j.next_cursor || j.last_id || null;
          if (!j.has_more || !next) break;
          if (added === 0) { if (param === 'cursor') { param = 'after_id'; continue; } break; }
          cursor = next;
        }
        if (ok) {
          // uso do Claude (sessão de 5 h e semanal), para o widget de uso
          let usage = null, plan = null;
          try {
            const ur = await fetch('/api/organizations/' + encodeURIComponent(org) + '/usage', { credentials: 'include' });
            if (ur.ok) usage = await ur.json();
            const og = (orgs || []).find((o) => o && o.uuid === org) || {};
            plan = { caps: og.capabilities || [], tier: og.rate_limit_tier || '' };
          } catch (e) {}
          return send({ ok: true, org, fetchedAt: new Date().toISOString(), data: [...seen.values()], usage, plan });
        }
      }
    }
    send({ error: lastErr || 'Falha desconhecida' });
  } catch (e) {
    send({ error: String(e) });
  }
})();
""".trimIndent()
