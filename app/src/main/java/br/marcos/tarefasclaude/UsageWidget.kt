package br.marcos.tarefasclaude

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Uso do Claude (limites da sessão de 5 h e semanais), como lido de claude.ai/api/organizations/{org}/usage. */
object Usage {
    private fun prefs(c: Context) = c.getSharedPreferences("uso", Context.MODE_PRIVATE)

    fun save(c: Context, usage: JSONObject, plan: String) {
        prefs(c).edit()
            .putString("usage", usage.toString())
            .putString("plan", plan)
            .putLong("at", System.currentTimeMillis())
            .apply()
    }

    data class Limit(val label: String, val percent: Double, val severity: String, val resetsAt: Instant?, val windowSec: Long)

    fun plan(c: Context) = prefs(c).getString("plan", "") ?: ""

    /** Para a tela de uso do app: o JSON do claude.ai, o plano e quando foi lido. */
    fun json(c: Context): String = JSONObject()
        .put("usage", runCatching { JSONObject(prefs(c).getString("usage", "") ?: "") }.getOrNull() ?: JSONObject.NULL)
        .put("plan", plan(c))
        .put("at", updatedAt(c))
        .toString()
    fun updatedAt(c: Context) = prefs(c).getLong("at", 0)

    fun limits(c: Context): List<Limit> {
        val j = runCatching { JSONObject(prefs(c).getString("usage", "") ?: "") }.getOrNull() ?: return emptyList()
        val now = Instant.now()
        val out = ArrayList<Limit>()
        val arr = j.optJSONArray("limits")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                val kind = l.optString("kind")
                val model = l.optJSONObject("scope")?.optJSONObject("model")?.optString("display_name")?.takeIf { it.isNotBlank() && it != "null" }
                val label = when {
                    kind == "session" -> "5 horas"
                    kind == "weekly_all" -> "Semanal"
                    model != null -> "Semanal · $model"
                    l.optString("group") == "weekly" -> "Semanal"
                    else -> kind.replace('_', ' ').replaceFirstChar { it.uppercase() }
                }
                val reset = l.optString("resets_at").takeIf { it.isNotBlank() && it != "null" }
                    ?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }
                var pct = if (l.has("percent_precise") && !l.isNull("percent_precise")) l.optDouble("percent_precise") else l.optDouble("percent", 0.0)
                var sev = l.optString("severity", "normal")
                if (reset != null && reset.isBefore(now)) { pct = 0.0; sev = "normal" } // a janela já reiniciou
                out += Limit(label, pct, sev, reset, if (l.optString("group") == "session" || kind == "session") 5 * 3600L else 7 * 86400L)
            }
        } else {
            // formato antigo: five_hour / seven_day
            fun add(key: String, label: String, win: Long) {
                val o = j.optJSONObject(key) ?: return
                val reset = o.optString("resets_at").takeIf { it.isNotBlank() && it != "null" }
                    ?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }
                out += Limit(label, o.optDouble("utilization", 0.0), "normal", reset, win)
            }
            add("five_hour", "5 horas", 5 * 3600L)
            add("seven_day", "Semanal", 7 * 86400L)
            add("seven_day_opus", "Semanal · Opus", 7 * 86400L)
            add("seven_day_sonnet", "Semanal · Sonnet", 7 * 86400L)
        }
        return out.take(3)
    }

    // ---------- textos (os mesmos do PhoneBox) ----------
    fun dur(ms: Long): String {
        val m = maxOf(0L, (ms / 60000.0).roundToInt().toLong())
        if (m < 60) return "$m min"
        val h = m / 60
        if (h < 24) return if (m % 60 == 0L) "$h h" else "$h h ${m % 60} min"
        return "${h / 24} d ${h % 24} h"
    }

    /** Tempo até o reinício: abaixo de 24 h vira "04:46" (hh:mm); acima, "3 d 12 h". */
    private fun countdown(ms: Long): String {
        val m = maxOf(0L, (ms / 60000.0).roundToInt().toLong())
        return if (m < 24 * 60) "%02d:%02d".format(m / 60, m % 60) else dur(ms)
    }

    private val hm = DateTimeFormatter.ofPattern("HH:mm")
    private val wd = DateTimeFormatter.ofPattern("EEE", Locale.forLanguageTag("pt-BR"))

    fun resetText(at: Instant?, narrow: Boolean = false): String {
        if (at == null) return ""
        val zone = ZoneId.systemDefault()
        val z = at.atZone(zone)
        val day = if (z.toLocalDate() == LocalDate.now(zone)) z.format(hm) else z.format(wd) + " " + z.format(hm)
        return day + (if (narrow) "\n" else " · ") + countdown(at.toEpochMilli() - System.currentTimeMillis())
    }

    enum class Pace { CALM, ON, FAST, OVER }
    data class PaceInfo(val elapsed: Float, val kind: Pace, val text: String)

    /** Compara a parte do limite já usada com a parte da janela que já passou. */
    fun pace(l: Limit): PaceInfo? {
        val reset = l.resetsAt ?: return null
        val win = l.windowSec * 1000.0
        val left = (reset.toEpochMilli() - System.currentTimeMillis()).toDouble()
        val elapsed = (1 - left / win).coerceIn(0.0, 1.0)
        if (l.percent >= 100) return PaceInfo(elapsed.toFloat(), Pace.OVER, "Limite atingido")
        if (elapsed < 0.04 || l.percent < 1) return PaceInfo(elapsed.toFloat(), Pace.CALM, "Bastante disponível")
        val rate = l.percent / (elapsed * win)
        val msTo100 = (100 - l.percent) / rate
        if (msTo100 < left) return PaceInfo(elapsed.toFloat(), Pace.OVER, "Neste ritmo: cheio em ${dur(msTo100.toLong())}")
        val diff = l.percent - elapsed * 100
        if (diff > 10) return PaceInfo(elapsed.toFloat(), Pace.FAST, "Acima do ritmo")
        if (diff < -10) return PaceInfo(elapsed.toFloat(), Pace.CALM, "Bastante disponível")
        return PaceInfo(elapsed.toFloat(), Pace.ON, "No ritmo")
    }

    /** "Max · Max 5x", a partir das capacidades e do nível da organização. */
    fun planName(caps: List<String>, tier: String): String {
        val base = when {
            "claude_max" in caps -> "Max"
            "claude_pro" in caps -> "Pro"
            "raven" in caps -> "Team"
            else -> ""
        }
        val m = Regex("max_(\\d+)x").find(tier)
        val detail = if (m != null) "Max ${m.groupValues[1]}x" else ""
        return listOf(base, detail).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
    }
}

