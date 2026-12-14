package com.example.nova

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Independent of DEBUG. Only closed vocabularies, counts, durations and timestamps go on disk. */
internal object RouteTrace {
    const val LIMIT = 160
    const val MAX_AGE = 7L * 24 * 60 * 60 * 1000
    enum class Stage(val label: String) {
        RETRY("Повторная проба через второе зеркало"), FLOW("Входящие данные продолжают поступать"),
        REPAIR("Восстановление DNS без отключения VPN"), RESTORED("DNS восстановлен"),
        PAUSE("Ожидание сети"), REBUILD("Перезапуск службы VPN"), ENGINE_EXIT("Остановка DNS-движка"),
        START("Запуск"), REPEAT("Повторная проверка сети"), SURVEY("Проверка сети"),
        CONFLICT("Активен другой VPN"), UNKNOWN_VPN("Обнаружен VPN, владелец неизвестен"),
        PLAN("Выбран режим"), STEP("Начало попытки"), SKIP("Пропуск"), PROFILE("Профиль"),
        ENGINE("Запуск транспорта"), LISTENER("Локальный порт готов"), SECOND("Второй контрольный сервер"),
        PROBE("Контрольная загрузка"), TUN("Запуск VPN-интерфейса"), UP("VPN подключён"),
        FAILED("Сбой"), EXHAUSTED("Маршруты исчерпаны"), STOP("Остановка"),
        TEST("Тест профилей"), RESULT("Результат профиля"), FINISHED("Тест завершён"),
        TRAFFIC("Трафик приложений"), SWITCH("Смена сети"), MEDIA("Медиасессия потеряна"),
        EXIT("Остановка tun2proxy"), RESTART("Старт службы VPN"), INTERRUPTED("Нет записи о завершении предыдущего сеанса")
    }
    enum class Code(val label: String) {
        NONE(""), MANUAL("ручной режим"), AUTO("авто"), FREE("бесплатный каскад"), WHITELIST("БС"),
        NORMAL("обычная сеть"), OFFLINE("нет сети"), CAPTIVE_PORTAL("нужен вход в сеть"),
        INCONCLUSIVE("нет однозначного результата"), NO_PROFILE("нет включённого профиля"),
        CONFIG("ошибка конфигурации"), DUPLICATE("адрес уже проверен"), NO_ENGINE("движок недоступен"),
        NO_RESOLVERS("нет резолверов"), ENGINE_FAILED("движок не запустился"),
        DNS_MTU("нет пригодного DNS-канала"), DNS_READY_TIMEOUT("нет локального порта за 90 с"),
        DNS_EXIT("движок завершился до открытия порта"), BUILTIN("встроенный"), OWN("свой"),
        TUN_FAILED("не удалось запустить VPN-интерфейс"), HEALTHY("контрольная сумма верна"),
        TIMEOUT("тайм-аут"), SLOW("низкая скорость"), BAD_RESPONSE("неверный ответ"),
        NETWORK_ERROR("ошибка соединения"), TSPU_FREEZE_DETECTED("передача остановилась после TLS"),
        CANCELLED("отменено"), LOST("связь прервалась"), USER("по кнопке"), CHANGED("сеть изменилась"),
        WAITING("ожидание ответа"), TLS("ошибка TLS"), LOOKUP("ошибка DNS"), REFUSED("отказ в соединении"),
        FAILED("проверка не пройдена"), RESTARTING("перезапуск"), UNAVAILABLE("нет данных")
    }
    enum class Link(val label: String) {
        CELL("Мобильная сеть"), WIFI("Wi-Fi"), LAN("Ethernet"), OTHER("Другая сеть"), NONE("—");
        companion object {
            fun from(kind: String) = values().firstOrNull { it.label == kind } ?: NONE
        }
    }

    private val chips = setOf("ru-cdn","turn","dns","ru","masque","opera","proton","tor","nova","proton")
    private val outcomes = WhitelistDetector.Outcome.values().map { it.name }.toSet()
    private fun file(c: Context) = File(c.noBackupFilesDir, "route-trace-v1")
    private fun read(f: File): JSONArray = runCatching {
        if (f.length() in 1..262144L) JSONArray(f.readText()) else JSONArray()
    }.getOrElse { JSONArray() }

    internal fun bounded(rows: JSONArray, now: Long, extra: JSONObject? = null): JSONArray {
        val out = JSONArray()
        val limit = if (extra == null) LIMIT else LIMIT - 1
        for (i in (rows.length() - limit).coerceAtLeast(0) until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            if (item.optLong("at") in (now - MAX_AGE)..(now + 60_000)) out.put(item)
        }
        if (extra != null) out.put(extra)
        return out
    }

    internal fun row(at: Long, stage: Stage, code: Code, chip: String, link: Link,
                     profile: Int = 0, bytes: Long = -1, ms: Long = -1, first: Long = -1,
                     readings: List<WhitelistDetector.Reading> = emptyList(),
                     result: TunnelHealthProber.Result? = null): JSONObject =
        JSONObject().apply {
            put("at", at); put("stage", stage.name); put("code", code.name)
            put("link", link.name)
            if (chip in chips) put("chip", chip)
            if (profile > 0) put("profile", profile)
            if (bytes >= 0) put("bytes", bytes)
            if (ms >= 0) put("ms", ms)
            if (first >= 0) put("first", first)
            if (result != null) {
                put("phase", result.phase.name)
                if (result.responseCode in 100..599) put("http", result.responseCode)
            }
            if (readings.isNotEmpty()) {
                for ((key, local) in listOf("ru" to true, "external" to false)) {
                    put(key, JSONArray(readings.filter { it.target.domestic == local }.take(3).map { it.outcome.name }))
                }
            }
        }

