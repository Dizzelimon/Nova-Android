package com.example.nova

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject

/** A portable set of preferences. No server details, identifiers or profile credentials. */
internal data class HomeOptions(
    val black: Boolean, val economy: Boolean, val chart: Boolean, val profiles: Boolean,
    val sharing: Boolean, val reconnect: Boolean, val updates: Boolean,
    val details: Boolean, val compact: Boolean,
) {
    fun json() = JSONObject().put("format", "nova-community-settings-1")
        .put("black", black).put("economy", economy).put("chart", chart)
        .put("profiles", profiles).put("sharing", sharing).put("reconnect", reconnect)
        .put("updates", updates).put("details", details).put("compact", compact)

    companion object {
        fun parse(json: JSONObject): HomeOptions {
            require(json.optString("format") == "nova-community-settings-1")
            fun flag(name: String) = json.get(name) as Boolean
            return HomeOptions(flag("black"), flag("economy"), flag("chart"), flag("profiles"),
                flag("sharing"), flag("reconnect"), flag("updates"), flag("details"), flag("compact"))
        }
    }
}

internal class DashboardTools(
    private val activity: MainActivity, private val data: ClientData,
    private val changed: () -> Unit,
) {
    private val prefs = activity.getSharedPreferences("nova_dashboard", Context.MODE_PRIVATE)
    fun current() = HomeOptions(
        prefs.getBoolean("black", false), prefs.getBoolean("economy", false),
        prefs.getBoolean("chart", true), prefs.getBoolean("profiles", true),
        prefs.getBoolean("sharing", true), data.getAutoReconnect(), data.getAutoAppUpdate(),
        data.isNotificationDetailsEnabled(), data.isNotificationCollapsed()
    )
    private fun save(value: HomeOptions, restore: Boolean = false) {
        prefs.edit().putBoolean("black", value.black).putBoolean("economy", value.economy)
            .putBoolean("chart", value.chart).putBoolean("profiles", value.profiles)
            .putBoolean("sharing", value.sharing).apply()
        if (restore) {
            data.setAutoReconnect(value.reconnect)
            data.setAutoAppUpdate(value.updates)
            data.setNotificationDetailsEnabled(value.details)
            data.setNotificationCollapsed(value.compact)
            AppUpdateManager.syncSchedule(activity)
        }
        changed()
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    private fun main(block: () -> Unit) = activity.runOnUiThread {
        if (!activity.isDestroyed && !activity.isFinishing) block()
    }

    private val write = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val json = current().json().toString(2)
        kotlin.concurrent.thread(name = "NovaSettingsWrite") {
            val ok = runCatching {
                checkNotNull(activity.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(json) }
            }.isSuccess
            main { toast(if (ok) "Настройки сохранены" else "Не удалось записать файл") }
        }
    }
    private val read = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || uri.scheme != "content") return@registerForActivityResult
        kotlin.concurrent.thread(name = "NovaSettingsRead") {
            val value = runCatching {
                checkNotNull(activity.contentResolver.openInputStream(uri)).bufferedReader().use { input ->
                    val text = StringBuilder()
                    while (text.length < 8192) {
                        val c = input.read()
                        if (c < 0) break
                        text.append(c.toChar())
                    }
                    require(text.length < 8192)
                    HomeOptions.parse(JSONObject(text.toString()))
                }
            }.getOrNull()
            main {
                if (value == null) toast("Нужен файл настроек Nova Community")
                else AlertDialog.Builder(activity).setTitle("Восстановить настройки?")
                    .setMessage("Будут заменены оформление главной, автоподключение после обрыва, проверка обновлений и вид уведомлений. Профили останутся прежними.")
                    .setPositiveButton("Восстановить") { _, _ -> save(value, true); toast("Готово") }
                    .setNegativeButton("Отмена", null).show()
            }
        }
    }

    private fun customize() {
        val value = current()
        val flags = booleanArrayOf(value.black, value.economy, value.chart, value.profiles, value.sharing)
        AlertDialog.Builder(activity).setTitle("Главный экран").setMultiChoiceItems(
            arrayOf("Чёрный фон AMOLED", "Экономия заряда · реже обновлять экран", "График загрузки",
                "Плитки профилей", "Плитка раздачи на ПК"), flags
        ) { _, index, checked -> flags[index] = checked }
            .setPositiveButton("Применить") { _, _ ->
                save(value.copy(black = flags[0], economy = flags[1], chart = flags[2],
                    profiles = flags[3], sharing = flags[4]))
            }.setNegativeButton("Отмена", null).show()
    }

    fun show() {
        val actions = listOf<Pair<String, () -> Unit>>(
            "Оформление и плитки" to { customize() },
            "Добавить виджет VPN" to {
                if (!NovaWidgetProvider.requestPin(activity)) toast("Удерживай свободное место на рабочем столе и выбери «Виджеты» → Nova")
            },
            "Трафик приложений в Android" to {
                val opened = listOf("android.settings.DATA_USAGE_SETTINGS", "android.settings.WIRELESS_SETTINGS")
                    .any { runCatching { activity.startActivity(Intent(it)) }.isSuccess }
                if (!opened) toast("Открой раздел расхода трафика в настройках Android")
            },
            "Сохранить настройки без профилей" to { write.launch("Nova-settings.json") },
            "Восстановить настройки" to { read.launch(arrayOf("application/json", "text/plain")) },
            "Все настройки Nova" to { activity.startActivity(Intent(activity, SettingsActivity::class.java)) }
        )
        AlertDialog.Builder(activity).setTitle("Настройки").setItems(actions.map { it.first }.toTypedArray()) { _, i ->
            runCatching { actions[i].second() }.onFailure { toast("Действие недоступно на этом устройстве") }
        }.setNegativeButton("Закрыть", null).show()
    }

    fun updates() {
        val progress = AppUpdateManager.getDownloadProgress(activity)
        val ready = progress.state == UpdateDownloadProgress.State.READY
        val loading = progress.state == UpdateDownloadProgress.State.DOWNLOADING || progress.state == UpdateDownloadProgress.State.PAUSED
        val version = if (ready || loading) progress.version else AppUpdateManager.getAvailableUpdateVersion(activity)
        val dialog = AlertDialog.Builder(activity).setTitle("Nova Community")
            .setMessage(listOf("Установлена ${BuildConfig.VERSION_NAME}", progress.statusLabel,
                if (version.isNotBlank()) "Выпуск $version" else "", CommunityReleases.notes(activity, version))
                .filter { it.isNotBlank() }.joinToString("\n\n"))
            .setNeutralButton("Все выпуски") { _, _ ->
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CommunityReleases.PAGE))) }
                    .onFailure { toast("Браузер недоступен") }
            }.setNegativeButton("Закрыть", null)
        when {
            ready -> dialog.setPositiveButton("Установить") { _, _ -> AppUpdateManager.installReadyUpdate(activity) }
            loading -> dialog.setPositiveButton("Остановить") { _, _ -> AppUpdateManager.cancelUserDownload(activity) }
            progress.isBusy -> Unit
            version.isNotBlank() -> dialog.setPositiveButton("Скачать") { _, _ ->
                if (!AppUpdateManager.startUserRequestedDownload(activity)) toast("Не удалось начать загрузку. Проверь сеть и режим VPN.")
            }
            else -> dialog.setPositiveButton("Проверить") { _, _ ->
                kotlin.concurrent.thread(name = "NovaCommunityCheck") {
                    val result = runCatching { AppUpdateManager.performManualUpdateCheck(activity.applicationContext, false) }.getOrNull()
                    main {
                        if (result?.kind == ManualUpdateCheckResult.Kind.UPDATE_AVAILABLE) updates()
                        else toast(result?.message?.ifBlank { null } ?: "Не удалось проверить обновления")
                    }
                }
            }
        }
        dialog.show()
    }
}
