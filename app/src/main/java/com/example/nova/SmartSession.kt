package com.example.nova

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import org.json.JSONObject
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Session owned by the tun2proxy thread, including in-place DNS engine recovery. */
internal object SmartSession {
    fun run(c: Context, tunFd: Int, port: Int, restricted: Boolean, network: () -> Network?,
            native: (String, Int) -> Int): Int {
        fun base() = native("socks5://127.0.0.1:$port",tunFd)
        RouteStore.update(c,"smartStatus" to null)
        if (!restricted || Build.VERSION.SDK_INT < 29) return base()
        val config = runCatching { RouteStore.smart(c) }.getOrNull()
        if (config == null || !config.optBoolean("enabled")) return base()
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return base()
        val apps = config.optString("apps").lines().filter { it.isNotBlank() }.take(SmartRoutes.MAX_APPS)
        val allowed = apps.mapNotNull { name ->
            runCatching {
                val uid = c.packageManager.getApplicationInfo(name,0).uid
                uid.takeIf { uid != c.applicationInfo.uid && c.packageManager.getPackagesForUid(uid)?.singleOrNull() == name }
            }.getOrNull()
        }.toSet()
        if (allowed.isEmpty()) {
            RouteStore.update(c,"smartStatus" to "Только VPN · выбранные приложения не найдены")
            return base()
        }
        val selections = SmartSelection()
        val dial = SmartDial(port)
        val relay = runCatching { SmartRelay(dial,selections) {
            RouteStore.update(c,"smartStatus" to if (selections.snapshot().second.isEmpty())
                "Прокси недоступен · только VPN" else "Переход на резервный прокси")
        } }.getOrNull() ?: return base()
        val pair = FileDescriptor()
        val engine = FileDescriptor()
        val endpoint = try {
            Os.socketpair(OsConstants.AF_UNIX,OsConstants.SOCK_DGRAM,0,pair,engine)
            Os.fcntlInt(pair,OsConstants.F_SETFL,OsConstants.O_NONBLOCK)
            ParcelFileDescriptor.dup(engine)
        } catch (_: Exception) {
            relay.close()
            if (pair.valid()) runCatching { Os.close(pair) }
            return base()
        } finally {
            if (engine.valid()) runCatching { Os.close(engine) }
        }
        val tun = ParcelFileDescriptor.adoptFd(tunFd)
        val alive = AtomicBoolean(true)
        val packets = SmartPackets { p, localPort ->
            runCatching {
                fun address(i: Int, port: Int) = InetSocketAddress(InetAddress.getByAddress(p.copyOfRange(i,i+4)),port)
                cm.getConnectionOwnerUid(OsConstants.IPPROTO_TCP,address(12,localPort),address(16,443)) in allowed
            }.getOrDefault(false)
        }
        val probe = SmartProbe(dial)
        val monitor = SmartMonitor(c,config,cm,network,selections,probe)
        val pump = thread(name = "NovaSmartTun", isDaemon = true) {
            try {
                pump(tun.fileDescriptor,pair,packets,alive)
            } catch (_: Exception) {
                if (alive.get()) RouteStore.update(c,"smartStatus" to "Остановлен обмен с VPN")
            } finally {
                alive.set(false)
                runCatching { Os.close(pair) }
            }
        }
        try {
            relay.start()
            monitor.start()
            return native(relay.url,endpoint.detachFd())
        } finally {
            alive.set(false)
            monitor.close()
            relay.close()
            runCatching { pump.join(750) }
            endpoint.close()
            tun.close()
        }
    }

