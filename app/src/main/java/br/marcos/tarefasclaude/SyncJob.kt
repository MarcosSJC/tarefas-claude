package br.marcos.tarefasclaude

import android.annotation.SuppressLint
import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Atualiza a lista de tarefas em segundo plano (a cada ~3 h), para os avisos acompanharem
 * tarefas novas ou mudadas sem precisar abrir o app. Usa uma WebView invisível com a mesma
 * sessão do app: abre o claude.ai e roda a mesma busca da tela principal.
 */
class SyncJob : JobService() {
    companion object { const val ID = 4243; const val ID_NOW = 4244 }

    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var done = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onStartJob(params: JobParameters): Boolean {
        done = false
        main.post {
            val w = WebView(applicationContext)
            web = w
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.userAgentString = MainActivity.UA
            w.addJavascriptInterface(object {
                @JavascriptInterface fun result(json: String) = main.post {
                    val ok = runCatching { JSONObject(json).optBoolean("ok") }.getOrDefault(false)
                    if (ok) runCatching { Notifier.saveTasks(applicationContext, Notifier.withArchive(applicationContext, json)) }
                    finish(params)
                }
            }, "Bridge")
            var ran = false
            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (ran || !url.startsWith(MainActivity.BASE) || url.contains("/login") || url.contains("/logout")) {
                        if (url.contains("/login") || url.contains("/logout")) finish(params)
                        return
                    }
                    ran = true
                    view.evaluateJavascript(FETCH_JS, null)
                }
            }
            w.loadUrl("${MainActivity.BASE}/code/scheduled")
        }
        main.postDelayed({ finish(params) }, 90_000)
        return true
    }

    private fun finish(params: JobParameters) {
        if (done) return
        done = true
        web?.run { stopLoading(); destroy() }
        web = null
        Notifier.refreshDone(applicationContext)
        Notifier.reschedule(applicationContext)
        jobFinished(params, false)
    }

    override fun onStopJob(params: JobParameters): Boolean {
        main.post { web?.run { stopLoading(); destroy() }; web = null; done = true }
        return true
    }
}
