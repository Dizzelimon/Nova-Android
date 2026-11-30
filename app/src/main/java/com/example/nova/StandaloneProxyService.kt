package com.example.nova

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import java.util.concurrent.Executors

internal data class ProxyStatus(val message: String, val running: Boolean = false, val port: Int? = null)

class StandaloneProxyService : Service() {
    companion object {
        private const val CHANNEL = "standalone_proxy"
        private const val ID = 7934
        private const val STOP = "com.example.nova.STOP_LOOPBACK"
        private val worker = Executors.newSingleThreadExecutor()
        internal val status = MutableLiveData(ProxyStatus("Прокси выключен."))
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, StandaloneProxyService::class.java))
        }
        fun stop(context: Context) {
            context.startService(Intent(context, StandaloneProxyService::class.java).setAction(STOP))
        }
    }

    private val engine = StormDnsEngine("standalone-dns")
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var started = false

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, ID, Intent(this, ReaderActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val stop = PendingIntent.getService(this, ID, Intent(this, javaClass).setAction(STOP), flags)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Nova • прокси без VPN").setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, "Остановить", stop).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopped = true
            status.value = ProxyStatus("Прокси выключен.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        started = true
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Прокси без VPN", NotificationManager.IMPORTANCE_LOW))
        }
        val waiting = "Ищем путь через встроенный DNS-профиль…"
        startForeground(ID, notification(waiting))
        status.value = ProxyStatus(waiting, true)
        worker.execute {
            var reason = "Прокси остановлен."
            try {
                val cm = getSystemService(ConnectivityManager::class.java)
                val net = cm.activeNetwork
                if (net == null) {
                    reason = "Нет активной сети."
                } else {
                    val profile = DnsServerFeed.builtInProfile(DnsServerFeed.current(this))
                    val endpoint = DnsProfileList().toEndpoint(profile)
                    val carriers = DnsServerFeed.directCarriers(this) {}.map { DnsTunnelResolver(DnsTunnelResolver.TYPE_UDP, it) }
                    val system = cm.getLinkProperties(net)?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
                    val resolvers = DnsTunnelConfig.resolverOrder(system, endpoint.copy(extraResolvers = carriers + endpoint.extraResolvers))
                    if (stopped) return@execute
                    val port = engine.start(this, profile, resolvers, {}, { stopped || cm.activeNetwork != net }, preferredPort = 17781)
                    if (port > 0 && !stopped && cm.activeNetwork == net) {
                        main.post {
                            if (!stopped) {
                                val message = "SOCKS5 • 127.0.0.1:$port"
                                status.value = ProxyStatus(message, true, port)
                                manager.notify(ID, notification(message))
                            }
                        }
                        while (!stopped && engine.isRunning() && cm.activeNetwork == net) Thread.sleep(500)
                    }
                    reason = if (cm.activeNetwork != net) "Сеть сменилась. Запусти прокси снова."
                        else if (port == 0) "Не удалось запустить DNS-профиль в этой сети."
                        else "DNS-соединение завершилось."
                }
            } catch (_: Exception) {
                reason = "DNS-профиль недоступен. Проверь подключение и повтори."
            } finally {
                engine.stop {}
                main.post {
                    if (!stopped) {
                        stopped = true
                        status.value = ProxyStatus(reason)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!stopped) status.value = ProxyStatus("Прокси выключен.")
        stopped = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
