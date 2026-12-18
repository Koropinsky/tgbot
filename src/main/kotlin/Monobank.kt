import com.github.kotlintelegrambot.Bot
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.util.concurrent.ConcurrentHashMap

// monobank personal API: https://api.monobank.ua/docs/
// Ліміт: не частіше 1 запиту на 60 секунд для одного токена, виписка — не більше 31 доби + 1 година за запит.
object MonoApi {
    private const val BASE = "https://api.monobank.ua"
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    private fun request(token: String, path: String) =
        HttpRequest.newBuilder(URI.create(BASE + path)).header("X-Token", token).timeout(Duration.ofSeconds(30))

    fun clientInfo(token: String): JsonObject? {
        val r = client.send(request(token, "/personal/client-info").GET().build(), HttpResponse.BodyHandlers.ofString())
        if (r.statusCode() != 200) { println("monobank client-info: HTTP ${r.statusCode()}"); return null }
        return JsonParser.parseString(r.body()).asJsonObject
    }

    fun setWebhook(token: String, url: String): Boolean {
        val body = JsonObject().apply { addProperty("webHookUrl", url) }.toString()
        val r = client.send(
            request(token, "/personal/webhook").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString()
        )
        if (r.statusCode() != 200) println("monobank set webhook: HTTP ${r.statusCode()}")
        return r.statusCode() == 200
    }

    fun statement(token: String, account: String, fromSec: Long, toSec: Long): JsonArray? {
        val r = client.send(request(token, "/personal/statement/$account/$fromSec/$toSec").GET().build(), HttpResponse.BodyHandlers.ofString())
        if (r.statusCode() != 200) { println("monobank statement: HTTP ${r.statusCode()}"); return null }
        return JsonParser.parseString(r.body()).asJsonArray
    }
}

/** Гривневі рахунки кожного учасника (з client-info). Порожньо — ще не завантажено. */
private val monoAccounts = ConcurrentHashMap<Int, Set<String>>()

private fun JsonObject.field(name: String): JsonElement? = get(name)?.takeIf { !it.isJsonNull }

/** Записує операцію; повертає true, якщо це нова витрата. */
fun ingestMonoItem(bot: Bot, member: Int, account: String, item: JsonObject, interactive: Boolean): Boolean {
    val amount = item.field("amount")?.asLong ?: return false
    if (amount >= 0) return false // надходження й повернення не рахуємо
    val id = item.field("id")?.asString ?: return false
    val time = Instant.ofEpochSecond(item.field("time")?.asLong ?: return false)
    val description = item.field("description")?.asString.orEmpty()
    val mcc = item.field("mcc")?.asInt
    val transfer = mcc != null && mcc in Categories.transferMcc
    val counterparty = if (transfer) {
        Recipients.monoKey(description, item.field("counterIban")?.asString, item.field("counterName")?.asString)
    } else null
    val newId = insertExpense("mono", id, member, account, time, -amount, description, mcc, transfer, counterparty) ?: return false
    processNewExpense(bot, newId, interactive)
    return true
}

/** Один токен — один запит на хвилину: фонове оновлення і /backfill не мають іти одночасно. */
private val monoLocks = ConcurrentHashMap<Int, Mutex>()
private fun monoLock(member: Int) = monoLocks.getOrPut(member) { Mutex() }

private fun knownAccounts(member: Int): Set<String> = monoAccounts[member]
    ?: kvGet("mono_accounts_$member")?.split(',')?.filter { it.isNotBlank() }?.toSet().orEmpty()

/**
 * Довантажує операції за весь місяць (особисті гривневі картки, без ФОП і банок) без питань у чат.
 * Дублікати за id операції пропускаються, тож команду можна повторювати.
 */
suspend fun backfillMonth(bot: Bot, ym: YearMonth): String {
    val (start, end) = monthRange(ym)
    val now = Instant.now()
    if (!start.isBefore(now)) return "Цей місяць ще не настав."
    if (now.epochSecond - start.epochSecond > 365L * 24 * 3600) return "monobank віддає виписку лише за останній рік."
    val from = start.epochSecond
    val to = minOf(end, now).epochSecond
    val lines = mutableListOf<String>()
    for (member in SpendingConfig.members) {
        val token = SpendingConfig.monoToken(member) ?: continue
        val accounts = knownAccounts(member)
        val name = esc(SpendingConfig.memberName(member))
        if (accounts.isEmpty()) { lines.add("$name: рахунки monobank ще не завантажені — спробуй за кілька хвилин."); continue }
        var added = 0
        var failed = 0
        monoLock(member).withLock {
            for (account in accounts) {
                var upTo = to
                while (true) {
                    delay(MONO_PAUSE_MS)
                    val items = try { MonoApi.statement(token, account, from, upTo) } catch (e: Exception) { null }
                    if (items == null) { failed++; break }
                    items.forEach { if (ingestMonoItem(bot, member, account, it.asJsonObject, interactive = false)) added++ }
                    // Не більше 500 операцій за запит: якщо їх рівно 500, добираємо раніші
                    if (items.size() < 500) break
                    upTo = items.minOf { it.asJsonObject.field("time")?.asLong ?: upTo } - 1
                    if (upTo <= from) break
                }
            }
        }
        lines.add("$name: нових витрат $added" + if (failed > 0) ", не вдалося отримати $failed з ${accounts.size} карток (повтори пізніше)" else "")
    }
    if (lines.isEmpty()) return "Немає жодного токена monobank."
    checkBudgetAlerts(bot)
    return lines.joinToString("\n")
}

