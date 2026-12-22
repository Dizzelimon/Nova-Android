package com.example.nova

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject
import kotlin.concurrent.thread

internal object SmartSettings {
    fun show(activity: MainActivity) {
        fun toast(message: String) = Toast.makeText(activity,message,Toast.LENGTH_LONG).show()
        if (Build.VERSION.SDK_INT < 29) {
            toast("Выбор приложений доступен на Android 10 и новее.")
            return
        }
        thread(name = "NovaSmartSettings") {
            val result = runCatching { RouteStore.smart(activity) }
            val pm = activity.packageManager
            val list = runCatching {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
                    .filter { it.activityInfo.packageName != activity.packageName }
                    .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                    .distinctBy { it.first }.sortedBy { it.second.lowercase() }
            }.getOrDefault(emptyList())
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val saved = result.getOrNull()
                if (saved == null) toast("Не удалось прочитать профили в хранилище Android.")
                else form(activity,saved,list)
            }
        }
    }

    private fun form(a: MainActivity, saved: JSONObject, apps: List<Pair<String,String>>) {
        val pad = (20 * a.resources.displayMetrics.density).toInt()
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(pad,0,pad,pad/2) }
        fun add(v: View) = box.addView(v,LinearLayout.LayoutParams(-1,-2).apply { topMargin = pad/3 })
        fun text(s: String) = TextView(a).apply { text = s; textSize = 14f; add(this) }
        fun toggle(s: String, key: String, default: Boolean) = CheckBox(a).apply {
            text = s; isChecked = saved.optBoolean(key,default); add(this)
        }
        val enabled = toggle("Умный маршрут в режиме БС","enabled",false)
        text("Выбранные приложения смогут использовать дополнительный прокси для HTTPS через VPN. Остальные сохранят свой маршрут.")
        val selected = saved.optString("apps","com.google.android.youtube").lines().filter { it.isNotBlank() }.toMutableSet()
        val names = apps.toMap()
        val packages = (apps.map { it.first } + selected).distinct()
        val choose = Button(a).apply { isAllCaps = false; add(this) }
        val summary = text("")
        fun refresh() {
            choose.text = "Приложения · ${selected.size}"
            summary.text = selected.joinToString(", ") { names[it] ?: it }.ifBlank { "Выбери хотя бы одно приложение" }
        }
        refresh()
        choose.setOnClickListener {
            val pending = selected.toMutableSet()
            AlertDialog.Builder(a).setTitle("Приложения · до ${SmartRoutes.MAX_APPS}")
                .setMultiChoiceItems(packages.map { names[it]?.let { label -> "$label\n$it" } ?: it }.toTypedArray(),
                    BooleanArray(packages.size) { packages[it] in selected }) { dialog,index,checked ->
                    if (!checked) pending.remove(packages[index])
                    else if (pending.size < SmartRoutes.MAX_APPS) pending.add(packages[index])
                    else (dialog as AlertDialog).listView.setItemChecked(index,false)
                }.setPositiveButton("Готово") { _,_ -> selected.clear(); selected.addAll(pending); refresh() }
                .setNegativeButton("Отмена",null).show()
        }
        text("Доверенная HTTPS-подписка или список вручную. До шести публичных IPv4-адресов без логина и пароля. Оператор прокси видит адреса назначения.")
        val feed = EditText(a).apply {
            hint = "https://…/proxies.txt"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(saved.optString("feed"))
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            add(this)
        }
        val manual = EditText(a).apply {
            hint = "socks5://IP:порт\nhttp://IP:порт"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 2
            setText(saved.optString("manual"))
            isSaveEnabled = false
            add(this)
        }
        val video = toggle("Проверять фрагмент MP4","video",true)
        text("При подключении, смене сети и раз в 15 минут. До 36 КиБ полезных данных на маршрут за пробу. Прокси включается при выигрыше от 15% или сбое основной пробы. Изменения вступят в силу при следующем подключении.")
        val error = text("").apply { setTextColor(Color.rgb(242,100,95)) }
        val dialog = AlertDialog.Builder(a).setTitle("Умная маршрутизация")
            .setView(ScrollView(a).apply { addView(box) })
            .setPositiveButton("Сохранить",null).setNegativeButton("Отмена",null).create()
        dialog.setOnShowListener {
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            save.setOnClickListener {
                val url = feed.text.toString().trim()
                val raw = manual.text.toString().trim()
                val hops = runCatching { SmartRoutes.parse(raw) }.getOrNull()
                error.text = when {
                    url.isNotBlank() && runCatching { SmartRoutes.httpsUrl(url) }.isFailure -> "Нужен HTTPS-адрес подписки."
                    hops == null -> "Проверь формат, адреса и порты. По одному профилю на строку."
                    enabled.isChecked && selected.isEmpty() -> "Выбери приложения."
                    enabled.isChecked && url.isBlank() && hops.isEmpty() -> "Добавь подписку или хотя бы один профиль."
                    else -> ""
                }
                if (error.text.isNotEmpty()) return@setOnClickListener
                val data = JSONObject().put("enabled",enabled.isChecked).put("apps",selected.joinToString("\n"))
                    .put("feed",url).put("manual",raw).put("video",video.isChecked)
                save.isEnabled = false
                thread(name = "NovaSmartSave") {
                    val ok = runCatching { RouteStore.saveSmart(a,data) }.isSuccess
                    a.runOnUiThread {
                        if (dialog.isShowing) {
                            save.isEnabled = true
                            if (ok) {
                                dialog.dismiss()
                                Toast.makeText(a,"Сохранено. Применится при следующем подключении.",Toast.LENGTH_LONG).show()
                            } else error.text = "Не удалось сохранить настройки."
                        }
                    }
                }
            }
        }
        dialog.show()
    }
}