    // One datagram per IP packet. Backpressure must not wedge the opposite direction.
    private fun pump(tun: FileDescriptor, pair: FileDescriptor, packets: SmartPackets, alive: AtomicBoolean) {
        val fds = arrayOf(tun,pair).map { file ->
            StructPollfd().apply { fd = file; events = OsConstants.POLLIN.toShort() }
        }.toTypedArray()
        val data = ByteArray(65535)
        while (alive.get()) {
            try {
                if (Os.poll(fds,250) == 0) continue
                for (i in 0..1) {
                    val events = fds[i].revents.toInt()
                    if (events and (OsConstants.POLLHUP or OsConstants.POLLERR or OsConstants.POLLNVAL) != 0) return
                    if (events and OsConstants.POLLIN == 0) continue
                    val n = Os.read(fds[i].fd,data,0,data.size)
                    if (n <= 0) return
                    if (packets.forward(data,n,i == 0,SystemClock.elapsedRealtime()))
                        Os.write(fds[1-i].fd,data,0,n)
                }
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) throw e
            }
        }
    }
}

/** At most one comparison in flight. Discard all results on network changes. */
private class SmartMonitor(
    private val context: Context, private val config: JSONObject, private val cm: ConnectivityManager,
    private val network: () -> Network?, private val routes: SmartSelection, private val probe: SmartProbe,
) {
    private val stopped = AtomicBoolean(false)
    private var worker: Thread? = null
    private val memory = context.getSharedPreferences("smart-best",Context.MODE_PRIVATE)

    fun start() {
        worker = thread(name = "NovaSmartProbe", isDaemon = true) {
            var last: Network? = null
            var next = 0L
            while (!stopped.get()) {
                try {
                    val net = network()
                    if (net != last) {
                        routes.reset()
                        last = net
                        next = 0L
                        status("Умный маршрут · только VPN")
                    }
                    if (net != null && SystemClock.elapsedRealtime() >= next) {
                        compare(net)
                        next = SystemClock.elapsedRealtime() + 15 * 60_000
                    }
                    Thread.sleep(4000)
                } catch (_: InterruptedException) { return@thread }
                catch (_: Exception) {
                    routes.reset()
                    status("Проверка недоступна · только VPN")
                    next = SystemClock.elapsedRealtime() + 60_000
                    if (!stopped.get()) SystemClock.sleep(2000)
                }
            }
        }
    }

    private fun status(text: String) {
        if (!stopped.get()) RouteStore.update(context,"smartStatus" to text)
    }

    private fun compare(net: Network) {
        val (epoch,old) = routes.snapshot()
        fun stale() = stopped.get() || net != network()
        status("Сравниваем VPN и прокси…")
        val own = SmartRoutes.parse(config.optString("manual"))
        val url = config.optString("feed")
        val extra = if (url.isBlank()) emptyList() else runCatching { probe.feed(url) }.getOrNull()
        val pool = (own + extra.orEmpty()).distinct().take(SmartRoutes.MAX_HOPS)
        if (pool.isEmpty()) {
            routes.reset()
            status("Нет доступных профилей · только VPN")
            return
        }
        val kind = if (cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
            "wifi" else "mobile"
        fun id(hop: SmartHop) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(hop.uri().toByteArray()).joinToString("") { "%02x".format(it) }
        val best = old.firstOrNull() ?: pool.find { id(it) == memory.getString(kind,null) }
        val ordered = pool.sortedByDescending { it == best }
        if (stale()) return
        var video = config.optBoolean("video",true)
        var base = probe.measure(null,video)
        if (base == null && video && !stale()) {
            video = false
            base = probe.measure(null,false)
        }
        val samples = mutableMapOf<SmartHop,Long>()
        for (hop in ordered) {
            if (stale()) return
            probe.measure(hop,video)?.let { samples[hop] = it }
        }
        if (stale()) return
        val ranked = SmartRoutes.rank(base,samples,best)
        if (!routes.publish(epoch,ranked)) return
        val winner = ranked.firstOrNull()
        val label = if (video) "MP4" else "36 КиБ"
        val choice = if (winner == null) "Только VPN" else "VPN + ${winner.scheme.uppercase()} · ${samples[winner]} мс"
        if (winner != null) memory.edit().putString(kind,id(winner)).apply()
        status("$choice · $label · VPN ${base?.toString() ?: "—"} мс · прокси ${samples.size}/${pool.size}" +
            if (extra == null) " · нет подписки" else "")
    }
    fun close() {
        stopped.set(true)
        probe.close()
        worker?.interrupt()
    }
}
