package com.example.nova

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Community has a different package, release channel and signing key. Never merge the two feeds. */
internal object CommunityReleases {
    private const val REPO = "Dizzelimon/Nova-Android"
    const val PAGE = "https://github.com/$REPO/releases"
    private val versionPattern = Regex("""[0-9]{1,6}([.][0-9]{1,6}){2}-community[.][0-9]{1,6}""")
    val checksum = Regex("[a-fA-F0-9]{64}")

    private fun url(version: String, suffix: String) =
        "$PAGE/download/v$version/Nova-Android-$version$suffix.apk"

    fun accepts(metadata: ApkUpdateMetadata): Boolean = with(metadata) {
        versionPattern.matches(version) && checksum.matches(sha256) &&
            (url == url(version, "") || url == url(version, "-arm64"))
    }

    fun select(json: JSONObject, abis: List<String>): ApkUpdateMetadata? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val tag = json.optString("tag_name")
        if (!tag.startsWith("v")) return null
        val version = tag.drop(1)
        if (!versionPattern.matches(version)) return null
        val assets = json.optJSONArray("assets") ?: return null
        val variants = when {
            "arm64-v8a" in abis -> listOf("-arm64", "")
            "armeabi-v7a" in abis -> listOf("")
            else -> return null
        }
        for (variant in variants) {
            val target = url(version, variant)
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") != target.substringAfterLast('/') ||
                    asset.optString("browser_download_url") != target ||
                    asset.optString("state") != "uploaded") continue
                val digest = asset.optString("digest")
                if (!digest.startsWith("sha256:")) continue
                val metadata = ApkUpdateMetadata(version, target, digest.substringAfter(':').lowercase())
                if (accepts(metadata)) return metadata
            }
        }
        return null
    }

    fun latest(context: Context): ApkUpdateMetadata? {
        val connection = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 6000
            connection.readTimeout = 6000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "Nova-Android-Community")
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            if (connection.responseCode != 200) return null
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val metadata = select(json, Build.SUPPORTED_ABIS.toList()) ?: return null
            context.getSharedPreferences("community_release", Context.MODE_PRIVATE).edit()
                .putString("version", metadata.version)
                .putString("notes", json.optString("body").take(3000)).apply()
            metadata
        } catch (_: Exception) {
            LogManager.log("Не удалось получить сведения о выпуске Nova Community.")
            null
        } finally {
            connection.disconnect()
        }
    }

    fun notes(context: Context, version: String): String {
        val prefs = context.getSharedPreferences("community_release", Context.MODE_PRIVATE)
        return if (version == prefs.getString("version", "")) prefs.getString("notes", "").orEmpty() else ""
    }
}
