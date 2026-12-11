package br.marcos.tarefasclaude

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Avisos locais na hora das tarefas.
 * Guarda a última lista de tarefas e as opções em SharedPreferences, calcula o próximo
 * disparo de cada uma (next_run_at do servidor e, depois dele, o cron) e mantém UM alarme
 * exato para o próximo aviso. Quando o alarme toca, mostra os avisos devidos e agenda o seguinte.
 */
object Notifier {
    private const val PREFS = "avisos"
    private const val CH_SOUND = "tarefas_som"
    private const val CH_SILENT = "tarefas_silencio"
    const val ACTION_FIRE = "br.marcos.tarefasclaude.FIRE"
    private const val SYNC_EVERY_MS = 3L * 60 * 60 * 1000
    private const val USAGE_EVERY_MS = 30L * 60 * 1000

    // ---------- opções ----------
    fun defaults() = JSONObject()
        .put("enabled", false)
        .put("lead", 0)            // minutos de antecedência
        .put("mode", "all")        // all = todas as ativas · chosen = só as marcadas
        .put("silent", false)
        .put("onlyRecurring", false)
        .put("overrides", JSONObject()) // id -> true/false

    fun settings(c: Context): JSONObject {
        val d = defaults()
        val raw = prefs(c).getString("settings", null) ?: return d
        return try {
            val s = JSONObject(raw)
            d.keys().forEach { k -> if (!s.has(k)) s.put(k, d.get(k)) }
            s
        } catch (_: Exception) { d }
    }

    fun saveSettings(c: Context, json: String) {
        prefs(c).edit().putString("settings", JSONObject(json).toString()).apply()
        reschedule(c)
    }

    // ---------- tarefas ----------
    /** Recebe o resultado do fetch (o mesmo JSON entregue à interface) e guarda o essencial. */
    /**
     * Arquivo local das tarefas que já rodaram: o claude.ai às vezes some com elas da lista
     * (ou as reaproveita). Ficam guardadas aqui até o usuário apagar pelo app.
     */
    fun withArchive(c: Context, resultJson: String): String = runCatching {
        val r = JSONObject(resultJson)
        if (!r.optBoolean("ok")) return resultJson
        val data = r.optJSONArray("data") ?: return resultJson
        val arch = runCatching { JSONObject(prefs(c).getString("arquivo", "{}")) }.getOrDefault(JSONObject())
        val seen = runCatching { JSONObject(prefs(c).getString("vistas", "{}")) }.getOrDefault(JSONObject())
        val nowSeen = JSONObject()
        val ids = HashSet<String>()
        for (i in 0 until data.length()) {
            val t = data.optJSONObject(i) ?: continue
            val id = t.optString("id"); ids.add(id)
            if (ranAndOff(t)) arch.put(id, slimCopy(t)) else arch.remove(id)
            if (t.optString("cron_expression").isEmpty() && t.optBoolean("enabled", true) && t.optString("run_once_at").let { it.isNotEmpty() && it != "null" })
                nowSeen.put(id, slimCopy(t).put("enabled", true))
        }
        // tarefa única que estava agendada, já passou da hora e sumiu da lista: disparou e o claude.ai tirou
        val now = System.currentTimeMillis()
        for (id in seen.keys().asSequence().toList()) {
            if (id in ids || arch.has(id)) continue
            val t = seen.getJSONObject(id)
            val at = runCatching { Instant.parse(t.optString("run_once_at")).toEpochMilli() }.getOrNull() ?: continue
            if (at > now) continue
            arch.put(id, t.put("enabled", false).put("last_fired_at", t.optString("run_once_at")))
        }
        for (id in arch.keys().asSequence().toList()) {
            if (id !in ids) data.put(JSONObject(arch.getJSONObject(id).toString()).put("_sumiu", true))
        }
        prefs(c).edit().putString("arquivo", arch.toString()).putString("vistas", nowSeen.toString()).apply()
        r.toString()
    }.getOrDefault(resultJson)

