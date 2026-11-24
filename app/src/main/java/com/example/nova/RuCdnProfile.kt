package com.example.nova

import org.json.JSONArray
import org.json.JSONObject
import java.net.IDN
import java.net.URI
import java.util.Locale
import java.util.UUID

object RuCdnProfile {
    const val MARKER = "nova-ru-cdn"

    fun isMarked(profile: VlessConfig) = profile.extraParams[MARKER] == "1"

    private fun domain(raw: String): String {
        val name = IDN.toASCII(raw.trim(), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        require(name.length in 3..253 && name.contains('.') &&
            name.split('.').all { it.length in 1..63 } && !name.all { it.isDigit() || it == '.' }
        ) { "Укажите домен CDN без схемы и порта." }
        return name
    }

    fun fromFields(host: String, uuid: String, path: String) =
        prepare(VlessConfig(uuid.trim(), domain(host), 443, network = "xhttp", security = "tls", path = path))

    fun fromLink(link: String) =
        prepare(requireNotNull(VlessConfig.parse(link.trim())) { "Не удалось прочитать ссылку VLESS." })

    fun prepare(input: VlessConfig): VlessConfig {
        require(input.network == "xhttp" && input.security == "tls" && !input.allowInsecure &&
            input.flow.isBlank() && input.encryption in setOf("", "none")
        ) { "Нужен VLESS/XHTTP с проверкой TLS." }
        require(input.port in 1..65535 && input.mode in setOf("", "auto", "packet-up")) { "Неподходящий порт или режим XHTTP." }
        val uuid = runCatching { UUID.fromString(input.uuid).toString() }.getOrNull()
        require(uuid != null && uuid.equals(input.uuid, true)) { "Укажите полный UUID." }
        val path = input.path
        require(path.startsWith('/') && !path.startsWith("//") && path.length <= 2048 &&
            path.none { it.isWhitespace() || it.isISOControl() || it == '\\' } &&
            runCatching { URI(path).rawPath == path }.getOrDefault(false)
        ) { "Укажите путь XHTTP с начальным /." }
        val sni = domain(input.sni.ifBlank { input.hostHeader.ifBlank { input.host } })
        val authority = domain(input.hostHeader.ifBlank { sni })
        val host = input.host.trim()
        val destination = when {
            ':' in host -> {
                require('[' !in host && ']' !in host && '%' !in host &&
                    runCatching { URI("https://[$host]/").host != null }.getOrDefault(false)) { "Проверьте IPv6." }
                host
            }
            host.all { it.isDigit() || it == '.' } -> {
                require(host.split('.').size == 4 && host.split('.').all { it.toIntOrNull() in 0..255 }) { "Проверьте IPv4." }
                host
            }
            else -> domain(host)
        }
        require(input.alpn.isEmpty() || "h2" in input.alpn) { "Профиль требует HTTP/2." }
        require(input.extraParams.all { (key, value) ->
            key == MARKER || key == "extra" && value in setOf("", "{}", "null")
        }) { "Нестандартные параметры поддерживает обычный профиль VLESS." }
        return input.copy(uuid = uuid, host = destination, sni = sni, hostHeader = authority,
            mode = "packet-up", fingerprint = "chrome", alpn = listOf("h2"), extraParams = mapOf(MARKER to "1"))
    }

    internal fun configure(root: JSONObject) {
        val outbounds = root.getJSONArray("outbounds")
        val xhttp = outbounds.getJSONObject(0).getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        xhttp.put("extra", JSONObject().put("xPaddingBytes", "100-1000")
            .put("xmux", JSONObject().put("maxConnections", 1)))
        outbounds.put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
        root.getJSONArray("inbounds").getJSONObject(0).getJSONObject("sniffing").put("routeOnly", true)
        root.put("dns", JSONObject().put("tag", "nova-dns").put("servers", JSONArray().put("https://1.1.1.1/dns-query")))
        fun rule(key: String, values: List<String>, outbound: String) =
            JSONObject().put(key, JSONArray(values)).put("outboundTag", outbound)
        val rules = JSONArray()
            .put(rule("inboundTag", listOf("nova-dns"), "proxy"))
            .put(rule("domain", TunnelHealthProber.controlHosts.map { "full:$it" }, "proxy"))
            .put(rule("domain", listOf("geosite:category-ru"), "direct"))
            .put(rule("ip", listOf("geoip:ru"), "direct"))
        root.put("routing", JSONObject().put("domainStrategy", "IPIfNonMatch").put("rules", rules))
    }
}
