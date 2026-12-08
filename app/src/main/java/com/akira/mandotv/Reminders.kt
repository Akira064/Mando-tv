package com.akira.mandotv

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Avisos de "empieza un programa", guardados en preferencias y lanzados con AlarmManager. */
object Reminders {
    private const val CHANNEL = "avisos"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mando", Context.MODE_PRIVATE)

    fun list(ctx: Context): JSONArray = try {
        JSONArray(prefs(ctx).getString("reminders", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    private fun save(ctx: Context, a: JSONArray) {
        prefs(ctx).edit().putString("reminders", a.toString()).apply()
    }

    /** Quita los avisos de programas que ya han empezado. */
    private fun pruned(ctx: Context): JSONArray {
        val now = System.currentTimeMillis()
        val src = list(ctx)
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val o = src.optJSONObject(i) ?: continue
            if (o.optLong("start") > now) out.put(o)
        }
        return out
    }

    fun add(ctx: Context, o: JSONObject): Boolean {
        val start = o.optLong("start")
        if (start <= System.currentTimeMillis()) return false
        o.put("id", ((System.currentTimeMillis() / 1000) % Int.MAX_VALUE).toInt())
        val a = pruned(ctx)
        a.put(o)
        save(ctx, a)
        schedule(ctx, o)
        return true
    }

    fun remove(ctx: Context, id: Int) {
        val src = list(ctx)
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val o = src.optJSONObject(i) ?: continue
            if (o.optInt("id") == id) {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(pending(ctx, o))
            } else {
                out.put(o)
            }
        }
        save(ctx, out)
    }

    fun json(ctx: Context): String {
        val a = pruned(ctx)
        save(ctx, a)
        return a.toString()
    }

    private fun pending(ctx: Context, o: JSONObject): PendingIntent {
        val i = Intent(ctx, ReminderReceiver::class.java).putExtra("json", o.toString())
        return PendingIntent.getBroadcast(
            ctx, o.optInt("id"), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun schedule(ctx: Context, o: JSONObject) {
        val now = System.currentTimeMillis()
        val start = o.optLong("start")
        if (start <= now) return
        val at = maxOf(start - o.optInt("before", 5) * 60_000L, now + 2000)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pending(ctx, o)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun scheduleAll(ctx: Context) {
        val a = pruned(ctx)
        save(ctx, a)
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { schedule(ctx, it) }
    }

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Avisos de programas", NotificationManager.IMPORTANCE_HIGH)
                )
            }
        }
    }

    fun notify(ctx: Context, o: JSONObject) {
        ensureChannel(ctx)
        val hour = SimpleDateFormat("HH:mm", Locale("es", "ES")).format(Date(o.optLong("start")))
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx).setPriority(Notification.PRIORITY_HIGH)
        }
        val n = b.setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(o.optString("title", "Programa"))
            .setContentText("Empieza a las $hour en ${o.optString("channel")}")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(o.optInt("id"), n)
        } catch (_: SecurityException) {
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val s = intent.getStringExtra("json") ?: return
        val o = try { JSONObject(s) } catch (e: Exception) { return }
        Reminders.notify(ctx, o)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Reminders.scheduleAll(ctx)
    }
}
