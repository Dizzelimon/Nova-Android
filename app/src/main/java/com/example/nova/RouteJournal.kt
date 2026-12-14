package com.example.nova

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject

/** Only these codes and numbers cross the diagnostics/export boundary. */
internal object RouteJournal {
    const val LIMIT = 16
    enum class Event(val label: String) {
        RECOVERED("DNS восстановлен"), UP("Подключено"), FAILED("Не удалось подключиться"), STALLED("Передача остановилась"),
        TIMEOUT("Время вышло"), DROPPED("Связь прервалась"), SKIP("Нет активного профиля"),
        CHANGED("Сеть изменилась"), SLOW("Не хватило скорости"), BAD("Контрольный ответ не прошёл проверку")
    }

    fun name(chip: String) = when (chip) {
        "ru-cdn" -> "CDN · XHTTP"
        "turn" -> "TURN"
        "dns" -> "DNS"
        "ru" -> "WARP AWG"
        "masque" -> "WARP MASQUE"
        "opera" -> "Opera"
        "tor" -> "Tor"
        "nova" -> "Nova"
        "proton" -> "Proton"
        else -> "VPN"
    }

    fun append(old: JSONArray, chip: String, event: Event, bytes: Int, time: Long): JSONArray {
        val next = JSONArray()
        for (i in (old.length() - LIMIT + 1).coerceAtLeast(0) until old.length()) {
            old.optJSONObject(i)?.let { next.put(it) }
        }
        val safeChip = chip.takeIf { name(it) != "VPN" }.orEmpty()
        return next.put(JSONObject().put("time", time).put("step", safeChip).put("event", event.name)
            .put("bytes", bytes.coerceIn(0, TunnelHealthProber.SIZE)))
    }

    fun outcome(probe: String, timedOut: Boolean, connected: Boolean): Event = when {
        probe == "TSPU_FREEZE_DETECTED" -> Event.STALLED
        connected -> Event.DROPPED
        timedOut || probe == "TIMEOUT" -> Event.TIMEOUT
        probe == "SLOW" -> Event.SLOW
        probe == "BAD_RESPONSE" -> Event.BAD
        else -> Event.FAILED
    }

    fun summary(history: JSONArray): String {
        var good = 0
        var failed = 0
        val rows = mutableListOf<String>()
        val format = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
        for (i in history.length() - 1 downTo 0) {
            val item = history.optJSONObject(i) ?: continue
            val event = Event.values().firstOrNull { it.name == item.optString("event") } ?: continue
            when (event) {
                Event.UP -> good++
                Event.CHANGED, Event.SKIP, Event.RECOVERED -> Unit
                else -> failed++
            }
            val time = format.format(java.util.Date(item.optLong("time")))
            val bytes = item.optInt("bytes").coerceIn(0, TunnelHealthProber.SIZE)
            val size = if (bytes > 0) " · ${bytes / 1024} КБ" else ""
            rows += "$time   ${name(item.optString("step"))} · ${event.label}$size"
        }
        if (rows.isEmpty()) return "Пока нет событий"
        return "Успешно $good   •   Сбои $failed\n" + rows.joinToString("\n")
    }

    private const val ALERT = 7935
    fun alert(context: Context, lost: Boolean) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!lost) { manager.cancel(ALERT); return }
            if (!manager.areNotificationsEnabled()) return
            val channel = "nova_connection_lost"
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(channel, "Обрыв VPN", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val open = PendingIntent.getActivity(context, ALERT,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(ALERT, NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_nova_power).setContentTitle("Связь с VPN потеряна")
                .setContentText("Открой Nova, чтобы проверить сеть и подключиться снова.")
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
        }
    }
}
