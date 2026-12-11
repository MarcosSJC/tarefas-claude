package br.marcos.tarefasclaude

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Widget da tela inicial: lista rolável com as próximas execuções das tarefas ativas. */
class TaskWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = updateAll(c)

    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            ACTION_REFRESH -> Notifier.refreshNow(c)
            ACTION_REDRAW -> { updateAll(c); runCatching { UsageWidget.updateAll(c) } }
            else -> super.onReceive(c, i)
        }
    }

    companion object {
        private val hm = DateTimeFormatter.ofPattern("HH:mm")
        const val ACTION_REFRESH = "br.marcos.tarefasclaude.WIDGET_REFRESH"
        const val ACTION_REDRAW = "br.marcos.tarefasclaude.WIDGET_REDRAW"

        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            val ids = m.getAppWidgetIds(ComponentName(c, TaskWidget::class.java))
            if (ids.isEmpty()) return
            val zone = ZoneId.systemDefault()
            val synced = Notifier.syncedAt(c)
            val count = Notifier.nextRuns(c, 200).size
            val sub = buildString {
                append(if (count == 1) "1 tarefa agendada" else "$count tarefas agendadas")
                if (Notifier.isRefreshing(c)) append(" · atualizando…")
                else if (synced > 0) append(" · ").append(Instant.ofEpochMilli(synced).atZone(zone).format(hm))
            }
            val open = PendingIntent.getActivity(c, 10, Intent(c, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val add = PendingIntent.getActivity(c, 11, Intent(c, MainActivity::class.java)
                .setAction(MainActivity.ACTION_NEW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val refresh = PendingIntent.getBroadcast(c, 13, Intent(c, TaskWidget::class.java).setAction(ACTION_REFRESH),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            // Modelo dos toques nos itens: cada item completa com o id da tarefa.
            val item = PendingIntent.getActivity(c, 12, Intent(c, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            for (id in ids) {
                val v = RemoteViews(c.packageName, R.layout.widget)
                v.setTextViewText(R.id.upd, sub)
                val svc = Intent(c, TaskWidgetService::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                svc.data = Uri.parse(svc.toUri(Intent.URI_INTENT_SCHEME))
                @Suppress("DEPRECATION") v.setRemoteAdapter(R.id.list, svc)
                v.setEmptyView(R.id.list, R.id.empty)
                v.setPendingIntentTemplate(R.id.list, item)
                v.setOnClickPendingIntent(R.id.head, open)
                v.setOnClickPendingIntent(R.id.empty, open)
                v.setOnClickPendingIntent(R.id.add, add)
                v.setOnClickPendingIntent(R.id.refresh, refresh)
                Theme.forced(c)?.let { dark ->
                    // tema forçado no app; no automático o próprio Android escolhe (recursos -night)
                    v.setInt(R.id.root, "setBackgroundResource", if (dark) R.drawable.widget_bg_d else R.drawable.widget_bg_l)
                    v.setInt(R.id.refresh, "setBackgroundResource", if (dark) R.drawable.widget_btn_d else R.drawable.widget_btn_l)
                    val ink = if (dark) 0xFFF1ECE4.toInt() else 0xFF1D1B18.toInt()
                    val mute = if (dark) 0xFFA69E92.toInt() else 0xFF6F685E.toInt()
                    v.setTextColor(R.id.title, ink)
                    v.setTextColor(R.id.upd, mute)
                    v.setTextColor(R.id.empty, mute)
                    v.setTextColor(R.id.refresh, if (dark) 0xFFF1ECE4.toInt() else 0xFF3D3833.toInt())
                }
                // o launcher reaproveita a tela anterior e aplica só o que é enviado: o estado do botão
                // precisa ser enviado SEMPRE, nos dois sentidos, senão ele fica preso em "…"
                if (Notifier.isRefreshing(c)) {
                    v.setInt(R.id.refresh, "setBackgroundResource", R.drawable.widget_add)
                    v.setTextColor(R.id.refresh, 0xFFFFFFFF.toInt())
                    v.setTextViewText(R.id.refresh, "…")
                } else {
                    v.setTextViewText(R.id.refresh, "↻")
                    if (Theme.forced(c) == null) {
                        v.setInt(R.id.refresh, "setBackgroundResource", R.drawable.widget_btn)
                        v.setTextColor(R.id.refresh, c.getColor(R.color.w_btn_ink))
                    }
                }
                v.setScrollPosition(R.id.list, 0) // volta ao topo, onde ficam as que já rodaram
                m.updateAppWidget(id, v)
            }
            @Suppress("DEPRECATION") m.notifyAppWidgetViewDataChanged(ids, R.id.list)
        }
    }
}

class TaskWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = Factory(applicationContext)

    /** Cabeçalhos de dia ("Hoje", "Amanhã", "seg, 08/12") seguidos das tarefas daquele dia. */
    private class Factory(val c: Context) : RemoteViewsFactory {
        private sealed class Row {
            class Day(val label: String) : Row()
            class Task(val t: Notifier.Next, val alt: Boolean, val done: Boolean = false) : Row()
        }
        private var rows: List<Row> = emptyList()
        private val zone get() = ZoneId.systemDefault()
        private val hm = DateTimeFormatter.ofPattern("HH:mm")
        private val dayFmt = DateTimeFormatter.ofPattern("EEE, dd/MM", Locale.forLanguageTag("pt-BR"))

        override fun onCreate() {}
        override fun onDestroy() {}
        private var forced: Boolean? = null

        override fun onDataSetChanged() {
            forced = Theme.forced(c)
            val today = LocalDate.now(zone)
            val out = ArrayList<Row>()
            var last: LocalDate? = null
            var i = 0
            val ran = Notifier.ranToday(c)
            if (ran.isNotEmpty()) {
                out += Row.Day("Já rodaram · não apagadas")
                ran.forEachIndexed { k, t -> out += Row.Task(t, k % 2 == 1, done = true) }
            }
            for (t in Notifier.nextRuns(c, 60)) {
                val d = t.at.atZone(zone).toLocalDate()
                if (d != last) {
                    out += Row.Day(when (d) {
                        today -> "Hoje"
                        today.plusDays(1) -> "Amanhã"
                        else -> d.format(dayFmt).replace(".", "")
                    })
                    last = d; i = 0
                }
                out += Row.Task(t, i++ % 2 == 1)
            }
            rows = out
        }

        override fun getCount() = rows.size
        override fun getViewTypeCount() = 2
        override fun getItemId(p: Int) = p.toLong()
        override fun hasStableIds() = false
        override fun getLoadingView(): RemoteViews? = null

        override fun getViewAt(p: Int): RemoteViews {
            return when (val r = rows.getOrNull(p)) {
                is Row.Day -> RemoteViews(c.packageName, R.layout.widget_day).apply {
                    setTextViewText(R.id.day, r.label)
                    forced?.let { setTextColor(R.id.day, if (it) 0xFFE08A62.toInt() else 0xFFC8643B.toInt()) }
                }
                is Row.Task -> RemoteViews(c.packageName, R.layout.widget_item).apply {
                    val rec = r.t.cron.isNotEmpty()
                    val f = forced
                    setInt(R.id.card, "setBackgroundResource", when {
                        f == null -> if (r.alt) R.drawable.widget_row_b else R.drawable.widget_row_a
                        f -> if (r.alt) R.drawable.widget_row_b_d else R.drawable.widget_row_a_d
                        else -> if (r.alt) R.drawable.widget_row_b_l else R.drawable.widget_row_a_l
                    })
                    setInt(R.id.time, "setBackgroundResource", when {
                        rec && !r.done -> R.drawable.widget_pill
                        f == null -> if (r.done) R.drawable.widget_pill_done else R.drawable.widget_pill_b
                        f -> if (r.done) R.drawable.widget_pill_done_d else R.drawable.widget_pill_b_d
                        else -> if (r.done) R.drawable.widget_pill_done_l else R.drawable.widget_pill_b_l
                    })
                    if (f != null) {
                        setTextColor(R.id.name, if (f) 0xFFF1ECE4.toInt() else 0xFF1D1B18.toInt())
                        setTextColor(R.id.kind, if (f) 0xFF9C9488.toInt() else 0xFF8A8177.toInt())
                    }
                    setTextViewText(R.id.time, r.t.at.atZone(zone).format(hm))
                    setTextViewText(R.id.name, r.t.name.ifBlank { "(sem nome)" })
                    setTextViewText(R.id.kind, when {
                        r.done -> "✓ Rodou " + r.t.at.atZone(zone).format(DateTimeFormatter.ofPattern("dd/MM"))
                        rec -> "↻ " + describe(r.t.cron)
                        else -> "• Uma vez"
                    })
                    setOnClickFillInIntent(R.id.card, Intent().putExtra(MainActivity.EXTRA_TASK, r.t.id))
                }
                null -> RemoteViews(c.packageName, R.layout.widget_day)
            }
        }

        /** Descrição curta de um cron simples "m h * * dias"; senão, "Repete". */
        private fun describe(cron: String): String {
            val f = cron.replace(Regex("^CRON_TZ=\\S+\\s+"), "").trim().split(Regex("\\s+"))
            if (f.size != 5 || f[2] != "*" || f[3] != "*") return "Repete"
            val names = listOf("dom", "seg", "ter", "qua", "qui", "sex", "sáb")
            val dow = f[4]
            val days = when (dow) {
                "*" -> return "Todo dia"
                "1-5" -> return "Seg a sex"
                "0,6", "6,0" -> return "Fim de semana"
                else -> dow.split(",").flatMap { part ->
                    val ab = part.split("-").mapNotNull { it.toIntOrNull() }
                    if (ab.size == 2) (ab[0]..ab[1]).toList() else ab
                }.map { it % 7 }.distinct().sorted()
            }
            if (days.isEmpty()) return "Repete"
            if (days.size == 7) return "Todo dia"
            if (days == listOf(1, 2, 3, 4, 5)) return "Seg a sex"
            return days.joinToString(", ") { names[it] }.replaceFirstChar { it.uppercase() }
        }
    }
}
