package com.example.nova

import android.content.Context
import android.net.Network
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Small single-writer files shared by the UI and the separate VPN process. */
internal object RouteStore {
    enum class Choice { AUTO, WHITELIST, FREE }
    private fun file(c: Context, name: String) = File(c.noBackupFilesDir, "route-$name")
    private fun write(c: Context, name: String, bytes: ByteArray) {
        val target = file(c, name)
        val tmp = File.createTempFile("route-", ".tmp", c.noBackupFilesDir)
        try { tmp.writeBytes(bytes); Os.rename(tmp.path, target.path) } finally { tmp.delete() }
    }
    fun choice(c: Context) = runCatching { Choice.valueOf(file(c, "choice").readText()) }.getOrDefault(Choice.AUTO)
    fun choose(c: Context, value: Choice) = write(c, "choice", value.name.toByteArray())
    fun snapshot(c: Context) = runCatching { JSONObject(file(c, "live").readText()) }.getOrElse { JSONObject() }
    @Synchronized fun update(c: Context, vararg fields: Pair<String, Any?>) {
        runCatching {
            val data = snapshot(c)
            fields.forEach { (k,v) -> data.put(k,v) }
            write(c, "live", data.toString().toByteArray())
        }
    }
    fun history(c: Context) = runCatching { org.json.JSONArray(file(c, "history").readText()) }
        .getOrElse { org.json.JSONArray() }

    @Synchronized fun record(c: Context, event: RouteJournal.Event) {
        runCatching {
            val live = snapshot(c)
            val bytes = if (event == RouteJournal.Event.SKIP) 0 else live.optInt("bytes")
            val next = RouteJournal.append(history(c), live.optString("step"), event, bytes, System.currentTimeMillis())
            write(c, "history", next.toString().toByteArray())
        }
    }

    @Synchronized fun clear(c: Context) { file(c, "live").delete() }

    private fun key(alias: String = "nova-turn-profile"): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun saveSmart(c: Context, data: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key("nova-smart-routes"))
        write(c, "smart", cipher.iv + cipher.doFinal(data.toString().toByteArray()))
    }

    fun smart(c: Context): JSONObject {
        val source = file(c, "smart")
        if (!source.exists()) return JSONObject()
        val bytes = source.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key("nova-smart-routes"), GCMParameterSpec(128, bytes.copyOfRange(0,12)))
        return JSONObject(String(cipher.doFinal(bytes,12,bytes.size-12), Charsets.UTF_8))
    }

    fun saveTurn(c: Context, endpoint: String, token: String) {
        val uri = java.net.URI(endpoint)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null && endpoint.length <= 2048) { "Нужен HTTPS-адрес сервера сигнализации." }
        require(token.length in 1..4096 && token.all { it.code in 33..126 }) { "Проверьте токен сервера." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val json = JSONObject().put("URL", endpoint).put("Token", token)
        write(c, "turn", cipher.iv + cipher.doFinal(json.toString().toByteArray()))
    }
    fun turn(c: Context): JSONObject? = runCatching {
        val bytes = file(c, "turn").readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0,12)))
        }
        JSONObject(String(cipher.doFinal(bytes,12,bytes.size-12), Charsets.UTF_8))
    }.getOrNull()
}

internal class TurnProcess private constructor(private val process: Process) : java.io.Closeable {
    @Volatile var port = 0
        private set
    @Volatile var up = false
        private set
    @Volatile var finished = false
        private set

    init {
        kotlin.concurrent.thread(name = "NovaTurnEvents", isDaemon = true) {
            try {
                process.inputStream.bufferedReader().useLines { lines -> lines.forEach {
                    when {
                        it.startsWith("PORT ") -> port = it.substringAfter(' ').toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: 0
                        it == "UP" -> up = true
                        it == "DOWN" -> up = false
                    }
                } }
            } catch (_: java.io.IOException) {
                // Closing the service also closes this pipe.
            } finally { up = false; finished = true }
        }
    }
    override fun close() { runCatching { process.outputStream.close() }; process.destroy() }
    companion object {
        fun binary(c: Context) = File(c.applicationInfo.nativeLibraryDir, "libnovaturn.so")
        fun start(c: Context, net: Network, profile: JSONObject): TurnProcess {
            val child = ProcessBuilder(binary(c).absolutePath).redirectErrorStream(true).start()
            try {
                child.outputStream.write((profile.put("Network", net.networkHandle).toString() + "\n").toByteArray())
                child.outputStream.flush()
                return TurnProcess(child)
            } catch (e: Exception) {
                child.destroy()
                throw e
            }
        }
    }
}
