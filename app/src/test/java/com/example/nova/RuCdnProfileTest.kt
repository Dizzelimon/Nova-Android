package com.example.nova

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RuCdnProfileTest {
    private val id = "11111111-2222-4333-8444-555555555555"
    private val profile = RuCdnProfile.fromFields("CDN.example.org", id, "/nova")

    @Test fun acceptsFieldsAndLinkWithoutLosingTheRoute() {
        assertEquals(profile, RuCdnProfile.fromLink(profile.toUri()))
        assertTrue(RuCdnProfile.isMarked(requireNotNull(VlessConfig.parse(profile.toUri()))))
        val imported = RuCdnProfile.fromLink("vless://$id@192.0.2.1:8443?security=tls&type=xhttp&sni=edge.example.org&path=%2Fentry")
        assertEquals("192.0.2.1", imported.host)
        assertEquals("edge.example.org", imported.hostHeader)
        assertEquals(8443, imported.port)
    }

    @Test fun refusesInsecureOrIncompatibleInputs() {
        val invalid = listOf(profile.copy(uuid = "1-1-1-1-1"), profile.copy(mode = "stream-one"),
            profile.copy(allowInsecure = true), profile.copy(path = "/x#frag"), profile.copy(path = "//edge"),
            profile.copy(security = "none"), profile.copy(host = "999.2.2.2"), profile.copy(alpn = listOf("h3")))
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { RuCdnProfile.prepare(it) } }
    }

    @Test fun routesControlProbesBeforeRuAndLeavesOrdinaryProfilesAlone() {
        val json = VlessXrayConfig.build(profile, 10808)
        val root = JSONObject(json)
        val out = root.getJSONArray("outbounds").getJSONObject(0)
        val stream = out.getJSONObject("streamSettings")
        val xhttp = stream.getJSONObject("xhttpSettings")
        assertEquals("proxy", out.getString("tag"))
        assertEquals("packet-up", xhttp.getString("mode"))
        assertEquals(1, xhttp.getJSONObject("extra").getJSONObject("xmux").getInt("maxConnections"))
        assertEquals("chrome", stream.getJSONObject("tlsSettings").getString("fingerprint"))
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        assertEquals("nova-dns", rules.getJSONObject(0).getJSONArray("inboundTag").getString(0))
        assertEquals("proxy", rules.getJSONObject(1).getString("outboundTag"))
        assertEquals(TunnelHealthProber.controlHosts.map { "full:$it" }, rules.getJSONObject(1)
            .getJSONArray("domain").let { list -> (0 until list.length()).map { list.getString(it) } })
        assertEquals("geosite:category-ru", rules.getJSONObject(2).getJSONArray("domain").getString(0))
        assertEquals("geoip:ru", rules.getJSONObject(3).getJSONArray("ip").getString(0))
        assertFalse(JSONObject(VlessXrayConfig.build(profile.copy(extraParams = emptyMap()),10808)).has("routing"))
        File("../tools/probe/xray-configs").apply { mkdirs() }.resolve("ru-cdn-packet-up.json").writeText(json)
    }
}
