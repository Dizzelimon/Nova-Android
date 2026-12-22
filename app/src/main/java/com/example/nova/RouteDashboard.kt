package com.example.nova

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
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
    private val metrics = label(15, true)
    private val chart = SpeedChart(activity)
    private val bars = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = TunnelHealthProber.SIZE
    }
    private val action = button("")
    private val modeButtons = listOf(button("Авто"), button("Только БС"), button("Бесплатный"))
    private val network = label(13, true)
    private val options = DashboardTools(activity, data) { refreshOptions() }
    private var prefs = options.current()
    private val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val inspect = tile("Диагностика", "Сеть и журнал", R.drawable.ic_nova_log) { inspectNetwork() }
    private val sharingTile = tile("Раздача на ПК", "Прокси и PAC", R.drawable.ic_nova_share) {
        activity.startActivity(Intent(activity, LocalProxyActivity::class.java))
    }
    private val updates = button("Обновления")
    private val details = label(15).apply { setTextIsSelectable(true); setLineSpacing(dp(3).toFloat(), 1f) }
    private var inspector: AlertDialog? = null
    private val card = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var inventory = ""
    private var styleKey = ""
    private var nextUpdateCheck = 0L
    private var isResumed = false
    private val task = object : Runnable {
        override fun run() {
            if (!isResumed) return
            if (root.isShown) render()
            handler.postDelayed(this, when {
                !root.isShown || prefs.economy -> 3000L
                data.getServiceState() == NovaVpnService.STATE_CONNECTING -> 650L
                else -> 1200L
            })
        }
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
    private fun tile(title: String, description: String, icon: Int, click: () -> Unit) =
        button("").apply {
            minHeight = dp(88)
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(14), dp(14), dp(10), dp(14))
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            compoundDrawableTintList = ColorStateList.valueOf(Color.rgb(119,211,195))
            text = SpannableString("$title\n$description").also {
                it.setSpan(RelativeSizeSpan(.83f), title.length+1, it.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                it.setSpan(ForegroundColorSpan(muted), title.length+1, it.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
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
        row(grid, group, 8)
    }

    private fun refreshOptions() {
        prefs = options.current()
        root.setBackgroundColor(if (prefs.black) Color.BLACK else ink)
        grid.removeAllViews()
        val tiles = mutableListOf<View>(inspect)
        if (prefs.sharing) tiles.add(sharingTile)
        if (prefs.profiles) {
            tiles.add(tile("Профили DNS", "Импорт и порядок", R.drawable.ic_nova_dns) {
                activity.startActivity(Intent(activity, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_OPEN_DNS_PROFILES, true))
            })
            tiles.add(tile("CDN и TURN", "Свои профили", R.drawable.ic_nova_key) { wizard() })
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) tiles.add(tile("Умный маршрут", "Прокси для приложений", R.drawable.ic_nova_route) { SmartSettings.show(activity) })
        tiles.add(tile("Транспорты", "Все режимы", R.drawable.ic_nova_route) { advanced() })
        tiles.add(tile("Настройки", "Вид и параметры", R.drawable.ic_nova_tune) { options.show() })
        tiles.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        tiles.chunked(2).forEach { if (it.size == 2) tilePair(it.first(), it.last()) else row(grid, it.first(), 8) }
        if (isResumed) render()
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
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label(32,true).apply { text = "Nova" }, LinearLayout.LayoutParams(0,-2,1f))
        header.addView(network.apply { setTextColor(muted); gravity = Gravity.END })
        row(page, header, 0)
        card.setPadding(dp(18),dp(18),dp(18),dp(18))
        row(page,card,16)
        row(card,status,0); row(card,route,5); row(card,probe,7)
        card.addView(bars, LinearLayout.LayoutParams(-1,dp(10)).apply { topMargin = dp(7) })
        row(card,reason,6)
        row(card,metrics,10)
        chart.contentDescription = "График входящей скорости Nova"
        card.addView(chart, LinearLayout.LayoutParams(-1,dp(40)).apply { topMargin = dp(8) })
        row(page,action,14)
        action.minHeight = dp(68)
        action.textSize = 18f
        action.setTypeface(Typeface.DEFAULT_BOLD)
        action.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_nova_power,0,0,0)
        action.compoundDrawableTintList = ColorStateList.valueOf(ink)
        action.setPadding(dp(24),dp(10),dp(42),dp(10))
        action.setOnClickListener {
            it.animate().scaleX(.98f).scaleY(.98f).setDuration(80).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
            }.start()
            connect()
        }
        val modes = LinearLayout(activity)
        val narrow = activity.resources.configuration.screenWidthDp < 360 || activity.resources.configuration.fontScale > 1.15f
        if (narrow) modes.orientation = LinearLayout.VERTICAL
        modeButtons.forEachIndexed { index, item ->
            item.textSize = 14f
            item.setPadding(dp(4),dp(6),dp(4),dp(6))
            item.minHeight = dp(48)
            item.setOnClickListener {
                val choice = RouteStore.Choice.values()[index]
                val running = sessionIsRunning()
                val changed = chooseMode(choice)
                if (changed && running) SessionReapply.applyToLiveSession(activity, data)
                else if (!running && choice == RouteStore.Choice.WHITELIST) connect()
                render()
            }
            if (narrow) row(modes,item,4) else modes.addView(item,
                LinearLayout.LayoutParams(0,-2,if (index == 2) 1.22f else 1f).apply { if (index > 0) marginStart = dp(5) })
        }
        row(page,modes,10)
        row(page, label(18,true).apply { text = "Инструменты" }, 22)
        row(page,grid,2)
        if (BuildConfig.BUILD_TYPE == "community" && AppUpdateManager.isUpdaterEnabled) {
            row(page,updates,12)
            updates.setOnClickListener { options.updates() }
        }
        row(page,label(12).apply { text = "Nova  ·  ${BuildConfig.VERSION_NAME}"; gravity = Gravity.CENTER },16)
        refreshOptions()
        render()
    }
    fun resume() {
        pause()
        isResumed = true
        nextUpdateCheck = 0
        refreshInventory()
        handler.post(task)
    }
    fun pause() { isResumed = false; handler.removeCallbacks(task) }
    private fun refreshInventory() {
        kotlin.concurrent.thread(name = "NovaProfileCount") {
            val result = runCatching {
                val cdn = data.enabledVlessProfileLinks().mapNotNull(VlessConfig::parse).count { RuCdnProfile.isMarked(it) }
                val turn = if (TurnProcess.binary(activity).canExecute() && RouteStore.turn(activity) != null) 1 else 0
                val dns = DnsProfileStore.read(activity).whitelistCandidates()
                val own = dns.count { !it.builtIn }
                val fallback = if (dns.any { it.builtIn }) " + встроенный" else ""
                "CDN $cdn    ·    TURN $turn    ·    DNS $own$fallback"
            }.getOrDefault("Не удалось прочитать список профилей")
            handler.post { inventory = result }
        }
    }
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

    private fun render() {
        val live = RouteStore.snapshot(activity)
        val state = data.getServiceState()
        val active = state == NovaVpnService.STATE_CONNECTED
        val pending = state == NovaVpnService.STATE_CONNECTING
        val selected = if (data.getExitRegionPreference() == "auto") RouteStore.choice(activity) else null
        val white = selected == RouteStore.Choice.WHITELIST
        val restricted = (active || pending) && (live.optBoolean("restricted") || pending && white)
        val failed = !active && !pending && live.optBoolean("failed")
        val frozen = (pending || active) && live.optString("probe") == "TSPU_FREEZE_DETECTED"
        val accent = when { frozen || failed -> red; restricted || white -> amber; else -> green }
        val testing = pending && live.optBoolean("profileTest")
        val recovering = pending && live.optBoolean("dnsRecovering")
        val dnsQuality = live.optString("dnsQuality")
        status.text = when {
            testing -> "Проверка профилей БС · VPN выключен"
            failed -> "Подключение не удалось"
            frozen -> "Передача остановилась"
            recovering -> "Восстанавливаем DNS-туннель"
            active && dnsQuality == "retry" -> "Проверяем стабильность связи"
            active && restricted -> "Белые списки  ·  Подключено"
            active -> "VPN подключён"
            pending && restricted -> "Белые списки  ·  Подключение"
            pending -> "Подключение"
            else -> "VPN выключен"
        }
        status.setTextColor(if (active || pending || failed) accent else muted)
        val step = live.optString("step")
        network.text = if (active || pending) live.optString("network", "Определяем сеть") else "Community"
        route.text = when {
            active -> data.getServiceTransport().ifBlank { data.getServiceBackend() }
            pending && step.isNotBlank() -> if (step == "dns") "DNS-туннель" else RouteJournal.name(step)
            pending -> "Проверяем сеть"
            failed -> "Связи нет"
            white -> "Белые списки"
            selected == RouteStore.Choice.AUTO -> "Автовыбор"
            selected == RouteStore.Choice.FREE -> "Бесплатный каскад"
            else -> "Ручной выбор"
        }
        val checking = live.optString("probe") == "READING"
        probe.text = when {
            active && dnsQuality == "retry" -> "Первая проба не прошла. Проверяем второй сервер…"
            active && dnsQuality == "flow" -> "Проба не прошла, но туннель получил данные"
            recovering && !checking -> live.optString("reason").ifBlank { "Проверяем связь…" }
            pending && !checking && !live.has("probe") -> when (live.optString("survey")) {
                "OFFLINE" -> "Ждём подключения к сети"
                "CAPTIVE_PORTAL" -> "Войди в сеть Wi-Fi через браузер"
                else -> live.optString("reason").ifBlank { "Выбираем маршрут…" }
            }
            active || pending -> DashboardMetrics.probe(live)
            failed -> live.optString("lastIssue").ifBlank { "Проверь сеть и доступные профили" }
            live.has("testSummary") -> live.optString("testSummary")
            white -> inventory
            selected == RouteStore.Choice.AUTO -> "Nova проверит сеть и выберет маршрут"
            selected == RouteStore.Choice.FREE -> "WARP, MASQUE, Opera и Tor"
            else -> "Маршрут выбран в разделе «Транспорты»"
        }
        probe.visibility = if (probe.text.isBlank()) View.GONE else View.VISIBLE
        bars.visibility = if (pending) View.VISIBLE else View.GONE
        bars.isIndeterminate = !checking
        if (checking) bars.progress = live.optInt("bytes")
        reason.text = when {
            failed && live.optBoolean("restricted") -> "Доступные маршруты закончились. Подробности в диагностике."
            recovering -> "VPN-интерфейс сохранён"
            pending -> listOf(
                live.optInt("attempt").takeIf { it > 0 }?.let { "Попытка $it" }.orEmpty(),
                live.optString("dnsProfile"),
                DashboardMetrics.remaining(live.optLong("deadline"), SystemClock.elapsedRealtime())
            ).filter { it.isNotBlank() }.joinToString("  ·  ")
            active && restricted -> live.optString("dnsProfile")
            else -> ""
        }
        reason.visibility = if (reason.text.isBlank()) View.GONE else View.VISIBLE
        val volume = live.optLong("probeBytes") + if (checking) live.optInt("bytes") else 0
        val control = if (volume > 0) "Контрольные загрузки · " + DashboardMetrics.size(volume) else ""
        if (active) {
            metrics.text = listOf(chart.sample(live, accent), control, if (restricted) live.optString("smartStatus") else "").filter { it.isNotBlank() }.joinToString("\n")
            if (!prefs.chart) chart.visibility = View.GONE
        } else {
            chart.reset()
            metrics.text = if (pending || failed || live.has("testSummary")) control else ""
        }
        metrics.visibility = if (metrics.text.isBlank()) View.GONE else View.VISIBLE
        action.text = when {
            active -> "Отключить VPN"
            pending -> "Отменить"
            failed -> "Повторить"
            else -> "Подключить VPN"
        }
        action.isEnabled = available()
        action.alpha = if (action.isEnabled) 1f else .6f
        val key = "$state/$accent/$selected"
        if (key != styleKey) {
            styleKey = key
            card.background = shape(surface, if (pending || active || failed) accent else border)
            action.background = background(accent)
            action.setTextColor(ink)
            bars.progressTintList = ColorStateList.valueOf(accent)
            bars.indeterminateTintList = ColorStateList.valueOf(accent)
            modeButtons.forEachIndexed { index, button ->
                val enabled = selected?.ordinal == index
                val color = if (index == 1) amber else green
                button.isSelected = enabled
                button.setTextColor(if (enabled) color else muted)
                button.background = background(if (!enabled) surface else if (index == 1) 0xff392912.toInt() else 0xff10372f.toInt())
            }
        }
        modeButtons.forEach { it.isEnabled = action.isEnabled && !testing && !recovering }
        if (inspector?.isShowing == true) details.text = diagnosticText(live)
        if (updates.parent != null && nextUpdateCheck <= SystemClock.elapsedRealtime()) {
            val version = data.getLastUpdateVersion()
            val ready = data.getDownloadedApkVersion()
            val newer = AppUpdateManager.getAvailableUpdateVersion(activity)
            updates.text = when {
                ready.isNotEmpty() && ready == version && ready != BuildConfig.VERSION_NAME -> "Обновление · $ready"
                newer.isNotBlank() -> "Доступна версия $newer"
                else -> "Проверить обновления"
            }
            nextUpdateCheck = SystemClock.elapsedRealtime() + 10_000
        }
    }

    private fun inspectNetwork() {
        refreshInventory()
        val scroll = ScrollView(activity)
        (details.parent as? ViewGroup)?.removeView(details)
        details.setPadding(dp(22),dp(8),dp(22),dp(12))
        scroll.addView(details)
        details.text = diagnosticText(RouteStore.snapshot(activity))
        inspector = AlertDialog.Builder(activity).setTitle("Диагностика сети")
            .setView(scroll).setPositiveButton("Готово", null)
            .setNegativeButton("Тест БС") { _, _ ->
                if (sessionIsRunning()) {
                    Toast.makeText(activity, "Сначала отключи VPN", Toast.LENGTH_LONG).show()
                } else {
                    AlertDialog.Builder(activity).setTitle("Проверить профили БС?")
                        .setMessage("Nova проверит CDN, TURN и DNS по очереди. VPN останется выключенным. " +
                            "Каждый профиль скачивает до двух порций по 36 КБ плюс служебный трафик. " +
                            "Для DNS может понадобиться несколько минут. Результаты останутся в журнале.")
                        .setPositiveButton("Проверить") { _, _ -> activity.startProfileDiagnostics() }
                        .setNegativeButton("Отмена", null).show()
                }
            }
            .setNeutralButton("Поделиться") { _, _ ->
                val report = diagnosticText(RouteStore.snapshot(activity), true)
                kotlin.concurrent.thread(name = "NovaExportTrace") {
                    val uri = runCatching {
                        val folder = java.io.File(activity.cacheDir, "logs").apply { mkdirs() }
                        folder.listFiles()?.filter { it.name.startsWith("Nova-route-") }?.forEach { it.delete() }
                        val export = java.io.File(folder, "Nova-route-" + System.currentTimeMillis() + ".log")
                        export.writeText(report)
                        androidx.core.content.FileProvider.getUriForFile(activity, activity.packageName + ".provider", export)
                    }.getOrNull()
                    handler.post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        if (uri != null) {
                            send.putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            send.clipData = android.content.ClipData.newRawUri("Nova", uri)
                        } else send.putExtra(Intent.EXTRA_TEXT, report)
                        runCatching { activity.startActivity(Intent.createChooser(send, "Отчёт о подключениях")) }
                            .onFailure { Toast.makeText(activity,"Нет приложения для отправки",Toast.LENGTH_SHORT).show() }
                    }
                }
            }.setOnDismissListener { inspector = null }.show()
    }

    private fun diagnosticText(live: JSONObject, exporting: Boolean = false) = buildString {
        append("Nova ${BuildConfig.VERSION_NAME}\n")
        if (!exporting) {
            val carrier = runCatching {
                activity.getSystemService(android.telephony.TelephonyManager::class.java)?.networkOperatorName
            }.getOrNull()
            if (!carrier.isNullOrBlank()) append("Оператор SIM · $carrier\n")
        }
        if (live.has("surveyAt")) {
            val time = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.ROOT)
            append("Замер · ").append(time.format(java.util.Date(live.optLong("surveyAt")))).append("\n")
        }
        append(inspection(live))
        DashboardMetrics.probe(live).takeIf { it.isNotBlank() }?.let { append("\n\n").append(it) }
        append("\n\nПрофили БС\n").append(inventory)
        if (live.has("testSummary") && !exporting) append("\n").append(live.optString("testSummary"))
        if (live.has("appRx")) append("\nТуннель · ↓ ").append(DashboardMetrics.size(live.optLong("appRx")))
            .append(" ↑ ").append(DashboardMetrics.size(live.optLong("appTx")))
        if (live.has("probeBytes")) append("\nКонтрольные загрузки · ").append(DashboardMetrics.size(live.optLong("probeBytes")))
        if (live.has("smartStatus")) append("\nУмный маршрут · ").append(live.optString("smartStatus"))
        append("\n\nЖурнал Nova · до 160 событий за 7 дней\n").append(RouteTrace.report(activity, short = !exporting))
        append("\n\nПоследние подключения\n").append(RouteJournal.summary(RouteStore.history(activity)))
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
                dialog.dismiss(); refreshInventory(); Toast.makeText(activity,"Профиль сохранён",Toast.LENGTH_SHORT).show()
            } else error.text = if (kind != 2 && result.exceptionOrNull() is IllegalArgumentException) result.exceptionOrNull()?.message else "Проверьте адрес и параметры профиля."
        } }
        dialog.show()
    }
}
