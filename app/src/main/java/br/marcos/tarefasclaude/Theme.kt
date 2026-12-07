package br.marcos.tarefasclaude

import android.content.Context
import android.content.res.Configuration

/** Tema escolhido no app: "auto" (segue o celular), "light" ou "dark". Vale para o app e o widget. */
object Theme {
    private fun prefs(c: Context) = c.getSharedPreferences("tema", Context.MODE_PRIVATE)

    fun mode(c: Context): String = prefs(c).getString("mode", "auto") ?: "auto"

    fun setMode(c: Context, m: String) {
        prefs(c).edit().putString("mode", if (m == "light" || m == "dark") m else "auto").apply()
    }

    fun systemDark(c: Context) =
        (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** null = automático; true/false = forçado escuro/claro. */
    fun forced(c: Context): Boolean? = when (mode(c)) { "dark" -> true; "light" -> false; else -> null }

    fun isDark(c: Context) = forced(c) ?: systemDark(c)
}
