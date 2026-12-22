package com.example.nova

import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Isolated HTTP client: no direct DNS, redirects, proxy selectors or connection reuse across routes. */
internal class SmartProbe(private val dial: SmartDial, private val client: OkHttpClient = TunnelHealthProber.client()) : Closeable {
    @Volatile private var current: Call? = null
    @Volatile private var closed = false

    private fun <T> request(url: String, hop: SmartHop?, range: Boolean, read: (okhttp3.Response) -> T): T {
        val host = URI(SmartRoutes.httpsUrl(url)).host
        val route = client.newBuilder().proxy(Proxy.NO_PROXY)
            .socketFactory(dial.factory(host,hop))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(host.equals(hostname,true))
                    return listOf(InetAddress.getByAddress(byteArrayOf(127,0,0,1)))
                }
            })
            .connectTimeout(15,TimeUnit.SECONDS).readTimeout(15,TimeUnit.SECONDS)
            .callTimeout(22,TimeUnit.SECONDS).build()
        val call = route.newCall(Request.Builder().url(url)
            .header("Accept-Encoding","identity").header("Cache-Control","no-cache")
            .apply { if (range) header("Range","bytes=0-${TunnelHealthProber.SIZE-1}") }.build())
        current = call
        try {
            check(!closed)
            return call.execute().use {
                require(it.header("Content-Encoding","identity").equals("identity",true))
                read(it)
            }
        } finally { current = null }
    }

    fun feed(url: String): List<SmartHop> = request(url,null,false) { response ->
        require(response.code == 200)
        val source = requireNotNull(response.body).source()
        require(!source.request(SmartRoutes.MAX_BYTES + 1L))
        SmartRoutes.parse(source.readUtf8())
    }

    fun measure(hop: SmartHop?, video: Boolean): Long? = runCatching {
        val started = System.nanoTime()
        val size = TunnelHealthProber.SIZE
        val url = if (video) "https://media.w3.org/2010/05/sintel/trailer.mp4"
            else "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js"
        request(url,hop,true) { response ->
            val range = response.code == 206 && response.header("Content-Range")
                ?.matches(Regex("bytes 0-${size-1}/[0-9]+", RegexOption.IGNORE_CASE)) == true
            require(range || response.code == 200 && !video)
            val bytes = requireNotNull(response.body).source().readByteArray(size.toLong())
            if (video) {
                require(response.header("Content-Type")?.substringBefore(';') == "video/mp4")
                require(String(bytes,4,4,Charsets.US_ASCII) == "ftyp")
            } else {
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                require(digest == "67b8982d7ce00a194b73d4a4c9bebb1b8fa1741b465b6414b2dabe07fad3a105")
            }
            ((System.nanoTime() - started)/1_000_000L).coerceAtLeast(1)
        }
    }.getOrNull()

    override fun close() {
        closed = true
        current?.cancel()
    }
}