    fun forget(c: Context, id: String) {
        val arch = runCatching { JSONObject(prefs(c).getString("arquivo", "{}")) }.getOrDefault(JSONObject())
        arch.remove(id)
        val seen = runCatching { JSONObject(prefs(c).getString("vistas", "{}")) }.getOrDefault(JSONObject())
        seen.remove(id)
        prefs(c).edit().putString("arquivo", arch.toString()).putString("vistas", seen.toString()).apply()
    }

    private fun lastOf(t: JSONObject): String = t.optJSONObject("last_run")?.optString("fired_at").orEmpty()
        .ifEmpty { t.optString("last_fired_at").takeIf { it != "null" }.orEmpty() }

    private fun ranAndOff(t: JSONObject): Boolean {
        if (lastOf(t).isEmpty()) return false
        if (!t.optBoolean("enabled", true) || t.optString("ended_reason").isNotEmpty()) return true
        val once = t.optString("run_once_at").takeIf { it.isNotEmpty() && it != "null" } ?: return false
        if (t.optString("cron_expression").isNotEmpty()) return false
        val at = runCatching { Instant.parse(t.optString("next_run_at").takeIf { it.isNotEmpty() && it != "null" } ?: once) }.getOrNull() ?: return false
        return at.toEpochMilli() < System.currentTimeMillis() - 60_000
    }

    private fun slimCopy(t: JSONObject): JSONObject {
        val o = JSONObject(t.toString())
        for (k in listOf("job_config", "session_request", "mcp_connections")) o.remove(k)
        o.optJSONObject("derived_state")?.let { o.put("derived_state", JSONObject().put("prompt", it.optString("prompt"))) }
        if (o.optBoolean("enabled", true) && o.optString("ended_reason").isEmpty()) o.put("enabled", false)
        return o
    }

    fun saveTasks(c: Context, resultJson: String) {
        val r = JSONObject(resultJson)
        if (!r.optBoolean("ok")) return
        val slim = JSONArray()
        val data = r.optJSONArray("data") ?: JSONArray()
        for (i in 0 until data.length()) {
            val t = data.optJSONObject(i) ?: continue
            val prompt = t.optJSONObject("derived_state")?.optString("prompt").orEmpty()
            slim.put(JSONObject()
                .put("id", t.optString("id"))
                .put("name", t.optString("name"))
                .put("cron", t.optString("cron_expression"))
                .put("next", t.optString("next_run_at"))
                .put("enabled", t.optBoolean("enabled", true) && t.optString("ended_reason").isEmpty() && t.optString("suspension_reason").isEmpty())
                .put("msg", messageFrom(prompt))
                .put("last", t.optJSONObject("last_run")?.optString("fired_at").orEmpty()
                    .ifEmpty { t.optString("last_fired_at").takeIf { it != "null" }.orEmpty() }))
        }
        prefs(c).edit()
            .putString("tasks", slim.toString())
            .putString("org", r.optString("org"))
            .putLong("syncedAt", System.currentTimeMillis())
            .apply()
        r.optJSONObject("usage")?.let { u ->
            val p = r.optJSONObject("plan")
            val caps = p?.optJSONArray("caps")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            Usage.save(c, u, Usage.planName(caps, p?.optString("tier").orEmpty()))
        }
        reschedule(c)
    }

