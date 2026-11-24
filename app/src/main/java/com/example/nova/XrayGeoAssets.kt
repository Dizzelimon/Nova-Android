package com.example.nova

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest

internal object XrayGeoAssets {
    private val checksums = mapOf(
        "geoip.dat" to "cad99da313447f28e79ac16bba1141b9a295edaa11de9ae5887c14a3a6c87643",
        "geosite.dat" to "24a29f9f69a2a8706b9da77292b0a61b53e4f566d9975170cedc0673a0826de6",
    )
    private fun sha(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    @Synchronized fun install(context: Context): String {
        val dir = File(context.noBackupFilesDir, "xray/" + checksums.values.joinToString("-") { it.take(12) })
        check(dir.isDirectory || dir.mkdirs())
        for ((name, hash) in checksums) {
            val dest = AtomicFile(File(dir, name))
            if (runCatching { sha(dest.readFully()) }.getOrNull() == hash) continue
            val bytes = context.assets.open("xray-ru/$name").use { it.readBytes() }
            check(sha(bytes) == hash)
            val file = dest.startWrite()
            try {
                file.write(bytes)
                dest.finishWrite(file)
            } catch (e: Throwable) {
                dest.failWrite(file)
                throw e
            }
        }
        return dir.absolutePath
    }
}
