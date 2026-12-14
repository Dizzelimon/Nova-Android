package com.example.nova

import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Reads the same immutable prefix from either mirror. No redirects, compression or HTTP cache. */
internal class TunnelHealthProber(
    private val sources: List<String> = controlSources,
    private val expectedHash: String = "67b8982d7ce00a194b73d4a4c9bebb1b8fa1741b465b6414b2dabe07fad3a105",
    private val timeoutMs: Long = 5_000,
    private val onProgress: (Int) -> Unit = {},
) {
    enum class Status { HEALTHY, TSPU_FREEZE_DETECTED, SLOW, TIMEOUT, BAD_RESPONSE, NETWORK_ERROR, CANCELLED }
    enum class Phase(val label: String) {
        OPEN("установка соединения"), TLS("TLS"), HEADERS("ожидание HTTP"), BODY("получение данных"),
        DIGEST("проверка хеша"), DNS("ошибка DNS"), REFUSED("отказ в соединении"), CERT("ошибка TLS")
    }
    data class Result(val status: Status, val bytes: Int, val firstByteMs: Long?, val durationMs: Long,
                      val phase: Phase = Phase.OPEN, val responseCode: Int = 0)

    companion object {
        private val controlSources = listOf(
            "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js",
            "https://cdnjs.cloudflare.com/ajax/libs/jquery/3.7.1/jquery.min.js",
        )
        val controlHosts = controlSources.map { java.net.URI(it).host }
        const val SIZE = 36 * 1024
        const val DNS_TIMEOUT_MS = 22_000L
        private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1) { job ->
            Thread(job, "NovaProbeDeadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        private fun now() = System.nanoTime() / 1_000_000
        fun client() = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
    }

    internal inner class Flight(client: OkHttpClient, url: String, private val slowDns: Boolean) {
        private val flightTimeout = if (slowDns) DNS_TIMEOUT_MS else timeoutMs
        private val start = now()
        private val done = CountDownLatch(1)
        private var deadline: java.util.concurrent.ScheduledFuture<*>? = null
        @Volatile private var phase = Phase.OPEN
        @Volatile private var responseCode = 0
        @Volatile private var tlsAt = -1L
        @Volatile private var lastProgress = -1L
        @Volatile private var firstByte = -1L
        @Volatile private var count = 0
        private var reportedAt = 0L
        @Volatile var result: Result? = null
            private set
        @Volatile var observed = false
            private set
        @Volatile var finishedAt = 0L
            private set
        private val call = client.newBuilder()
            // The default 10 s socket timeout used to terminate a 22 s DNS probe early.
            // One wall-clock deadline still covers connection, TLS and the complete body.
            .apply {
                if (slowDns) {
                    connectTimeout(flightTimeout, TimeUnit.MILLISECONDS)
                    readTimeout(flightTimeout, TimeUnit.MILLISECONDS)
                    writeTimeout(flightTimeout, TimeUnit.MILLISECONDS)
                }
            }
            .callTimeout(flightTimeout, TimeUnit.MILLISECONDS)
            .eventListener(object : EventListener() {
                override fun secureConnectStart(call: Call) { phase = Phase.TLS }
                override fun secureConnectEnd(call: Call, handshake: Handshake?) {
                    if (handshake != null) {
                        tlsAt = now()
                        phase = Phase.HEADERS
                    }
                }
            }).build().newCall(Request.Builder().url(url)
                .header("Range", "bytes=0-${SIZE - 1}")
                .header("Cache-Control", "no-cache")
                .header("Accept-Encoding", "identity").build())

        private fun timedOut(): Status {
            if (tlsAt < 0) return Status.TIMEOUT
            val idle = now() - maxOf(tlsAt, lastProgress)
            if (slowDns) {
                // A slow DNS carrier can spend seconds waiting for the first byte.
                if (count == 0) return Status.TIMEOUT
                return if (count >= 15 * 1024 && idle >= 5_000) Status.TSPU_FREEZE_DETECTED else Status.SLOW
            }
            return if (idle >= minOf(1_000L, flightTimeout / 2)) Status.TSPU_FREEZE_DETECTED else Status.SLOW
        }

        @Synchronized private fun finish(status: Status): Result {
            result?.let { return it }
            finishedAt = now()
            val value = Result(status, count, firstByte.takeIf { it >= 0 }?.minus(start), finishedAt - start,
                phase, responseCode)
            result = value
            deadline?.cancel(false)
            done.countDown()
            return value
        }

        internal fun start() {
            deadline = deadlines.schedule({
                finish(timedOut())
                call.cancel()
            }, (start + flightTimeout - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    phase = when (e) {
                        is java.net.UnknownHostException -> Phase.DNS
                        is java.net.ConnectException -> Phase.REFUSED
                        is javax.net.ssl.SSLException -> Phase.CERT
                        else -> phase
                    }
                    finish(if (e is InterruptedIOException || now() - start >= flightTimeout) timedOut() else Status.NETWORK_ERROR)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        responseCode = it.code
                        val body = it.body
                        val validRange = it.code == 206 && it.header("Content-Range")
                            ?.matches(Regex("bytes 0-${SIZE - 1}/(?:[0-9]+|\\*)", RegexOption.IGNORE_CASE)) == true
                        if ((it.code != 200 && !validRange) || body == null ||
                            !it.header("Content-Encoding", "identity").equals("identity", true)) {
                            finish(Status.BAD_RESPONSE)
                            return
                        }
                        phase = Phase.BODY
                        val digest = MessageDigest.getInstance("SHA-256")
                        val buffer = ByteArray(4096)
                        try {
                            val input = body.byteStream()
                            while (count < SIZE && result == null) {
                                if (now() - start >= flightTimeout) {
                                    finish(timedOut())
                                    return
                                }
                                val read = input.read(buffer, 0, minOf(buffer.size, SIZE - count))
                                if (read < 0) {
                                    finish(Status.BAD_RESPONSE)
                                    return
                                }
                                if (firstByte < 0) firstByte = now()
                                lastProgress = now()
                                count += read
                                digest.update(buffer, 0, read)
                                if (count < SIZE && (reportedAt == 0L || lastProgress - reportedAt >= 450L)) {
                                    reportedAt = lastProgress
                                    report(this@Flight, count)
                                }
                            }
                            phase = Phase.DIGEST
                            val hash = digest.digest().joinToString("") { b -> "%02x".format(b) }
                            finish(when {
                                now() - start >= flightTimeout -> Status.SLOW
                                hash == expectedHash -> Status.HEALTHY
                                else -> Status.BAD_RESPONSE
                            })
                        } catch (e: IOException) {
                            onFailure(call, e)
                        }
                    }
                }
            })
        }

        fun poll(): Result? = result?.also { observed = true }

        /** Also bounds the caller when an Android DNS lookup outlives OkHttp cancellation. */
        fun await(): Result {
            try {
                done.await((start + flightTimeout - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result(Status.CANCELLED, 0, null, 0)
            }
            poll()?.let { return it }
            val expired = finish(timedOut())
            call.cancel()
            observed = true
            return expired
        }

        fun cancel() {
            finish(Status.CANCELLED)
            call.cancel()
        }
    }

    private var active: Flight? = null
    private var activeKey: Any? = null
    private var source = 0

    @Synchronized fun request(key: Any, client: OkHttpClient, slowDns: Boolean = false): Flight {
        val previous = active
        if (previous != null && key == activeKey) {
            val value = previous.result ?: return previous
            val ttl = if (value.status == Status.HEALTHY) 30_000L else 2_000L
            if ((!previous.observed && value.status != Status.HEALTHY) || now() - previous.finishedAt < ttl) return previous
        }
        if (previous?.result != null && previous.result?.status !in listOf(Status.HEALTHY, Status.CANCELLED)) {
            source = (source + 1) % sources.size
        }
        previous?.cancel()
        activeKey = key
        return Flight(client, sources[source], slowDns).also {
            active = it
            onProgress(0)
            it.start()
        }
    }

    @Synchronized private fun report(flight: Flight, count: Int) {
        if (flight === active && flight.result == null) onProgress(count)
    }

    @Synchronized fun owns(flight: Flight) = active === flight

    @Synchronized fun invalidate() {
        val status = active?.result?.status
        if (status != null && status != Status.HEALTHY && status != Status.CANCELLED) source = (source + 1) % sources.size
        active?.cancel()
        active = null
        activeKey = null
    }
}
