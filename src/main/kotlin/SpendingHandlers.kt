import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.dispatcher.Dispatcher
import com.github.kotlintelegrambot.dispatcher.callbackQuery
import com.github.kotlintelegrambot.dispatcher.command
import com.github.kotlintelegrambot.dispatcher.document
import com.github.kotlintelegrambot.dispatcher.text
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.ParseMode
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

const val SPENDING_BUTTON = "💰 Витрати"
private const val MAX_UPLOAD_BYTES = 20 * 1024 * 1024 // ліміт Bot API на завантаження файлів

private fun editHtml(bot: Bot, chatId: Long, messageId: Long, text: String, markup: InlineKeyboardMarkup?) {
    try {
        bot.editMessageText(
            chatId = ChatId.fromId(chatId), messageId = messageId, text = text,
            parseMode = ParseMode.HTML, disableWebPagePreview = true, replyMarkup = markup,
        )
    } catch (e: Exception) {
        println("Edit error: ${e.message}")
    }
}

private fun sendMonthSummary(bot: Bot, chatId: Long) {
    val ym = YearMonth.now(KYIV)
    sendHtml(bot, chatId, renderMonthSummary(monthSummary(ym)), summaryKeyboard(ym))
}

private fun sendNextPending(bot: Bot, chatId: Long) {
    val next = pendingExpenses(1).firstOrNull()
    if (next == null) {
        sendHtml(bot, chatId, "✅ Усі витрати розібрані.")
        return
    }
    val left = pendingCount()
    sendHtml(bot, chatId, "❓ <b>Куди віднести?</b> (лишилось $left)\n${expenseLine(next)}${detailsLine(next)}", categoryPicker(next.id))
    markAsked(next.id)
}

