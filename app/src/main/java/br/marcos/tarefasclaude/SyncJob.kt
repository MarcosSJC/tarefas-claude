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
 * Atualiza a lista de tarefas em segundo plano (a cada ~3 h) e quando se toca no botão de atualizar
 * dos widgets, para os avisos acompanharem tarefas novas ou mudadas sem abrir o app. Usa uma WebView
 * invisível com a mesma sessão do app: abre o claude.ai e roda a mesma busca da tela principal.
 *
 * O Android usa UM objeto deste serviço para todas as execuções, então o estado de cada execução
 * fica numa [Run] própria: um job novo (ou um cronômetro antigo) nunca encerra a execução de outro.
 */
class SyncJob : JobService() {
    companion object { const val ID = 4243; const val ID_NOW = 4244 }

    private class Run(val params: JobParameters) {
        var web: WebView? = null
        var done = false
        var timeout: Runnable? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val runs = HashMap<Int, Run>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onStartJob(params: JobParameters): Boolean {
        android.util.Log.d("TCsync", "onStartJob id=${params.jobId}")
        runs.remove(params.jobId)?.let { cleanup(it) } // sobrou uma execução antiga do mesmo job
        val run = Run(params)
        runs[params.jobId] = run
        main.post {
            if (run.done) return@post
            val w = WebView(applicationContext)
            run.web = w
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.userAgentString = MainActivity.UA
            w.addJavascriptInterface(object {
                @JavascriptInterface fun result(json: String) = main.post {
                    if (run.done) return@post
                    android.util.Log.d("TCsync", "resultado: ${json.take(80)}")
                    val ok = runCatching { JSONObject(json).optBoolean("ok") }.getOrDefault(false)
                    if (ok) runCatching { Notifier.saveTasks(applicationContext, Notifier.withArchive(applicationContext, json)) }
                    val login = runCatching { JSONObject(json).optBoolean("login") }.getOrDefault(false)
                    finish(run, if (ok) "Atualizado" else if (login) "Entre no app para atualizar" else "Não consegui atualizar")
                }
            }, "Bridge")
            var ran = false
            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (run.done) return
                    android.util.Log.d("TCsync", "pagina: $url")
                    if (ran || !url.startsWith(MainActivity.BASE) || url.contains("/login") || url.contains("/logout")) {
                        if (url.contains("/login") || url.contains("/logout")) finish(run, "Entre no app para atualizar")
                        return
                    }
                    ran = true
                    view.evaluateJavascript(FETCH_JS, null)
                }
            }
            w.loadUrl("${MainActivity.BASE}/code/scheduled")
        }
        val t = Runnable { finish(run, "O claude.ai não respondeu") }
        run.timeout = t
        main.postDelayed(t, 90_000)
        return true
    }

    /** Para a execução: cancela o cronômetro e fecha a WebView. Só roda na thread principal. */
    private fun cleanup(run: Run) {
        run.done = true
        run.timeout?.let { main.removeCallbacks(it) }
        run.timeout = null
        run.web?.run { stopLoading(); destroy() }
        run.web = null
    }

    private fun finish(run: Run, msg: String? = null) {
        android.util.Log.d("TCsync", "finish id=${run.params.jobId} msg=$msg done=${run.done}")
        if (run.done) return
        cleanup(run)
        if (runs[run.params.jobId] === run) runs.remove(run.params.jobId)
        Notifier.refreshDone(applicationContext)
        runCatching { TaskWidget.updateAll(applicationContext); UsageWidget.updateAll(applicationContext) }
        if (msg != null && run.params.jobId == ID_NOW) runCatching {
            android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
        Notifier.reschedule(applicationContext)
        jobFinished(run.params, false)
    }

    override fun onStopJob(params: JobParameters): Boolean {
        android.util.Log.d("TCsync", "onStopJob id=${params.jobId} reason=${if (android.os.Build.VERSION.SDK_INT >= 31) params.stopReason else -1}")
        runs.remove(params.jobId)?.let { cleanup(it) }
        // a execução do toque no botão não precisa ser repetida pelo sistema; a periódica sim
        return params.jobId != ID_NOW
    }
}