/** Вебхук: /mono/<MONO_WEBHOOK_SECRET>/<1|2>. GET — перевірка від monobank, POST — нова операція. */
fun monoWebhookHandler(bot: Bot) = HttpHandler { ex ->
    try {
        val parts = ex.requestURI.path.trim('/').split('/')
        val secret = SpendingConfig.webhookSecret
        val member = parts.getOrNull(2)?.toIntOrNull()
        val valid = secret != null && parts.size == 3 && member in SpendingConfig.members &&
            MessageDigest.isEqual(parts[1].toByteArray(), secret.toByteArray())
        if (!valid) {
            ex.reply(404, "not found")
        } else if (ex.requestMethod.equals("POST", ignoreCase = true)) {
            val body = ex.requestBody.readNBytes(256 * 1024).decodeToString()
            ex.reply(200) // monobank чекає відповідь до 5 секунд, тому обробляємо вже після неї
            spendingScope.launch { handleMonoEvent(bot, member!!, body) }
        } else {
            ex.reply(200)
        }
    } catch (e: Exception) {
        println("Webhook error: ${e.message}")
        try { ex.reply(500, "error") } catch (_: Exception) {}
    }
}

private fun HttpExchange.reply(code: Int, text: String = "ok") {
    val bytes = text.toByteArray()
    sendResponseHeaders(code, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun handleMonoEvent(bot: Bot, member: Int, body: String) {
    try {
        val json = JsonParser.parseString(body).asJsonObject
        if (json.field("type")?.asString != "StatementItem") return
        val data = json.getAsJsonObject("data") ?: return
        val account = data.field("account")?.asString ?: return
        val known = monoAccounts[member]
            ?: kvGet("mono_accounts_$member")?.split(',')?.filter { it.isNotBlank() }?.toSet()
        // Рахунки ще невідомі — пропускаємо, щоб не зарахувати ФОП; виписка добере пізніше
        if (known.isNullOrEmpty() || account !in known) return
        val item = data.getAsJsonObject("statementItem") ?: return
        ingestMonoItem(bot, member, account, item, interactive = true)
    } catch (e: Exception) {
        println("Mono event error: ${e.message}")
    }
}

fun startMonobank(bot: Bot) {
    for (member in SpendingConfig.members) {
        val token = SpendingConfig.monoToken(member) ?: continue
        spendingScope.launch { runMonoMember(bot, member, token) }
    }
}

private const val MONO_PAUSE_MS = 61_000L
private const val POLL_EVERY_MS = 3 * 60 * 60 * 1000L

/** Підтягує рахунки, ставить вебхук і раз на 3 години добирає виписку — на випадок, якщо сервіс спав. */
private suspend fun runMonoMember(bot: Bot, member: Int, token: String) {
    while (true) {
        try { monoLock(member).withLock {
            if (monoAccounts[member].isNullOrEmpty()) {
                val info = MonoApi.clientInfo(token)
                if (info != null) {
                    val all = info.getAsJsonArray("accounts")?.map { it.asJsonObject }.orEmpty()
                    // ФОП-рахунки (податки, бізнес) не рахуємо; лише особисті гривневі картки
                    val isFop = { a: JsonObject -> a.field("type")?.asString.equals("fop", ignoreCase = true) }
                    val accounts = all
                        .filter { !isFop(it) && it.field("currencyCode")?.asInt == 980 }
                        .mapNotNull { it.field("id")?.asString }
                        .toSet()
                    val fopAccounts = all.filter(isFop).mapNotNull { it.field("id")?.asString }
                    monoAccounts[member] = accounts
                    kvSet("mono_accounts_$member", accounts.joinToString(","))
                    // IBAN усіх власних рахунків (і ФОП): перекази на них — не витрата
                    kvSet("own_ibans_$member", all.mapNotNull { it.field("iban")?.asString }.joinToString(","))
                    val hidden = ignoreMonoAccounts(fopAccounts)
                    println("monobank: member $member, personal UAH accounts: ${accounts.size}, FOP accounts skipped: ${fopAccounts.size}, old FOP operations hidden: $hidden")
                    val hookUrl = SpendingConfig.webhookUrl(member)
                    if (hookUrl != null && info.field("webHookUrl")?.asString != hookUrl) {
                        delay(MONO_PAUSE_MS)
                        if (MonoApi.setWebhook(token, hookUrl)) println("monobank: webhook set for member $member")
                    }
                }
            }
            val accounts = monoAccounts[member].orEmpty()
            if (accounts.isNotEmpty()) pollStatements(bot, member, token, accounts)
        } } catch (e: Exception) {
            println("monobank member $member error: ${e.message}")
        }
        delay(POLL_EVERY_MS)
    }
}

private suspend fun pollStatements(bot: Bot, member: Int, token: String, accounts: Set<String>) {
    val key = "mono_last_poll_$member"
    val now = Instant.now().epochSecond
    val last = kvGet(key)?.toLongOrNull()
    val firstRun = last == null
    // Перший запуск — з початку місяця, без питань у чат (розібрати можна кнопкою «Розібрати»)
    val from = if (last == null) monthRange(YearMonth.now(KYIV)).first.epochSecond
    else maxOf(last - 3600, now - 31L * 24 * 3600)
    var ok = true
    for (account in accounts) {
        delay(MONO_PAUSE_MS)
        val items = try { MonoApi.statement(token, account, from, now) } catch (e: Exception) { println("monobank statement error: ${e.message}"); null }
        if (items == null) { ok = false; continue }
        items.forEach { ingestMonoItem(bot, member, account, it.asJsonObject, interactive = !firstRun) }
    }
    if (ok) kvSet(key, now.toString())
}