fun Dispatcher.setupSpendingHandlers() {
    text {
        if (text.trim() != SPENDING_BUTTON) return@text
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) {
            bot.sendMessage(ChatId.fromId(chatId), "Цей розділ доступний лише учасникам.")
            return@text
        }
        spendingScope.launch { sendMonthSummary(bot, chatId) }
    }

    command("spend") {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@command
        val amount = args.firstOrNull()?.replace(',', '.')?.toBigDecimalOrNull()
        if (amount == null || amount <= BigDecimal.ZERO) {
            sendHtml(bot, chatId, "Як записати витрату вручну: <code>/spend 250 кава</code>")
            return@command
        }
        val description = args.drop(1).joinToString(" ")
        val owner = SpendingConfig.memberOf(message.from?.id ?: chatId) ?: 1
        val kop = amount.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong()
        spendingScope.launch {
            val id = insertExpense("manual", null, owner, null, Instant.now(), kop, description, null) ?: return@launch
            val e = getExpense(id) ?: return@launch
            val result = categorize(description, null)
            if (result != null) {
                setExpenseCategory(id, result.first, result.second)
                val label = Categories.get(result.first)?.label ?: result.first
                val change = InlineKeyboardMarkup.create(listOf(listOf(InlineKeyboardButton.CallbackData("✏️ Змінити категорію", "spe:$id"))))
                sendHtml(bot, chatId, "✅ Записав: ${expenseLine(e)}\n→ <b>$label</b>", change)
            } else {
                sendHtml(bot, chatId, "❓ <b>Куди віднести?</b>\n${expenseLine(e)}", categoryPicker(id))
                markAsked(id)
            }
            checkBudgetAlerts(bot)
        }
    }

    command("plan") {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@command
        if (args.size >= 2) {
            val cat = Categories.get(args[0].lowercase())
            val amount = args[1].toIntOrNull()
            if (cat == null || cat.kind != CatKind.FIXED || amount == null || amount < 0) {
                sendHtml(bot, chatId, "Формат: <code>/plan water 660</code> (коди — у списку нижче)")
            } else {
                setPlan(cat.code, amount)
                sendHtml(bot, chatId, "✅ ${cat.label}: план ${uah(amount * 100L)} на місяць")
            }
        }
        sendHtml(bot, chatId, renderPlan())
    }

    command("budget") {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@command
        val target = args.getOrNull(0)?.toLongOrNull()
        val ceiling = args.getOrNull(1)?.toLongOrNull()
        if (target == null || ceiling == null || target <= 0 || ceiling < target) {
            sendHtml(bot, chatId, "Формат: <code>/budget 40000 50000</code> — ціль і стеля на місяць, грн")
            return@command
        }
        kvSet("budget_target", target.toString())
        kvSet("budget_ceiling", ceiling.toString())
        sendHtml(bot, chatId, "✅ Ціль ${uah(target * 100)}, стеля ${uah(ceiling * 100)}")
    }

    command("rules") {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@command
        val (text, markup) = renderRules()
        sendHtml(bot, chatId, text, markup)
    }

    command("backfill") {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@command
        val ym = args.firstOrNull()?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
        if (ym == null) {
            sendHtml(bot, chatId, "Формат: <code>/backfill 2026-11</code> — довантажити операції monobank за місяць")
            return@command
        }
        sendHtml(bot, chatId, "⏳ Тягну ${monthTitle(ym).lowercase()} з monobank — по хвилині на кожну картку (ліміт банку)…")
        spendingScope.launch {
            val report = try { backfillMonth(bot, ym) } catch (e: Exception) { "❌ Помилка: ${esc(e.message ?: "невідома")}" }
            val pending = pendingCount()
            val tail = if (pending > 0) "\n❓ Без категорії: $pending — «💰 Витрати» → «Розібрати»." else ""
            sendHtml(bot, chatId, "✅ <b>${monthTitle(ym)}</b>\n$report$tail")
        }
    }

    command("reimport") {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@command
        spendingScope.launch {
            val uploads = uploadsToRetry()
            if (uploads.isEmpty()) {
                sendHtml(bot, chatId, "Необроблених виписок немає.")
                return@launch
            }
            for (u in uploads) {
                val result = importStatement(bot, u.owner, u.fileName, u.content)
                setUploadStatus(u.id, result.status, null)
                sendHtml(bot, chatId, result.message)
            }
            if (pendingCount() > 0) sendNextPending(bot, chatId)
        }
    }

    document {
        val chatId = message.chat.id
        if (!SpendingConfig.isAllowed(chatId)) return@document
        val doc = media
        val fileName = doc.fileName ?: "statement"
        if ((doc.fileSize ?: 0) > MAX_UPLOAD_BYTES) {
            sendHtml(bot, chatId, "❌ Файл більший за 20 МБ — Telegram не дає ботам такі завантажувати.")
            return@document
        }
        val owner = SpendingConfig.memberOf(message.from?.id ?: chatId) ?: 1
        sendHtml(bot, chatId, "⏳ Отримав «${esc(fileName)}», обробляю…")
        spendingScope.launch {
            val bytes = try { bot.downloadFileBytes(doc.fileId) } catch (e: Exception) { null }
            if (bytes == null) {
                sendHtml(bot, chatId, "❌ Не вдалося завантажити файл з Telegram. Спробуй ще раз.")
                return@launch
            }
            val uploadId = saveUpload(owner, fileName, bytes)
            val result = importStatement(bot, owner, fileName, bytes)
            setUploadStatus(uploadId, result.status, null)
            sendHtml(bot, chatId, result.message)
            if (result.status == "parsed" && pendingCount() > 0) sendNextPending(bot, chatId)
        }
    }

    callbackQuery {
        val data = callbackQuery.data
        if (!data.startsWith("sp")) return@callbackQuery
        val chatId = callbackQuery.message?.chat?.id ?: return@callbackQuery
        val messageId = callbackQuery.message?.messageId
        if (!SpendingConfig.isAllowed(chatId)) {
            bot.answerCallbackQuery(callbackQuery.id, "Недоступно")
            return@callbackQuery
        }
        bot.answerCallbackQuery(callbackQuery.id)
        spendingScope.launch {
            when {
                data.startsWith("spm:") -> {
                    val ym = runCatching { YearMonth.parse(data.removePrefix("spm:")) }.getOrNull() ?: return@launch
                    val text = renderMonthSummary(monthSummary(ym))
                    if (messageId != null) editHtml(bot, chatId, messageId, text, summaryKeyboard(ym))
                    else sendHtml(bot, chatId, text, summaryKeyboard(ym))
                }
                data.startsWith("spr:") -> {
                    val ym = runCatching { YearMonth.parse(data.removePrefix("spr:")) }.getOrNull() ?: return@launch
                    val (text, markup) = renderRecent(ym)
                    if (messageId != null) editHtml(bot, chatId, messageId, text, markup)
                    else sendHtml(bot, chatId, text, markup)
                }
                data == "spn" -> sendNextPending(bot, chatId)
                data.startsWith("spe:") -> {
                    val e = data.removePrefix("spe:").toIntOrNull()?.let { getExpense(it) } ?: return@launch
                    val current = Categories.get(e.category)?.label ?: "без категорії"
                    sendHtml(bot, chatId, "✏️ <b>Змінити категорію</b>\n${expenseLine(e)}\nЗараз: $current", categoryPicker(e.id))
                }
                data.startsWith("spc:") -> {
                    val parts = data.split(':')
                    val id = parts.getOrNull(1)?.toIntOrNull() ?: return@launch
                    val code = parts.getOrNull(2) ?: return@launch
                    val text = applyUserCategory(id, code) ?: return@launch
                    val left = pendingCount()
                    val markup = if (left > 0) {
                        InlineKeyboardMarkup.create(listOf(listOf(InlineKeyboardButton.CallbackData("➡️ Наступна без категорії ($left)", "spn"))))
                    } else null
                    if (messageId != null) editHtml(bot, chatId, messageId, text, markup)
                    else sendHtml(bot, chatId, text, markup)
                    checkBudgetAlerts(bot)
                }
                data.startsWith("spd:") -> {
                    val id = data.removePrefix("spd:").toIntOrNull() ?: return@launch
                    deleteRule(id)
                    val (text, markup) = renderRules()
                    if (messageId != null) editHtml(bot, chatId, messageId, text, markup)
                }
            }
        }
    }
}

