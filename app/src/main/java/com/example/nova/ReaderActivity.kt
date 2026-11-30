package com.example.nova

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import okhttp3.Call
import okhttp3.HttpUrl
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ReaderActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong()
    private val request = AtomicReference<Call?>()
    private val history = ArrayDeque<ReaderPage>()
    private lateinit var content: LinearLayout
    private lateinit var address: EditText
    private lateinit var proxy: RadioButton
    private lateinit var result: TextView
    private lateinit var cancel: Button
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            isFocusableInTouchMode = true
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left,b.top,b.right,b.bottom)
            ins
        }
        panel.addView(label("Без VPN", 25))
        val status = label("", 17)
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        panel.addView(status)
        val toggle = button("Запустить DNS-прокси") {
            if (StandaloneProxyService.status.value?.running == true) StandaloneProxyService.stop(this)
            else StandaloneProxyService.start(this)
        }
        panel.addView(toggle)
        val hint = label("", 15)
        hint.setTextIsSelectable(true)
        panel.addView(hint)
        val telegram = button("Настроить Telegram") {
            val port = StandaloneProxyService.status.value?.port
            if (port != null) {
                val link = Uri.parse("tg://socks").buildUpon()
                    .appendQueryParameter("server", "127.0.0.1")
                    .appendQueryParameter("port", port.toString()).build()
                try { startActivity(Intent(Intent.ACTION_VIEW, link)) }
                catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "Telegram не найден. Параметры для ручного ввода указаны выше.", Toast.LENGTH_LONG).show()
                }
            }
        }
        telegram.visibility = View.GONE
        panel.addView(telegram)
        panel.addView(label("Читать страницу или RSS", 21))
        val routes = RadioGroup(this)
        val direct = RadioButton(this).apply { id = View.generateViewId(); text = "Напрямую • сайт, зеркало или RSS" }
        proxy = RadioButton(this).apply { id = View.generateViewId(); text = "Через DNS-прокси Nova" }
        routes.addView(direct)
        routes.addView(proxy)
        routes.check(if (savedInstanceState?.getBoolean("dns") == true) proxy.id else direct.id)
        panel.addView(routes)
        address = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            this.hint = "HTTPS-адрес"
            setText(savedInstanceState?.getString("url").orEmpty())
        }
        panel.addView(address)
        panel.addView(button("Открыть") { openAddress() })
        panel.addView(button("Попробовать RSS ТАСС") {
            address.setText("https://tass.ru/rss/v2.xml")
            openAddress()
        })
        cancel = button("Отменить загрузку") { stopLoad("Загрузка отменена.") }
        cancel.visibility = View.GONE
        panel.addView(cancel)
        result = label("", 16)
        result.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        panel.addView(result)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(content)
        StandaloneProxyService.status.observe(this) { state ->
            telegram.visibility = if (state.port == null) View.GONE else View.VISIBLE
            status.text = state.message
            toggle.text = if (state.running) "Остановить DNS-прокси" else "Запустить DNS-прокси"
            hint.text = state.port?.let {
                "В приложении с поддержкой SOCKS5 укажи сервер 127.0.0.1 и порт $it. Логин и пароль оставь пустыми. Если есть настройка DNS через прокси, включи её. Прокси продолжит работать после сворачивания Nova."
            } ?: "Для чтения доступной ленты сразу выбери «Напрямую». Для других приложений с настройкой SOCKS5 запусти DNS-прокси."
            if (busy && proxy.isChecked && state.port == null) stopLoad("Прокси остановлен.")
        }
        routes.setOnCheckedChangeListener { _, _ -> stopLoad("Нажми «Открыть», чтобы загрузить через выбранный маршрут.") }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) stopLoad("Загрузка отменена.")
                else if (history.size > 1) {
                    history.removeLast()
                    show(history.last())
                } else finish()
            }
        })
    }

    private fun label(value: String, size: Int) = TextView(this).apply { text = value; textSize = size.toFloat() }
    private fun button(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setOnClickListener { action() }
    }
    private fun openAddress() {
        val raw = address.text.toString().trim()
        val url = if (raw.isEmpty()) null else ReaderHttp.https(if ("://" in raw) raw else "https://$raw")
        if (url == null) address.error = "Нужен HTTPS-адрес без логина и пароля." else load(url)
    }
    private fun load(url: HttpUrl) {
        stopLoad("")
        val port = if (proxy.isChecked) StandaloneProxyService.status.value?.port ?: run {
            result.text = "Запусти DNS-прокси и дождись появления порта."
            return
        } else null
        val id = generation.get()
        busy = true
        cancel.visibility = View.VISIBLE
        result.text = if (port == null) "Загружаем напрямую…" else "Загружаем через DNS-прокси…"
        worker.execute {
            val client = ReaderHttp.client(port)
            try {
                val page = ReaderHttp.fetch(client, url) { call ->
                    request.set(call)
                    if (generation.get() != id) call.cancel()
                }
                runOnUiThread {
                    if (generation.get() == id) {
                        remember(page)
                        result.text = if (port == null) "Страница получена напрямую." else "Страница получена через DNS-прокси."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (generation.get() == id) {
                        val detail = if (e.javaClass == IOException::class.java && e.message?.firstOrNull()?.let { it in 'А'..'Я' } == true)
                            e.message else "Соединение не удалось или истекло время ожидания."
                        stopLoad((if (port == null) "Напрямую. " else "Через DNS-прокси. ") + detail)
                    }
                }
            } finally {
                request.set(null)
                client.connectionPool.evictAll()
            }
        }
    }
    private fun remember(page: ReaderPage) {
        if (history.size >= 6) history.removeFirst()
        history.addLast(page)
        show(page)
    }
    private fun show(page: ReaderPage) {
        stopLoad("")
        address.setText(page.url.toString())
        content.removeAllViews()
        content.addView(label(page.title, 22))
        content.addView(label(page.text, 17).apply { setTextIsSelectable(true) })
        for (link in page.links) {
            content.addView(button(link.title) {
                if (link.copy.isNotBlank()) {
                    val origin = link.url?.let { listOf(ReaderEntry("Открыть оригинал на ${it.host}", it)) }.orEmpty()
                    val heading = if (link.summary) "Анонс из ленты" else "Текст из ленты"
                    remember(ReaderPage(link.url ?: page.url, link.title, "$heading • ${page.url.host}\n\n${link.copy}", origin))
                } else if (link.url != null) load(link.url)
                else result.text = "Издатель передал только заголовок."
            })
        }
    }
    private fun stopLoad(message: String) {
        generation.incrementAndGet()
        request.getAndSet(null)?.cancel()
        busy = false
        cancel.visibility = View.GONE
        result.text = message
    }
    override fun onStop() {
        if (busy) stopLoad("Чтение приостановлено. Для повтора нажми «Открыть».")
        super.onStop()
    }
    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
    override fun onSaveInstanceState(state: Bundle) {
        state.putString("url", address.text.toString())
        state.putBoolean("dns", proxy.isChecked)
        super.onSaveInstanceState(state)
    }
}
