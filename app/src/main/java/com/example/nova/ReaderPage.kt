package com.example.nova

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal data class ReaderEntry(val title: String, val url: HttpUrl?, val copy: String = "", val summary: Boolean = false)
internal data class ReaderPage(val url: HttpUrl, val title: String, val text: String, val links: List<ReaderEntry>)

internal object ReaderHttp {
    private const val MAX_BYTES = 640 * 1024
    private const val MAX_TEXT = 48_000

    fun https(raw: String) = raw.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.encodedUsername.isEmpty() && it.encodedPassword.isEmpty()
    }

    fun client(port: Int?): OkHttpClient {
        val proxy = if (port == null) Proxy.NO_PROXY else Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        return OkHttpClient.Builder().proxy(proxy).followRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build()
    }

    fun fetch(client: OkHttpClient, first: HttpUrl, register: (Call) -> Unit): ReaderPage {
        var url = first
        repeat(6) {
            val call = client.newCall(Request.Builder().url(url).build())
            register(call)
            call.execute().use { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    url = response.header("Location")?.let(url::resolve)?.let { https(it.toString()) }
                        ?: throw IOException("Перенаправление за пределы HTTPS.")
                } else {
                    if (!response.isSuccessful) throw IOException("Сайт ответил HTTP ${response.code}.")
                    val body = response.body ?: throw IOException("Пустой ответ.")
                    val type = body.contentType()
                    val mime = type?.let { "${it.type}/${it.subtype}" }.orEmpty()
                    if (mime !in setOf("", "text/html", "application/xhtml+xml", "text/plain", "application/xml",
                            "text/xml", "application/rss+xml", "application/atom+xml")) throw IOException("Нужен текст или RSS.")
                    val source = body.source()
                    val truncated = source.request(MAX_BYTES + 1L)
                    val bytes = source.readByteArray(minOf(source.buffer.size, MAX_BYTES.toLong()))
                    val page = parse(url, mime, type?.charset()?.name(), bytes)
                    return if (truncated) page.copy(text = page.text + "\n\nПоказана часть ответа.") else page
                }
            }
        }
        throw IOException("Слишком много перенаправлений.")
    }

    fun parse(url: HttpUrl, mime: String, charset: String?, bytes: ByteArray): ReaderPage {
        if (mime == "text/plain") return ReaderPage(url, url.host,
            bytes.toString(charset?.let { java.nio.charset.Charset.forName(it) } ?: Charsets.UTF_8).take(MAX_TEXT), emptyList())
        val prefix = bytes.decodeToString(0, minOf(512, bytes.size)).trimStart('\uFEFF',' ','\n','\t','\r')
        val xml = (mime.contains("xml") && mime != "application/xhtml+xml") ||
            listOf("<?xml", "<rss", "<feed", "<rdf:RDF").any { prefix.startsWith(it, true) }
        val doc = Jsoup.parse(bytes.inputStream(), charset, url.toString(), if (xml) Parser.xmlParser() else Parser.htmlParser())
        fun target(value: String): HttpUrl? = value.takeIf { it.isNotBlank() && !it.startsWith("#") }
            ?.let(url::resolve)?.let { https(it.toString()) }
        if (xml && doc.selectFirst("rss,feed,item,entry") != null) {
            val entries = doc.select("item,entry").take(40).map { entry ->
                val full = entry.children().firstOrNull { it.tagName() in setOf("content", "content:encoded") && it.hasText() }
                val embed = full ?: entry.selectFirst("description,summary")
                val anchor = entry.select("link").firstOrNull { it.attr("rel") in setOf("", "alternate") }
                val href = anchor?.attr("href")?.ifBlank { anchor.text() } ?: entry.selectFirst("guid")?.text().orEmpty()
                ReaderEntry(entry.selectFirst("title")?.text()?.take(200).orEmpty().ifBlank { "Публикация" },
                    target(href), embed?.let { Jsoup.parseBodyFragment(it.text()).text().take(MAX_TEXT) }.orEmpty(), full == null)
            }
            return ReaderPage(url, doc.selectFirst("channel > title,feed > title")?.text() ?: url.host,
                "Публикаций на экране: ${entries.size}", entries)
        }
        doc.select("script,style,noscript,iframe,form,nav,template,svg").remove()
        val main = doc.selectFirst("article") ?: doc.selectFirst("main") ?: doc.body()
        val links = linkedMapOf<HttpUrl, ReaderEntry>()
        fun add(label: String, href: String) {
            val link = target(href) ?: return
            if (links.size < 40) links.putIfAbsent(link, ReaderEntry(label.ifBlank { link.host }.take(200), link))
        }
        doc.select("head link[rel][href]").filter { it.attr("type").substringBefore(';').lowercase() in
            setOf("application/rss+xml","application/atom+xml") && "alternate" in it.attr("rel").lowercase().split(Regex("\\s+")) }
            .forEach { add("Лента • " + it.attr("title").ifBlank { url.host }, it.absUrl("href")) }
        main.select("a[href]").forEach { add(it.text(), it.absUrl("href")) }
        val paragraphs = main.select("h1,h2,h3,p,pre")
        val text = if (paragraphs.isEmpty()) main.text() else paragraphs.joinToString("\n\n") { it.text() }
        return ReaderPage(url, doc.title().ifBlank { url.host }, text.take(MAX_TEXT), links.values.toList())
    }
}