// === ЗАПУСК ФОНОВИХ ЗАДАЧ ===

fun startSpending(bot: Bot) {
    println(
        "Spending: allowed chats=${SpendingConfig.allowedChatIds.size}, " +
            "mono tokens=${SpendingConfig.members.count { SpendingConfig.monoToken(it) != null }}, " +
            "webhook=${if (SpendingConfig.webhookUrl(1) != null) "on" else "off"}"
    )
    if (SpendingConfig.allowedChatIds.isEmpty()) {
        println("Spending: ALLOWED_CHAT_IDS is empty, spending features are disabled.")
        return
    }
    spendingScope.launch {
        try { applyPlansV2() } catch (e: Exception) { println("Plans v2 error: ${e.message}") }
        try { applyCeiling50k() } catch (e: Exception) { println("Ceiling 50k error: ${e.message}") }
        try { println("Spending: WayForPay → water: ${applyWayForPayHint()}") } catch (e: Exception) { println("WayForPay hint error: ${e.message}") }
        try { println("Spending: PUMB operations moved to person 2: ${reassignPumbOwner()}") } catch (e: Exception) { println("PUMB owner fix error: ${e.message}") }
        try { println("Spending: old transfers tagged: ${tagOldTransfers()}") } catch (e: Exception) { println("Transfer tagging error: ${e.message}") }
        try { println("Spending: recategorized by hints: ${recheckWithHints()}") } catch (e: Exception) { println("Hint recheck error: ${e.message}") }
    }
    startMonobank(bot)
    spendingScope.launch {
        while (true) {
            try { maybeRollPlans(bot) } catch (e: Exception) { println("Plan roll error: ${e.message}") }
            try { maybeSendWeekly(bot) } catch (e: Exception) { println("Weekly reminder error: ${e.message}") }
            delay(10 * 60 * 1000L)
        }
    }
}

/**
 * Неділя 19:00 за Києвом. Перевіряємо кожні 10 хвилин і пам'ятаємо в базі, що вже надіслали,
 * тож якщо сервіс спав о 19:00 — нагадування прийде, щойно він прокинеться (але не пізніше ніж за 2 доби).
 */
private fun maybeSendWeekly(bot: Bot) {
    val now = ZonedDateTime.now(KYIV)
    val thisSunday = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)).withHour(19).withMinute(0).withSecond(0).withNano(0)
    val due = if (now.isBefore(thisSunday)) thisSunday.minusWeeks(1) else thisSunday
    if (Duration.between(due, now).toHours() >= 48) return
    val key = "weekly:${due.toLocalDate()}"
    if (kvGet(key) != null) return
    kvSet(key, Instant.now().toString())
    broadcastSpending(bot, weeklyText())
}
