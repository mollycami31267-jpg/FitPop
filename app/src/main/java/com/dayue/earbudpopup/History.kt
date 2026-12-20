package com.dayue.earbudpopup

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Connection history persisted as JSON in SharedPreferences (max 100 entries). */
object History {
    private const val NAME = "earbud_popup"
    private const val KEY = "history_json"
    private const val MAX = 100

    data class Entry(val time: Long, val connected: Boolean, val name: String,
                     val battery: Int)

    private fun load(context: Context): MutableList<Entry> {
        val raw = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Entry(
                    o.optLong("t"), o.optBoolean("c"),
                    o.optString("n", "耳机"), o.optInt("b", -1)
                )
            }
        } catch (t: Throwable) {
            mutableListOf()
        }
    }

    private fun save(context: Context, list: List<Entry>) {
        try {
            val arr = JSONArray()
            list.take(MAX).forEach { e ->
                arr.put(JSONObject().apply {
                    put("t", e.time); put("c", e.connected)
                    put("n", e.name); put("b", e.battery)
                })
            }
            context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
        } catch (t: Throwable) { /* history is best-effort */ }
    }

    fun add(context: Context, connected: Boolean, name: String, battery: Int) {
        val list = load(context)
        list.add(0, Entry(System.currentTimeMillis(), connected, name, battery))
        save(context, list)
    }

    fun recent(context: Context, limit: Int = 10): List<Entry> =
        load(context).take(limit)

    fun clear(context: Context) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }

    fun todayConnectCount(context: Context): Int {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        return load(context).count { it.connected && it.time >= start }
    }

    fun lastConnectTime(context: Context): Long? =
        load(context).firstOrNull { it.connected }?.time

    fun formatTime(time: Long): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = time }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        val pattern = if (sameDay) "HH:mm" else "MM-dd HH:mm"
        return SimpleDateFormat(pattern, Locale.CHINA).format(Date(time))
    }
}