/** Widget "Uso do Claude": até três anéis (sessão, semanal e semanal por modelo), no visual do PhoneBox. */
class UsageWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        updateAll(c)
        // a primeira vez que o widget é posto na tela, já busca o uso
        if (Usage.updatedAt(c) == 0L) Notifier.refreshNow(c)
    }

    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, o: android.os.Bundle) = updateAll(c)

    override fun onReceive(c: Context, i: Intent) {
        if (i.action == ACTION_REFRESH) Notifier.refreshNow(c) else super.onReceive(c, i)
    }

    companion object {
        const val ACTION_REFRESH = "br.marcos.tarefasclaude.USAGE_REFRESH"
        private val COLS = arrayOf(
            intArrayOf(R.id.c1, R.id.r1, R.id.l1, R.id.s1, R.id.p1),
            intArrayOf(R.id.c2, R.id.r2, R.id.l2, R.id.s2, R.id.p2),
            intArrayOf(R.id.c3, R.id.r3, R.id.l3, R.id.s3, R.id.p3),
        )

        fun hasAny(c: Context) =
            AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, UsageWidget::class.java)).isNotEmpty()

        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            val ids = m.getAppWidgetIds(ComponentName(c, UsageWidget::class.java))
            if (ids.isEmpty()) return
            val dark = Theme.isDark(c)
            val limits = Usage.limits(c)
            val plan = Usage.plan(c)
            val at = Usage.updatedAt(c)
            val ink = if (dark) 0xFFF3F4F6.toInt() else 0xFF1D1B18.toInt()
            val muted = if (dark) 0xFF9CA3AF.toInt() else 0xFF6F685E.toInt()
            val dim = if (dark) 0xFF6B7280.toInt() else 0xFF8A8177.toInt()

            val open = PendingIntent.getActivity(c, 20,
                Intent(Intent.ACTION_VIEW, Uri.parse("${MainActivity.BASE}/settings/usage")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val refresh = PendingIntent.getBroadcast(c, 21, Intent(c, UsageWidget::class.java).setAction(ACTION_REFRESH),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

            val upd = when {
                Notifier.isRefreshing(c) -> "" // o botão laranja já mostra; o texto longo sobrepunha a etiqueta do plano
                at == 0L -> "toque para atualizar"
                else -> {
                    val ago = System.currentTimeMillis() - at
                    if (ago < 60_000) "agora" else "há " + Usage.dur(ago)
                }
            }

            for (id in ids) {
                // largura de cada coluna (dp); abaixo de ~150 dp os textos encurtam e quebram em duas linhas
                val wDp = m.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
                val narrow = wDp > 0 && wDp / maxOf(1, limits.size) < 150
                val v = RemoteViews(c.packageName, R.layout.usage_widget)
                v.setInt(R.id.uroot, "setBackgroundResource", if (dark) R.drawable.usage_bg_d else R.drawable.usage_bg_l)
                v.setTextColor(R.id.uname, ink)
                v.setTextViewText(R.id.uplan, plan)
                v.setViewVisibility(R.id.uplan, if (plan.isEmpty()) View.GONE else View.VISIBLE)
                v.setTextViewText(R.id.uupd, upd)
                v.setTextColor(R.id.uupd, dim)
                v.setOnClickPendingIntent(R.id.uroot, open)
                v.setOnClickPendingIntent(R.id.uupd, refresh)
                v.setOnClickPendingIntent(R.id.uhead, refresh)
                v.setOnClickPendingIntent(R.id.uref, refresh)
                if (Notifier.isRefreshing(c)) {
                    v.setInt(R.id.uref, "setBackgroundResource", R.drawable.widget_add)
                    v.setTextColor(R.id.uref, 0xFFFFFFFF.toInt())
                    v.setTextViewText(R.id.uref, "…")
                } else {
                    v.setTextViewText(R.id.uref, "↻")
                    v.setInt(R.id.uref, "setBackgroundResource", if (dark) R.drawable.widget_btn_d else R.drawable.widget_btn_l)
                    v.setTextColor(R.id.uref, if (dark) 0xFFF1ECE4.toInt() else 0xFF3D3833.toInt())
                }
                v.setViewVisibility(R.id.uempty, if (limits.isEmpty()) View.VISIBLE else View.GONE)
                v.setTextColor(R.id.uempty, muted)
                for ((k, col) in COLS.withIndex()) {
                    val l = limits.getOrNull(k)
                    v.setViewVisibility(col[0], if (l == null) View.GONE else View.VISIBLE)
                    if (l == null) continue
                    val p = Usage.pace(l)
                    v.setImageViewBitmap(col[1], ring(l, p, dark))
                    v.setTextViewText(col[2], if (narrow) l.label.replace("Semanal · ", "Sem. · ") else l.label)
                    val sz = if (narrow) 11f else 12f
                    v.setTextViewTextSize(col[2], android.util.TypedValue.COMPLEX_UNIT_SP, if (narrow) 13f else 14f)
                    v.setTextViewTextSize(col[3], android.util.TypedValue.COMPLEX_UNIT_SP, sz)
                    v.setTextViewTextSize(col[4], android.util.TypedValue.COMPLEX_UNIT_SP, sz)
                    v.setTextColor(col[2], ink)
                    v.setTextViewText(col[3], Usage.resetText(l.resetsAt, narrow))
                    v.setTextColor(col[3], muted)
                    v.setTextViewText(col[4], p?.text ?: "")
                    v.setTextColor(col[4], when (p?.kind) {
                        Usage.Pace.OVER -> 0xFFF87171.toInt()
                        Usage.Pace.FAST -> 0xFFFBBF24.toInt()
                        null -> muted
                        else -> if (dark) 0xFF86EFAC.toInt() else 0xFF17613A.toInt()
                    })
                }
                m.updateAppWidget(id, v)
            }
        }

        /** Desenha um anel: trilho, arco do uso (com brilho), marcador do ritmo e o número no meio. */
        private fun ring(l: Usage.Limit, p: Usage.PaceInfo?, dark: Boolean): Bitmap {
            val size = 300
            val s = size / 100f            // escala: o desenho segue o SVG 100×100 do PhoneBox
            val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val cv = Canvas(b)
            val color = when {
                l.percent >= 95 || l.severity == "critical" -> 0xFFEF4444.toInt()
                l.percent >= 80 || l.severity == "warning" -> 0xFFF59E0B.toInt()
                else -> 0xFFD97757.toInt()
            }
            val oval = RectF(8 * s, 8 * s, 92 * s, 92 * s) // r = 42
            val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 9 * s
                this.color = if (dark) 0x14FFFFFF else 0x14000000
            }
            cv.drawArc(oval, 0f, 360f, false, track)
            val sweep = 360f * (l.percent.coerceIn(0.0, 100.0) / 100.0).toFloat()
            if (sweep > 0f) {
                val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; strokeWidth = 9 * s; strokeCap = Paint.Cap.ROUND
                    this.color = (color and 0x00FFFFFF) or 0x80000000.toInt()
                    maskFilter = BlurMaskFilter(6 * s, BlurMaskFilter.Blur.NORMAL)
                }
                cv.drawArc(oval, -90f, sweep, false, glow)
                val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; strokeWidth = 9 * s; strokeCap = Paint.Cap.ROUND; this.color = color
                }
                cv.drawArc(oval, -90f, sweep, false, fg)
            }
            if (p != null) {
                val a = Math.toRadians(p.elapsed * 360.0 - 90.0)
                val pt = { r: Float -> floatArrayOf(50 * s + (cos(a) * r * s).toFloat(), 50 * s + (sin(a) * r * s).toFloat()) }
                val (x1, y1) = pt(35f).let { it[0] to it[1] }
                val (x2, y2) = pt(49f).let { it[0] to it[1] }
                val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    strokeWidth = 2.5f * s; strokeCap = Paint.Cap.ROUND
                    this.color = if (dark) 0xD9FFFFFF.toInt() else 0xCC1D1B18.toInt()
                }
                cv.drawLine(x1, y1, x2, y2, tick)
            }
            // número + "%" menor, centralizados juntos
            val num = l.percent.roundToInt().toString()
            val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 26 * s; this.color = if (dark) 0xFFF3F4F6.toInt() else 0xFF1D1B18.toInt()
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); letterSpacing = -0.02f
            }
            val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 11.7f * s; this.color = if (dark) 0xFF9CA3AF.toInt() else 0xFF6F685E.toInt()
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            val wNum = big.measureText(num)
            val wPct = small.measureText("%") + 1 * s
            val x = 50 * s - (wNum + wPct) / 2
            val base = 50 * s - (big.descent() + big.ascent()) / 2
            cv.drawText(num, x, base, big)
            cv.drawText("%", x + wNum + 1 * s, base - 26 * s * 0.12f, small)
            return b
        }
    }
}