    private fun tasks(c: Context): List<JSONObject> {
        val a = try { JSONArray(prefs(c).getString("tasks", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }

    /** Muitas tarefas pedem uma resposta exata ("…deve ser exatamente: "⏰ …""): vira o texto do aviso. */
    private fun messageFrom(prompt: String): String {
        val m = Regex("exatamente:\\s*[\"“](.+?)[\"”](?:\\s|$)").find(prompt)
            ?: Regex("[\"“](⏰[^\"”]+)[\"”]").find(prompt)
        if (m != null) return m.groupValues[1].trim()
        val first = prompt.trim().lineSequence().firstOrNull().orEmpty()
        return if (first.length in 1..140 && first.startsWith("⏰")) first else ""
    }

    // ---------- quais avisos e quando ----------
    private fun isOn(s: JSONObject, t: JSONObject): Boolean {
        if (!t.optBoolean("enabled")) return false
        val ov = s.optJSONObject("overrides")
        if (ov != null && ov.has(t.optString("id"))) return ov.optBoolean(t.optString("id"))
        if (s.optBoolean("onlyRecurring") && t.optString("cron").isEmpty()) return false
        return s.optString("mode") != "chosen"
    }

    /** Próximo disparo da tarefa estritamente depois de [after]. */
    private fun nextRun(t: JSONObject, after: Instant): Instant? {
        val server = t.optString("next").takeIf { it.isNotEmpty() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (server != null && server.isAfter(after)) return server
        val cron = t.optString("cron")
        if (cron.isEmpty()) return null
        return Cron.next(cron, maxOf(after, server ?: after))
    }

    /** Próximas execuções de todas as tarefas ativas (para o widget), independente das opções de aviso. */
    data class Next(val id: String, val name: String, val at: Instant, val cron: String)

    fun nextRuns(c: Context, limit: Int): List<Next> {
        val now = Instant.now()
        return tasks(c).filter { it.optBoolean("enabled") }
            .mapNotNull { t -> nextRun(t, now)?.let { Next(t.optString("id"), t.optString("name"), it, t.optString("cron")) } }
            .sortedBy { it.at }.take(limit)
    }

    fun syncedAt(c: Context) = prefs(c).getLong("syncedAt", 0)

    /** Tarefas desligadas/encerradas que já rodaram e ainda não foram apagadas, da mais recente para a mais antiga. */
    fun ranToday(c: Context): List<Next> {
        return tasks(c).filter { !it.optBoolean("enabled") }
            .mapNotNull { t ->
                val at = t.optString("last").takeIf { it.isNotEmpty() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: return@mapNotNull null
                Next(t.optString("id"), t.optString("name"), at, t.optString("cron"))
            }
            .sortedByDescending { it.at }
    }

    /** Pede uma atualização já (botão do widget). */
    fun refreshNow(c: Context) {
        prefs(c).edit().putLong("refreshing", System.currentTimeMillis()).apply()
        runCatching { android.widget.Toast.makeText(c, "Atualizando…", android.widget.Toast.LENGTH_SHORT).show() }
        val js = c.getSystemService(android.app.job.JobScheduler::class.java)
        // job "expresso" (feito para ação do usuário): roda na hora; o de prazo 0 ficava "pronto" sem executar no Android 16
        val jb = android.app.job.JobInfo.Builder(SyncJob.ID_NOW, android.content.ComponentName(c, SyncJob::class.java))
        if (android.os.Build.VERSION.SDK_INT >= 31) jb.setExpedited(true) else jb.setOverrideDeadline(0)
        js.schedule(jb.build())
        // se o job não terminar, os widgets saem do "atualizando…" sozinhos depois de ~2 min
        runCatching {
            val pi = PendingIntent.getBroadcast(c, 14, Intent(c, TaskWidget::class.java).setAction(TaskWidget.ACTION_REDRAW),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(AlarmManager::class.java).set(AlarmManager.ELAPSED_REALTIME,
                android.os.SystemClock.elapsedRealtime() + 125_000, pi)
        }
        runCatching { TaskWidget.updateAll(c) }
        runCatching { UsageWidget.updateAll(c) }
    }

    fun isRefreshing(c: Context) = System.currentTimeMillis() - prefs(c).getLong("refreshing", 0) < 120_000

    fun refreshDone(c: Context) = prefs(c).edit().remove("refreshing").apply()

    data class Upcoming(val id: String, val name: String, val msg: String, val runAt: Instant, val notifyAt: Instant)

    fun upcoming(c: Context, from: Instant = Instant.now(), limit: Int = 200): List<Upcoming> {
        val s = settings(c)
        if (!s.optBoolean("enabled")) return emptyList()
        val lead = s.optLong("lead", 0)
        val out = ArrayList<Upcoming>()
        for (t in tasks(c)) {
            if (!isOn(s, t)) continue
            // o aviso precisa cair depois de "from": procura a execução certa (até 3 tentativas)
            var after = from.plus(lead, ChronoUnit.MINUTES).minusSeconds(1)
            for (attempt in 0 until 3) {
                val run = nextRun(t, after) ?: break
                val at = run.minus(lead, ChronoUnit.MINUTES)
                if (at.isAfter(from)) {
                    out += Upcoming(t.optString("id"), t.optString("name"), t.optString("msg"), run, at)
                    break
                }
                after = run
            }
        }
        return out.sortedBy { it.notifyAt }.take(limit)
    }

    fun upcomingJson(c: Context): String {
        val a = JSONArray()
        upcoming(c, limit = 8).forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name)
                .put("runAt", it.runAt.toString()).put("notifyAt", it.notifyAt.toString()))
        }
        return a.toString()
    }

    // ---------- alarmes ----------
    fun reschedule(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = firePi(c)
        am.cancel(pi)
        val p = prefs(c)
        val now = Instant.now()
        // o último aviso já mostrado vale como ponto de partida, para não repetir
        val last = Instant.ofEpochMilli(maxOf(p.getLong("lastFire", 0), now.toEpochMilli() - 1000))
        val next = upcoming(c, from = last, limit = 1).firstOrNull()
        if (next != null) {
            val at = maxOf(next.notifyAt.toEpochMilli(), now.toEpochMilli() + 1000)
            if (canExact(c)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
        scheduleSync(c)
        runCatching { TaskWidget.updateAll(c) }
        runCatching { UsageWidget.updateAll(c) }
    }

    private fun scheduleSync(c: Context) {
        val js = c.getSystemService(android.app.job.JobScheduler::class.java)
        js.cancel(4242) // versão anterior exigia rede "validada"
        val usage = runCatching { UsageWidget.hasAny(c) }.getOrDefault(false)
        if (!settings(c).optBoolean("enabled") && !usage) { js.cancel(SyncJob.ID); return }
        // com o widget de uso na tela, atualiza a cada 30 min; senão, a cada 3 h
        val every = if (usage) USAGE_EVERY_MS else SYNC_EVERY_MS
        val cur = js.getPendingJob(SyncJob.ID)
        if (cur != null && cur.intervalMillis == every) return
        js.schedule(android.app.job.JobInfo.Builder(SyncJob.ID, android.content.ComponentName(c, SyncJob::class.java))
            .setPeriodic(every)
            .setPersisted(true)
            .build())
    }

    private fun firePi(c: Context) = PendingIntent.getBroadcast(c, 1,
        Intent(c, AlarmReceiver::class.java).setAction(ACTION_FIRE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun canExact(c: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun canNotify(c: Context): Boolean =
        (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            c.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** Chamado pelo alarme: mostra todos os avisos devidos até agora (+30 s) e agenda o próximo. */
    fun fire(c: Context) {
        val p = prefs(c)
        val now = Instant.now()
        val from = Instant.ofEpochMilli(p.getLong("lastFire", now.toEpochMilli() - 10 * 60 * 1000))
            .let { if (it.isBefore(now.minus(6, ChronoUnit.HOURS))) now.minus(6, ChronoUnit.HOURS) else it }
        val due = upcoming(c, from = from.minusMillis(1)).filter { !it.notifyAt.isAfter(now.plusSeconds(30)) }
        for (u in due) show(c, u)
        p.edit().putLong("lastFire", now.plusSeconds(30).toEpochMilli()).apply()
        reschedule(c)
    }

    // ---------- notificação ----------
    private fun ensureChannels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_SOUND) == null)
            nm.createNotificationChannel(NotificationChannel(CH_SOUND, "Tarefas (com som)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Aviso na hora de cada tarefa agendada do Claude"; enableVibration(true)
            })
        if (nm.getNotificationChannel(CH_SILENT) == null)
            nm.createNotificationChannel(NotificationChannel(CH_SILENT, "Tarefas (silenciosas)", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Aviso sem som"; setSound(null, null); enableVibration(false)
            })
    }

    private val hm = DateTimeFormatter.ofPattern("HH:mm")

    fun show(c: Context, u: Upcoming) {
        if (!canNotify(c)) return
        ensureChannels(c)
        val s = settings(c)
        val ch = if (s.optBoolean("silent")) CH_SILENT else CH_SOUND
        val lead = s.optLong("lead", 0)
        val time = u.runAt.atZone(ZoneId.systemDefault()).format(hm)
        val title = if (lead > 0) "Em ${leadText(lead)}: ${u.name}" else u.name
        val text = u.msg.ifEmpty { "Tarefa agendada para $time" }
        val open = PendingIntent.getActivity(c, u.id.hashCode(),
            Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(c, ch)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setWhen(u.runAt.toEpochMilli()).setShowWhen(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setColor(0xFFC8643B.toInt())
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        c.getSystemService(NotificationManager::class.java).notify((u.id + u.runAt).hashCode(), n)
    }

    fun test(c: Context) {
        show(c, Upcoming("teste", "Teste de aviso", "É assim que o aviso da tarefa vai aparecer.", Instant.now(), Instant.now()))
    }

    private fun leadText(m: Long) = if (m % 60 == 0L) "${m / 60} h" else "$m min"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            Notifier.ACTION_FIRE -> Notifier.fire(c)
            else -> Notifier.reschedule(c) // boot, troca de hora/fuso, atualização do app
        }
    }
}

/** Cron de 5 campos (minuto hora dia mês dia-da-semana), com prefixo opcional CRON_TZ=Zona. */
object Cron {
    private class Spec(val min: Set<Int>, val hour: Set<Int>, val dom: Set<Int>, val mon: Set<Int>, val dow: Set<Int>,
                       val domStar: Boolean, val dowStar: Boolean, val zone: ZoneId)

    private fun field(f: String, lo: Int, hi: Int): Set<Int> {
        val out = HashSet<Int>()
        for (part in f.split(",")) {
            val (range, step) = part.split("/").let { it[0] to (it.getOrNull(1)?.toInt() ?: 1) }
            val (a, b) = when {
                range == "*" -> lo to hi
                range.contains("-") -> range.split("-").let { it[0].toInt() to it[1].toInt() }
                else -> range.toInt().let { if (part.contains("/")) it to hi else it to it }
            }
            var v = a; while (v <= b) { out += v; v += step }
        }
        return out
    }

    private fun parse(expr: String): Spec? = try {
        var e = expr.trim(); var zone: ZoneId = ZoneId.of("UTC")
        Regex("^CRON_TZ=(\\S+)\\s+(.*)$").find(e)?.let { zone = ZoneId.of(it.groupValues[1]); e = it.groupValues[2] }
        val f = e.split(Regex("\\s+"))
        if (f.size != 5) null else Spec(field(f[0], 0, 59), field(f[1], 0, 23), field(f[2], 1, 31), field(f[3], 1, 12),
            field(f[4], 0, 7).map { it % 7 }.toSet(), f[2] == "*", f[4] == "*", zone)
    } catch (_: Exception) { null }

    fun next(expr: String, after: Instant): Instant? {
        val s = parse(expr) ?: return null
        val start = after.atZone(s.zone).plusMinutes(1).truncatedTo(ChronoUnit.MINUTES)
        var day = start.toLocalDate()
        val hours = s.hour.sorted(); val mins = s.min.sorted()
        repeat(800) {
            val domOk = day.dayOfMonth in s.dom
            val dowOk = (day.dayOfWeek.value % 7) in s.dow
            val dayOk = day.monthValue in s.mon && when {
                s.domStar && s.dowStar -> true
                s.domStar -> dowOk
                s.dowStar -> domOk
                else -> domOk || dowOk
            }
            if (dayOk) for (h in hours) for (m in mins) {
                val t = ZonedDateTime.of(day.atTime(h, m), s.zone)
                if (!t.isBefore(start)) return t.toInstant()
            }
            day = day.plusDays(1)
        }
        return null
    }
}
