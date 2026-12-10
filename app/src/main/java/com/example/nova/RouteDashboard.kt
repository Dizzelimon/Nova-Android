package com.example.nova

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

internal class RouteDashboard(
    private val activity: MainActivity,
    private val data: ClientData,
    private val connect: () -> Unit,
    private val available: () -> Boolean,
    private val advanced: () -> Unit,
    private val refreshSelection: () -> Unit,
) {
    private val ink = Color.rgb(11,14,20)
    private val surface = Color.rgb(18,23,34)
    private val border = Color.rgb(53,65,81)
    private val muted = Color.rgb(174,188,204)
    private val green = Color.rgb(16,185,129)
    private val amber = Color.rgb(245,158,11)
    private val red = Color.rgb(239,68,68)
    private val handler = Handler(Looper.getMainLooper())
    val root = ScrollView(activity).apply { setBackgroundColor(ink); isFillViewport = true }
    private val page = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val status = label(15)
    private val route = label(26, true)
    private val probe = label(14)
    private val reason = label(14)
    private val whiteTile = button("Белые списки")
    private val action = button("")
    private val mode = button("")
    private val inspect = button("Диагностика сети")
    private val details = label(15)
    private var expanded = false
    private var styleKey = ""
    private val task = object : Runnable {
        override fun run() { if (root.isShown) render(); handler.postDelayed(this, 1200) }
    }
    private fun dp(px: Int) = (px * activity.resources.displayMetrics.density + .5f).toInt()
    private fun shape(color: Int, outline: Int = border) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(16).toFloat(); setStroke(dp(1), outline)
    }
    private fun background(color: Int) = RippleDrawable(ColorStateList.valueOf(0x487c9cbd),
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(color, Color.WHITE))
            addState(intArrayOf(), shape(color, color))
        }, null)
    private fun label(size: Int, bold: Boolean = false) = TextView(activity).apply {
        textSize = size.toFloat()
        setTextColor(if (bold) Color.WHITE else muted)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(title: String) = androidx.appcompat.widget.AppCompatButton(activity).apply {
        text = title; isAllCaps = false; textSize = 16f; isFocusable = true
        minHeight = dp(52); setTextColor(Color.WHITE); supportBackgroundTintList = null
        background = background(surface)
    }
    private fun row(parent: LinearLayout, child: View, margin: Int = 10) {
        parent.addView(child, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(margin) })
    }
    private fun tile(title: String, description: String, click: () -> Unit) =
        button("$title\n$description").apply {
            minHeight = dp(76)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { click() }
        }

    private fun tilePair(first: View, second: View) {
        val group = LinearLayout(activity)
        if (activity.resources.configuration.screenWidthDp < 360 ||
            activity.resources.configuration.fontScale > 1.15f) {
            group.orientation = LinearLayout.VERTICAL
            row(group, first, 0)
            row(group, second, 8)
        } else {
            group.orientation = LinearLayout.HORIZONTAL
            group.addView(first, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(8) })
            group.addView(second, LinearLayout.LayoutParams(0, -1, 1f))
        }
        row(page, group, 8)
    }

    init {
        val frame = FrameLayout(activity)
        root.addView(frame)
        frame.addView(page, FrameLayout.LayoutParams(-1,-2,Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        root.addOnLayoutChangeListener { _,l,_,r,_,_,_,_,_ ->
            val width = (r-l).coerceAtMost(dp(680))
            if (width > 0 && page.layoutParams.width != width) page.layoutParams = (page.layoutParams as FrameLayout.LayoutParams).apply { this.width = width }
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left,bars.top,bars.right,bars.bottom); insets
        }
        page.setPadding(dp(20),dp(22),dp(20),dp(32))
        row(page,label(34,true).apply { text = "Nova" },0)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; background = shape(surface)
            setPadding(dp(20),dp(18),dp(20),dp(18))
        }
        row(page,card,18); row(card,status,0); row(card,route,6); row(card,probe,8); row(card,reason,8)
        row(page,action,14); action.minHeight = dp(64)
        action.setOnClickListener {
            it.animate().scaleX(.98f).scaleY(.98f).setDuration(80).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
            }.start()
            connect()
        }
        whiteTile.minHeight = dp(68)
        whiteTile.setOnClickListener {
            val wasRunning = sessionIsRunning()
            val changed = chooseMode(RouteStore.Choice.WHITELIST)
            if (!wasRunning) connect()
            else if (changed) SessionReapply.applyToLiveSession(activity, data)
            else connect()
            render()
        }
        row(page, whiteTile)
        row(page,mode); mode.setOnClickListener { selectMode() }
        row(page, label(17, true).apply { text = "Маршруты и инструменты" }, 20)
        tilePair(tile("Профили DNS", "Импорт и порядок") {
            activity.startActivity(Intent(activity, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_OPEN_DNS_PROFILES, true))
        }, tile("CDN и TURN", "Свои профили") { wizard() })
        tilePair(tile("Без VPN", "Читалка и SOCKS5") {
            activity.startActivity(Intent(activity, ReaderActivity::class.java))
        }, tile("Раздача на ПК", "Прокси и PAC") {
            activity.startActivity(Intent(activity, LocalProxyActivity::class.java))
        })
        tilePair(inspect.apply { setOnClickListener { expanded = !expanded; render() } },
            tile("Все транспорты", "Расширенные настройки") { advanced() })
        row(page,details); details.setTextIsSelectable(true)
        render()
    }
    fun resume() { pause(); handler.post(task) }
    fun pause() { handler.removeCallbacks(task) }
    private val choices get() = arrayOf("Авто (умный)", "Только БС", "Бесплатный каскад")
    private fun sessionIsRunning() = SessionReapply.isSessionLikelyActive(activity, data) ||
        data.getServiceState() == NovaVpnService.STATE_CONNECTING

    private fun chooseMode(choice: RouteStore.Choice): Boolean {
        val changed = data.getExitRegionPreference() != "auto" ||
            RouteStore.choice(activity) != choice || data.isImportedWarpOnlyModeEnabled()
        if (!changed) return false
        RouteStore.choose(activity, choice)
        data.setExitRegionPreference("auto")
        data.setImportedWarpOnlyModeEnabled(false)
        refreshSelection()
        return true
    }

    private fun selectMode() {
        val selected = if (data.getExitRegionPreference() == "auto") RouteStore.choice(activity).ordinal else -1
        AlertDialog.Builder(activity).setTitle("Режим подключения").setSingleChoiceItems(choices,selected) { dlg, i ->
            if (chooseMode(RouteStore.Choice.values()[i]) && sessionIsRunning()) {
                SessionReapply.applyToLiveSession(activity, data)
            }
            dlg.dismiss()
            render()
        }.setNegativeButton("Закрыть",null).show()
    }

    private fun render() {
        val live = RouteStore.snapshot(activity)
        val state = data.getServiceState()
        val active = state == NovaVpnService.STATE_CONNECTED
        val pending = state == NovaVpnService.STATE_CONNECTING
        val whiteSelected = data.getExitRegionPreference() == "auto" && RouteStore.choice(activity) == RouteStore.Choice.WHITELIST
        val restricted = (live.optBoolean("restricted") || pending && whiteSelected) && (active || pending)
        val failed = !active && !pending && live.optBoolean("failed")
        val frozen = live.optString("probe") == "TSPU_FREEZE_DETECTED" ||
            (!active && System.currentTimeMillis() - live.optLong("lastFreeze") in 0..30_000L)
        val accent = when { frozen -> red; restricted -> amber; active -> green; else -> muted }
        status.text = when { failed -> "Подключение не удалось"; frozen -> "Передача остановилась"; active && restricted -> "Белый список • подключено"
            active -> "VPN подключён"; pending && restricted -> "Белый список • подключение"; pending -> "Подключение"; else -> "VPN выключен" }
        status.setTextColor(if (failed) red else accent)
        val step = when (live.optString("step")) { "ru-cdn" -> "RU CDN (XHTTP)"; "turn" -> "WebRTC / TURN"; "dns" -> "DNS-туннель"; else -> "" }
        route.text = when { active -> data.getServiceTransport().ifBlank { data.getServiceBackend() }
            pending && step.isNotBlank() && restricted -> step
            pending -> "Выбор транспорта"
            else -> "Нет активного маршрута" }
        probe.text = if ((active || pending) && live.has("probe")) buildString {
            append("Проба • ").append(live.optInt("bytes")).append(" Б")
            if (live.has("first")) append("  /  первый байт ").append(live.optLong("first")).append(" мс")
            if (live.optString("probe") != "HEALTHY") append("  /  не пройдена")
        } else if (pending) "Проверяем передачу данных…" else ""
        probe.visibility = if (probe.text.isEmpty()) View.GONE else View.VISIBLE
        reason.text = when {
            failed && live.optBoolean("restricted") ->
                "Маршруты исчерпаны. Проверьте другой DNS-профиль или добавьте свой CDN / TURN."
            failed -> live.optString("reason")
            restricted -> listOfNotNull(
                live.optInt("attempt").takeIf { it > 0 && pending }?.let { "Попытка $it из ${live.optInt("total")}" },
                live.optString("dnsProfile").ifBlank { null },
                live.optString("reason").ifBlank { null }
            ).joinToString(" • ")
            else -> ""
        }
        reason.visibility = if (reason.text.isEmpty()) View.GONE else View.VISIBLE
        whiteTile.text = when {
            whiteSelected && pending -> "Белые списки\nОстановить подключение"
            whiteSelected && active -> "Белые списки\nОтключить VPN"
            active || pending -> "Белые списки\nПереключить маршрут"
            else -> "Белые списки\nПодключиться"
        }
        whiteTile.isEnabled = available()
        action.text = when { active -> "Отключить VPN"; pending -> "Остановить подключение"; else -> "Подключить VPN" }
        action.isEnabled = available()
        val key = "$active/$restricted/$frozen/$whiteSelected"
        if (key != styleKey) {
            styleKey = key
            action.background = background(when { frozen -> red; restricted -> amber; else -> green })
            action.setTextColor(ink)
            whiteTile.background = background(if (whiteSelected || restricted) amber else Color.rgb(70, 53, 26))
            whiteTile.setTextColor(if (whiteSelected || restricted) ink else Color.WHITE)
        }
        mode.text = if (data.getExitRegionPreference() == "auto") "Режим • " + choices[RouteStore.choice(activity).ordinal] else "Режим • ручной выбор"
        details.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) details.text = inspection(live)
    }
    private fun inspection(live: JSONObject) = buildString {
        append(live.optString("network", "Тип сети пока неизвестен")).append(" • ")
        append(when (live.optString("survey")) {
            "NORMAL" -> "внешние узлы доступны"; "WHITELIST" -> "признаки белого списка"
            "OFFLINE" -> "нет подключения"; "CAPTIVE_PORTAL" -> "требуется вход в сеть"
            "INCONCLUSIVE" -> "неоднозначный результат"; else -> "ожидаем измерения"
        })
        val hosts = live.optJSONObject("hosts") ?: JSONObject()
        val groups = listOf("Российские узлы" to listOf("gosuslugi.ru","ya.ru","vk.com"),
            "Внешние узлы" to listOf("www.cloudflare.com","api2.sec-tunnel.com","www.gstatic.com"))
        groups.forEach { (name, targets) ->
            append("\n\n").append(name)
            targets.forEach { host -> append("\n").append(host).append("  ·  ").append(when(hosts.optString(host)) {
                "TLS_OK" -> "TLS доступен"; "DROPPED" -> "обрыв"; "REFUSED" -> "отказ"; "TIMEOUT" -> "тайм-аут"
                "DNS_ERROR" -> "ошибка DNS"; "TLS_ERROR" -> "ошибка TLS"; "UNAVAILABLE" -> "недоступен"; else -> "нет замера"
            }) }
        }
        live.optString("reason").takeIf { it.isNotBlank() }?.let { append("\n\n").append(it) }
    }
    private fun wizard() {
        AlertDialog.Builder(activity).setTitle("Настройка маршрута").setItems(
            arrayOf("RU CDN • домен, UUID и путь", "RU CDN • вставить ссылку VLESS", "TURN • сервер сигнализации")
        ) { _, i -> editProfile(i) }.setNegativeButton("Закрыть", null).show()
    }
    private fun editProfile(kind: Int) {
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20),0,dp(20),0) }
        val prompts = when(kind) {
            0 -> listOf("Домен CDN", "UUID", "Путь XHTTP")
            1 -> listOf("vless://…")
            else -> listOf("HTTPS-адрес сервера сигнализации", "Токен сервера")
        }
        val saved = if (kind == 2) RouteStore.turn(activity) else null
        val fields = prompts.mapIndexed { i,hint -> EditText(activity).also {
            it.hint = hint; it.setSingleLine(true)
            it.inputType = if (kind==2 && i==1) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            if (i==0 && saved!=null) it.setText(saved.optString("URL"))
            row(form,it)
        } }
        val error = label(14).apply { setTextColor(red) }; row(form,error)
        val dialog = AlertDialog.Builder(activity).setTitle(if (kind==2) "Профиль TURN" else "Профиль RU CDN")
            .setView(ScrollView(activity).apply { addView(form) }).setPositiveButton("Сохранить",null)
            .setNegativeButton("Отмена",null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val v = fields.map { it.text.toString().trim() }
            val result = runCatching {
                if (kind==2) {
                    val token = v[1].ifBlank { saved?.takeIf { it.optString("URL")==v[0] }?.optString("Token").orEmpty() }
                    RouteStore.saveTurn(activity,v[0],token)
                } else {
                    val profile = if(kind==0) RuCdnProfile.fromFields(v[0],v[1],v[2]) else RuCdnProfile.fromLink(v[0])
                    data.addVlessProfileLinks(listOf(profile.toUri()))
                    require(data.enabledVlessProfileLinks().mapNotNull(VlessConfig::parse).any { RuCdnProfile.isMarked(it) && it.identity == profile.identity }) {
                        "Проверьте лимит и включённые профили в списке VLESS."
                    }
                }
            }
            if (result.isSuccess) {
                dialog.dismiss(); Toast.makeText(activity,"Профиль сохранён",Toast.LENGTH_SHORT).show()
            } else error.text = if (kind != 2 && result.exceptionOrNull() is IllegalArgumentException) result.exceptionOrNull()?.message else "Проверьте адрес и параметры профиля."
        } }
        dialog.show()
    }
}