    @Synchronized private fun change(c: Context, append: JSONObject?) {
        val target = file(c)
        RandomAccessFile(File(c.noBackupFilesDir, "route-trace-lock"), "rw").use { handle ->
            handle.channel.lock().use {
                if (append == null) {
                    target.delete()
                    File(c.noBackupFilesDir, "route-history").delete()
                } else {
                    val now = System.currentTimeMillis()
                    val rows = bounded(read(target), now, append)
                    val temp = File(c.noBackupFilesDir, "route-trace.tmp")
                    try {
                        temp.writeText(rows.toString())
                        android.system.Os.rename(temp.path, target.path)
                    } finally { temp.delete() }
                }
            }
        }
    }

    fun clear(c: Context) = runCatching { change(c, null) }.isSuccess

    fun record(c: Context, stage: Stage, code: Code = Code.NONE,
               profile: Int = 0, bytes: Long = -1, ms: Long = -1, first: Long = -1,
               survey: WhitelistDetector.Survey? = null, chip: String? = null,
               result: TunnelHealthProber.Result? = null) {
        runCatching {
            val live = RouteStore.snapshot(c)
            val item = row(System.currentTimeMillis(), stage, code, chip ?: live.optString("step"),
                Link.from(live.optString("network")), profile, bytes, ms, first, survey?.readings.orEmpty(), result)
            change(c, item)
        }
    }

    fun code(value: String): Code = Code.values().firstOrNull { it.name == value } ?: Code.FAILED

    /** Never echo input strings from the filesystem into a shared report. */
    internal fun render(rows: JSONArray, short: Boolean = false): String {
        val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.ROOT)
        val lines = mutableListOf<String>()
        var lastFailure: String? = null
        var opened = false
        val stats = mutableMapOf<Link, MutableList<Pair<Boolean, Long>>>()
        for (i in 0 until rows.length()) {
            val r = rows.optJSONObject(i) ?: continue
            val stage = Stage.values().firstOrNull { it.name == r.optString("stage") } ?: continue
            val code = code(r.optString("code"))
            val link = Link.values().firstOrNull { it.name == r.optString("link") } ?: Link.NONE
            if (stage == Stage.PROBE && code != Code.CANCELLED && link != Link.NONE) {
                stats.getOrPut(link) { mutableListOf() }.add((code == Code.HEALTHY) to r.optLong("first", -1))
            }
            if (stage == Stage.RESTART && opened) {
                lines += Stage.INTERRUPTED.label
                lastFailure = lines.last()
                opened = false
            }
            if (stage in listOf(Stage.START, Stage.TEST)) opened = true
            if (stage in listOf(Stage.FINISHED, Stage.EXHAUSTED, Stage.STOP, Stage.REBUILD)) opened = false
            lines += buildString {
                append(fmt.format(Date(r.optLong("at")))).append("  ").append(stage.label)
                r.optString("chip").takeIf { it in chips }?.let { append(" · ").append(RouteJournal.name(it)) }
                if (r.has("profile")) append(" №").append(r.optInt("profile"))
                if (code != Code.NONE) append(" · ").append(code.label)
                if (link != Link.NONE && !short) append(" · ").append(link.label)
                if (!short || code != Code.HEALTHY) {
                    TunnelHealthProber.Phase.values().firstOrNull { it.name == r.optString("phase") }?.let {
                        append(" · ").append(it.label)
                    }
                    val status = r.optInt("http")
                    if (status in 100..599) append(" · HTTP ").append(status)
                }
                if (r.has("bytes")) append(" · ").append(r.optLong("bytes")).append(" Б")
                if (r.has("first")) append(" · первый байт ").append(r.optLong("first")).append(" мс")
                if (r.has("ms")) append(" · ").append(r.optLong("ms")).append(" мс")
                for ((key, name) in listOf("ru" to "РФ", "external" to "внешние")) {
                    val group = r.optJSONArray(key) ?: continue
                    val values = (0 until minOf(group.length(), 3)).mapNotNull { n -> group.optString(n).takeIf { it in outcomes } }
                    append(" · $name ").append(values.joinToString("/"))
                }
            }
            if (stage == Stage.FAILED || stage == Stage.MEDIA || stage == Stage.STOP && code == Code.LOST ||
                stage == Stage.RESULT && code != Code.HEALTHY)
                lastFailure = lines.last()
        }
        if (lines.isEmpty()) return "Нет записей. Запусти подключение или тест профилей."
        return buildString {
            lastFailure?.let { append("Последний сбой · ").append(it).append('\n') }
            stats.forEach { (type, tests) ->
                val good = tests.filter { it.first }
                val delays = good.map { it.second }.filter { it >= 0 }
                append(type.label).append(" · проверок успешно ").append(good.size).append("/").append(tests.size)
                if (delays.isNotEmpty()) append(" · первый байт в среднем ").append(delays.average().toLong()).append(" мс")
                append('\n')
            }
            append(if (short) lines.takeLast(12).asReversed().joinToString("\n") else lines.joinToString("\n"))
        }
    }

    fun report(c: Context, short: Boolean = false): String =
        render(bounded(read(file(c)), System.currentTimeMillis()), short)
}
