package com.example.nova

import android.net.Network
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

internal class WhitelistDetector {
    enum class Mode { NORMAL, WHITELIST, INCONCLUSIVE, CAPTIVE_PORTAL, OFFLINE }
    enum class Outcome { TLS_OK, TIMEOUT, DROPPED, REFUSED, DNS_ERROR, TLS_ERROR, UNAVAILABLE }
    data class Target(val host: String, val domestic: Boolean)
    data class Reading(val target: Target, val outcome: Outcome)
    data class Survey(val mode: Mode, val readings: List<Reading> = emptyList()) {
        val restricted: Boolean? get() = when (mode) {
            Mode.NORMAL -> false
            Mode.WHITELIST -> true
            else -> null
        }
    }

    companion object {
        private val targets = listOf(
            Target("gosuslugi.ru", true), Target("www.cloudflare.com", false),
            Target("ya.ru", true), Target("api2.sec-tunnel.com", false),
            Target("vk.com", true), Target("www.gstatic.com", false),
        )
        fun classify(readings: List<Reading>): Survey {
            val external = readings.filterNot { it.target.domestic }
            val externalOk = external.count { it.outcome == Outcome.TLS_OK }
            val domesticOk = readings.count { it.target.domestic && it.outcome == Outcome.TLS_OK }
            // An isolated refused connection can be a closed port. Require all three
            // distinct external targets and an independent domestic quorum.
            val allRefused = external.size == 3 && external.all { it.outcome == Outcome.REFUSED } &&
                external.map { it.target.host }.distinct().size == 3 &&
                readings.filter { it.target.domestic && it.outcome == Outcome.TLS_OK }
                    .map { it.target.host }.distinct().size >= 2
            val mode = when {
                allRefused -> Mode.WHITELIST
                externalOk >= 2 -> Mode.NORMAL
                domesticOk >= 2 && external.size >= 2 && externalOk == 0 &&
                    external.count { it.outcome == Outcome.TIMEOUT || it.outcome == Outcome.DROPPED } >= 2 -> Mode.WHITELIST
                else -> Mode.INCONCLUSIVE
            }
            return Survey(mode, readings)
        }
    }

    // Caps both running lookups and socket attempts if an OEM resolver hangs on a lost network.
    private val client = TunnelHealthProber.client().newBuilder()
        .dispatcher(Dispatcher().apply { maxRequests = 2 })
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(1600, TimeUnit.MILLISECONDS)
        .callTimeout(1800, TimeUnit.MILLISECONDS).build()
    private val dialTimes = ArrayDeque<Long>()

    @Synchronized private fun paceConnect() {
        val now = System.nanoTime() / 1_000_000
        while (dialTimes.isNotEmpty() && now - dialTimes.first() >= 400) dialTimes.removeFirst()
        if (dialTimes.size >= 2) {
            val delay = 400 - (now - dialTimes.first())
            try { Thread.sleep(delay) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            dialTimes.removeFirst()
        }
        dialTimes.addLast(System.nanoTime() / 1_000_000)
    }

    /** Caller runs on the service's single survey thread. DNS and sockets use the same network. */
    fun detect(network: Network): Survey {
        val bound = client.newBuilder().socketFactory(network.socketFactory).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = network.getAllByName(hostname).toList()
                paceConnect()
                return addresses
            }
        }).build()
        val readings = mutableListOf<Reading>()
        for (pair in targets.chunked(2)) {
            val done = CountDownLatch(pair.size)
            val calls = pair.map { target ->
                val answer = AtomicReference<Outcome>()
                val connecting = java.util.concurrent.atomic.AtomicBoolean()
                val call = bound.newBuilder().eventListener(object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connecting.set(true)
                    }
                }).build().newCall(Request.Builder().url("https://${target.host}/").head().build())
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                        answer.compareAndSet(null, Outcome.TLS_OK)
                        done.countDown()
                    }
                    override fun onFailure(call: Call, e: IOException) {
                        answer.compareAndSet(null, when {
                            e is UnknownHostException -> Outcome.DNS_ERROR
                            e is SSLException -> Outcome.TLS_ERROR
                            !connecting.get() -> Outcome.UNAVAILABLE
                            e is InterruptedIOException -> Outcome.TIMEOUT
                            e is ConnectException -> Outcome.REFUSED
                            e is SocketException -> Outcome.DROPPED
                            else -> Outcome.UNAVAILABLE
                        })
                        done.countDown()
                    }
                })
                Triple(call, answer, connecting)
            }
            try {
                done.await(1900, TimeUnit.MILLISECONDS)
                pair.forEachIndexed { i, target ->
                    val (_, answer, connecting) = calls[i]
                    readings += Reading(target, answer.get() ?: if (connecting.get()) Outcome.TIMEOUT else Outcome.UNAVAILABLE)
                }
            } finally {
                calls.forEach { it.first.cancel() }
            }
        }
        return classify(readings)
    }
}
