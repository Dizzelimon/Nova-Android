package com.example.nova

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.view.View
import org.json.JSONObject
import java.util.Locale

internal object DashboardMetrics {
    fun size(bytes: Long): String = when {
        bytes < 0 -> "—"
        bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.2f ГБ", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f МБ", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.ROOT, "%.1f КБ", bytes / 1024.0)
        else -> "$bytes Б"
    }

    fun clock(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    fun rate(current: Long, old: Long, elapsed: Long): Long? {
        if (current < old || old < 0 || elapsed !in 200L..10_000L) return null
        return (current - old) * 1000L / elapsed
    }

    fun remaining(deadline: Long, now: Long): String {
        val left = deadline - now
        return if (left in 1..180_000L) "до ${(left + 999) / 1000} с" else ""
    }

    fun probe(live: JSONObject): String {
        val count = live.optInt("bytes").coerceIn(0, TunnelHealthProber.SIZE)
        val total = TunnelHealthProber.SIZE / 1024
        val received = if (count % 1024 == 0) "${count / 1024}" else
            String.format(Locale.ROOT, "%.1f", count / 1024.0)
        return when (live.optString("probe")) {
            "READING" -> "Проверяем связь · $received из $total КБ"
            "HEALTHY" -> "Проверено $total КБ" + if (live.has("first")) " · первый байт ${live.optLong("first")} мс" else ""
            "BAD_RESPONSE" -> "Контрольный ответ не прошёл проверку"
            "TIMEOUT" -> "Сервер не ответил вовремя"
            "SLOW" -> "Медленная связь · $received из $total КБ"
            "TSPU_FREEZE_DETECTED" -> "Передача остановилась · $received из $total КБ"
            "NETWORK_ERROR" -> "Ошибка соединения"
            else -> ""
        }
    }
}

internal class SpeedChart(context: Context) : View(context) {
    private val samples = FloatArray(30)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private var since = 0L
    private var previous = 0L
    private var rx = -1L
    private var tx = -1L
    private var count = 0

    private var tunnel = false
    fun reset() {
        previous = 0
        rx = -1
        tx = -1
        count = 0
        visibility = GONE
    }

    fun sample(live: JSONObject, accent: Int): String {
        val start = live.optLong("since")
        val now = SystemClock.elapsedRealtime()
        if (start <= 0 || start > now) { reset(); return "" }
        if (start != since) { reset(); since = start }
        val measured = live.has("appRx") && live.has("appTx")
        if (live.optBoolean("restricted") && !measured) {
            reset()
            return DashboardMetrics.clock(now - start) + " · Нет замера трафика туннеля"
        }
        if (measured != tunnel) { reset(); tunnel = measured }
        val currentRx = if (measured) live.optLong("appRx") else TrafficStats.getUidRxBytes(Process.myUid())
        val currentTx = if (measured) live.optLong("appTx") else TrafficStats.getUidTxBytes(Process.myUid())
        val elapsed = now - previous
        val down = DashboardMetrics.rate(currentRx, rx, elapsed)
        val up = DashboardMetrics.rate(currentTx, tx, elapsed)
        if (elapsed >= 200) {
            previous = now
            rx = currentRx
            tx = currentTx
        }
        val baseRx = live.optLong("baseRx", -1)
        val baseTx = live.optLong("baseTx", -1)
        val used = if (measured) "   ·   Через туннель " + DashboardMetrics.size(currentRx + currentTx)
            else if (baseRx in 0..currentRx && baseTx in 0..currentTx)
            "   ·   Всего Nova ${DashboardMetrics.size(currentRx - baseRx + currentTx - baseTx)}" else ""
        val time = DashboardMetrics.clock(now - start)
        if (down == null || up == null) return time + used
        samples.copyInto(samples, 0, 1)
        samples[samples.lastIndex] = down.toFloat()
        count = (count + 1).coerceAtMost(samples.size)
        line.color = accent
        visibility = if (count >= 2) VISIBLE else GONE
        invalidate()
        return "$time$used\n↓ ${DashboardMetrics.size(down)}/с    ↑ ${DashboardMetrics.size(up)}/с"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (count < 2) return
        val first = samples.size - count
        var peak = 1024f
        for (i in first..samples.lastIndex) peak = maxOf(peak, samples[i])
        val bottom = height - line.strokeWidth
        line.alpha = 45
        canvas.drawLine(0f, bottom, width.toFloat(), bottom, line)
        line.alpha = 255
        path.reset()
        for (i in first..samples.lastIndex) {
            val x = (i - first) * width.toFloat() / (count - 1)
            val y = bottom - (bottom - line.strokeWidth) * samples[i] / peak
            if (i == first) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
    }
}
