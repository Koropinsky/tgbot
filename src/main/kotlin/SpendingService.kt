import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.ParseMode
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

val spendingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
val KYIV: ZoneId = ZoneId.of("Europe/Kyiv")

private const val DEFAULT_TARGET_UAH = 40_000L
private const val DEFAULT_CEILING_UAH = 50_000L

// === ФОРМАТУВАННЯ ===

private val UA_MONTHS = listOf(
    "Січень", "Лютий", "Березень", "Квітень", "Травень", "Червень",
    "Липень", "Серпень", "Вересень", "Жовтень", "Листопад", "Грудень",
)

fun monthTitle(ym: YearMonth) = "${UA_MONTHS[ym.monthValue - 1]} ${ym.year}"

fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/** Копійки → «12 345 ₴» (округлено до гривні). */
fun uah(kop: Long): String = String.format(Locale.US, "%,d", Math.round(kop / 100.0)).replace(',', '\u00A0') + "\u00A0₴"

private fun bar(pct: Int): String {
    val filled = (pct / 10).coerceIn(0, 10)
    return "▰".repeat(filled) + "▱".repeat(10 - filled)
}

fun expenseLine(e: Expense): String {
    val time = e.occurredAt.atZone(KYIV).format(DateTimeFormatter.ofPattern("dd.MM HH:mm"))
    val desc = e.description.ifBlank { "без опису" }
    return "<b>${uah(e.amountKop)}</b> · ${esc(desc)} · $time · ${esc(SpendingConfig.memberName(e.owner))}"
}

fun sendHtml(bot: Bot, chatId: Long, text: String, markup: InlineKeyboardMarkup? = null) {
    try {
        bot.sendMessage(ChatId.fromId(chatId), text, parseMode = ParseMode.HTML, disableWebPagePreview = true, replyMarkup = markup)
    } catch (e: Exception) {
        println("Send error to $chatId: ${e.message}")
    }
}

fun broadcastSpending(bot: Bot, text: String, markup: InlineKeyboardMarkup? = null) {
    SpendingConfig.allowedChatIds.forEach { sendHtml(bot, it, text, markup) }
}

fun monthRange(ym: YearMonth): Pair<Instant, Instant> =
    ym.atDay(1).atStartOfDay(KYIV).toInstant() to ym.plusMonths(1).atDay(1).atStartOfDay(KYIV).toInstant()

fun normalizePattern(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()

// === КАТЕГОРИЗАЦІЯ: правила → MCC → ШІ → питання людині ===

fun categorize(description: String, mcc: Int?): Pair<String, String>? {
    val desc = normalizePattern(description)
    if (desc.isNotEmpty()) {
        val rule = getRules().filter { !it.pattern.startsWith("to:") && desc.contains(it.pattern) }.maxByOrNull { it.pattern.length }
        if (rule != null && Categories.get(rule.category) != null) return rule.category to "rule"
        Categories.byKeyword(desc)?.let { return it to "hint" }
    }
    if (mcc != null && mcc in Categories.transferMcc) return null
    Categories.byMcc(mcc)?.let { return it to "mcc" }
    return aiCategory(description, mcc)?.let { it to "ai" }
}

/** Перекази: лише правило для цього отримувача або власний рахунок; інакше — питаємо. */
fun categorizeExpense(e: Expense): Pair<String, String>? {
    if (!e.transfer) return categorize(e.description, e.mcc)
    val cp = e.counterparty ?: return null
    if (cp.startsWith("iban:") && cp.removePrefix("iban:") in ownIbans()) return "skip" to "own"
    return findRule(Recipients.ruleKey(cp))?.takeIf { Categories.get(it) != null }?.let { it to "rule" }
}

/** IBAN власних рахунків monobank (картки й ФОП) — перекази на них не витрата. */
fun ownIbans(): Set<String> = SpendingConfig.members
    .flatMap { kvGet("own_ibans_$it")?.split(',').orEmpty() }
    .map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()

/** Одноразово для записів, імпортованих до появи полів переказу. */
fun tagOldTransfers(): Int {
    var n = 0
    for ((id, _, description) in untaggedTransferCandidates()) {
        // категорію, поставлену за загальним текстом (правило/ШІ), скидаємо — спитаємо про отримувача
        val reset = categorySourceOf(id) in setOf("rule", "ai", "hint", "mcc")
        markTransfer(id, Recipients.fromDescription(description), reset)
        n++
    }
    return n
}

private fun aiCategory(description: String, mcc: Int?): String? {
    if (System.getenv("GEMINI_API_KEY").isNullOrBlank() || description.isBlank()) return null
    val options = Categories.all.filter { it.kind != CatKind.EXCLUDED }.joinToString("\n") { "${it.code} — ${it.title}" }
    val prompt = """
        Визнач категорію витрати з банківської виписки в Україні.
        Опис операції: "$description"
        MCC: ${mcc ?: "невідомий"}

        Можливі категорії (код — назва):
        $options

        Відповідай ЛИШЕ кодом категорії латиницею. Якщо не впевнений хоча б на 80% (наприклад, маркетплейс,
        де могли купити що завгодно, або переказ людині), відповідай UNSURE.
    """.trimIndent()
    val answer = fetchFromGemini(prompt, listOf("UNSURE")).trim().lowercase().trim('.', '"', '`', '\'', ' ')
    return Categories.get(answer)?.takeIf { it.kind != CatKind.EXCLUDED }?.code
}

fun categoryPicker(expenseId: Int): InlineKeyboardMarkup {
    val rows: MutableList<List<InlineKeyboardButton>> = Categories.all
        .filter { it.kind != CatKind.EXCLUDED }
        .map { InlineKeyboardButton.CallbackData(it.label, "spc:$expenseId:${it.code}") }
        .chunked(2)
        .toMutableList()
    rows.add(listOf(InlineKeyboardButton.CallbackData("🚫 Не витрата (переказ своїм тощо)", "spc:$expenseId:skip")))
    return InlineKeyboardMarkup.create(rows)
}

fun detailsLine(e: Expense): String = if (e.transfer) {
    if (e.counterparty != null) "\n➡️ Переказ, отримувач: <b>${esc(Recipients.label(e.counterparty))}</b>\nЗапам'ятаю відповідь для цього отримувача."
    else "\n➡️ Переказ, отримувача у виписці не видно — щоразу питатиму."
} else {
    (e.mcc?.let { "\n<i>MCC $it</i>" } ?: "") + "\nЗапам'ятаю відповідь для схожих операцій."
}

fun askCategory(bot: Bot, e: Expense) {
    val targets = SpendingConfig.chatOf(e.owner)?.let { listOf(it) } ?: SpendingConfig.allowedChatIds
    val text = "❓ <b>Куди віднести?</b>\n${expenseLine(e)}${detailsLine(e)}"
    targets.forEach { sendHtml(bot, it, text, categoryPicker(e.id)) }
    markAsked(e.id)
}

/** Нова витрата: пробуємо визначити категорію; якщо не вийшло і [interactive] — питаємо в Telegram. */
fun processNewExpense(bot: Bot, id: Int, interactive: Boolean) {
    val e = getExpense(id) ?: return
    val result = try { categorizeExpense(e) } catch (ex: Exception) { println("Categorize error: ${ex.message}"); null }
    if (result != null) setExpenseCategory(id, result.first, result.second)
    else if (interactive) askCategory(bot, e)
    if (interactive) checkBudgetAlerts(bot)
}

/** Людина обрала категорію: ставимо її, запам'ятовуємо правило і застосовуємо до інших таких самих. */
fun applyUserCategory(id: Int, code: String): String? {
    val e = getExpense(id) ?: return null
    val cat = Categories.get(code) ?: return null
    setExpenseCategory(id, code, "user")
    if (e.transfer) {
        val cp = e.counterparty
        val note = if (cp != null) {
            upsertRule(Recipients.ruleKey(cp), code)
            val more = applyRecipientRuleToPending(cp, code)
            "\n🧭 Запам'ятав отримувача «${esc(Recipients.label(cp))}» → ${cat.label}" + if (more > 0) " (і ще $more таких)" else ""
        } else "\nОтримувача не видно, тож наступного разу спитаю знову."
        return "✅ ${expenseLine(e)}\n→ <b>${cat.label}</b>$note"
    }
    val pattern = normalizePattern(e.description)
    var note = ""
    if (pattern.length >= 3) {
        upsertRule(pattern, code)
        val more = applyRuleToPending(pattern, code)
        note = "\n🧭 Запам'ятав: «${esc(pattern)}» → ${cat.label}" + if (more > 0) " (і ще $more таких)" else ""
    }
    return "✅ ${expenseLine(e)}\n→ <b>${cat.label}</b>$note"
}

// === ПІДСУМОК МІСЯЦЯ ===

data class FixedLine(val category: SpendCategory, val planKop: Long, val actualKop: Long) {
    val committedKop get() = maxOf(planKop, actualKop)
}

data class MonthSummary(
    val month: YearMonth,
    val day: Int,
    val daysInMonth: Int,
    val isCurrent: Boolean,
    val fixed: List<FixedLine>,
    val variable: List<Pair<SpendCategory, Long>>,
    val variableTotal: Long,
    val byOwner: Map<Int, Long>,
    val pendingCount: Int,
    val pendingSum: Long,
    val target: Long,
    val ceiling: Long,
    /** Для «Маркетплейсів» та «Іншого»: найбільші магазини (назва, сума). */
    val stores: Map<String, List<Pair<String, Long>>> = emptyMap(),
) {
    val fixedCommitted get() = fixed.sumOf { it.committedKop }
    /** Разом = обов'язкові (план або факт, що більше) + фактичні змінні. */
    val total get() = fixedCommitted + variableTotal
    val variableBudget get() = target - fixedCommitted
    val expectedVariable get() = if (daysInMonth == 0) 0 else variableBudget * day / daysInMonth
}

fun budgetTargetKop() = (kvGet("budget_target")?.toLongOrNull() ?: DEFAULT_TARGET_UAH) * 100
fun budgetCeilingKop() = (kvGet("budget_ceiling")?.toLongOrNull() ?: DEFAULT_CEILING_UAH) * 100

fun monthSummary(ym: YearMonth): MonthSummary {
    val (from, to) = monthRange(ym)
    val rows = categoryTotals(from, to)
    val plans = getPlans()
    val today = LocalDate.now(KYIV)
    val current = YearMonth.from(today)
    val dim = ym.lengthOfMonth()
    val day = when {
        ym == current -> today.dayOfMonth
        ym.isBefore(current) -> dim
        else -> 0
    }
    val actual = rows.filter { it.category != null }.groupBy { it.category!! }.mapValues { (_, v) -> v.sumOf { it.sumKop } }
    val fixed = Categories.fixed.map { FixedLine(it, (plans[it.code] ?: 0) * 100L, actual[it.code] ?: 0L) }
    val variable = Categories.variable.mapNotNull { c -> actual[c.code]?.takeIf { it > 0 }?.let { c to it } }.sortedByDescending { it.second }
    val spent = rows.filter { Categories.get(it.category)?.counted == true }
    val pending = rows.filter { it.category == null }
    return MonthSummary(
        month = ym, day = day, daysInMonth = dim, isCurrent = ym == current,
        fixed = fixed, variable = variable, variableTotal = variable.sumOf { it.second },
        byOwner = spent.groupBy { it.owner }.mapValues { (_, v) -> v.sumOf { it.sumKop } },
        pendingCount = pending.sumOf { it.count }, pendingSum = pending.sumOf { it.sumKop },
        target = budgetTargetKop(), ceiling = budgetCeilingKop(),
        stores = STORE_BREAKDOWN.associateWith { topStores(it, from, to) },
    )
}

private val STORE_BREAKDOWN = listOf("market", "other")

private fun topStores(category: String, from: Instant, to: Instant): List<Pair<String, Long>> {
    val byStore = descriptionTotals(category, from, to)
        .groupBy { Categories.storeName(it.first) }
        .mapValues { (_, v) -> v.sumOf { it.second } }
        .entries.sortedByDescending { it.value }
    val top = byStore.take(3).map { it.key to it.value }
    val rest = byStore.drop(3).sumOf { it.value }
    return if (rest > 0) top + ("інші" to rest) else top
}

/** Одноразово: нові суми обов'язкових платежів (кредити 5 000, оренда 8 500, підписки 1 600). */
fun applyPlansV2() {
    if (kvGet("plans_v2") != null) return
    Categories.defaultPlans.forEach { (code, amount) -> setPlan(code, amount) }
    kvSet("plans_v2", Instant.now().toString())
}

/** Одноразово: стеля бюджету 50 000 ₴ (замість 45 000, яку могли зберегти через /budget). */
fun applyCeiling50k() {
    if (kvGet("ceiling_50k") != null) return
    kvSet("budget_ceiling", DEFAULT_CEILING_UAH.toString())
    kvSet("ceiling_50k", Instant.now().toString())
}

/** Одноразово: автоматично визначені платежі WayForPay → Вода (вибір користувача не чіпаємо). */
fun applyWayForPayHint(): Int {
    var n = 0
    for ((id, description) in autoCategorizedWith("wayforpay")) {
        val code = Categories.byKeyword(normalizePattern(description)) ?: continue
        setExpenseCategory(id, code, "hint"); n++
    }
    return n
}

/**
 * Ковзний план: на початку місяця план кожного обов'язкового платежу стає рівним тому,
 * що фактично сплатили в цій категорії за минулий місяць. Не платили — план лишається.
 * Перший запуск лише запам'ятовує поточний місяць, щоб не переписати щойно задані суми.
 */
fun maybeRollPlans(bot: Bot) {
    val current = YearMonth.now(KYIV)
    val key = "plans_rolled:$current"
    if (kvGet(key) != null) return
    if (kvGet("plans_roll_started") == null) {
        kvSet("plans_roll_started", current.toString())
        kvSet(key, Instant.now().toString())
        return
    }
    val prev = current.minusMonths(1)
    val (from, to) = monthRange(prev)
    val actual = categoryTotals(from, to).filter { it.category != null }
        .groupBy { it.category!! }.mapValues { (_, v) -> v.sumOf { it.sumKop } }
    val plans = getPlans()
    val changes = mutableListOf<String>()
    for (c in Categories.fixed) {
        val paidKop = actual[c.code] ?: 0L
        if (paidKop <= 0) continue
        val newPlan = Math.round(paidKop / 100.0).toInt()
        val old = plans[c.code] ?: 0
        if (newPlan != old) {
            setPlan(c.code, newPlan)
            changes.add("${c.label}: ${uah(old * 100L)} → <b>${uah(newPlan * 100L)}</b>")
        }
    }
    kvSet(key, Instant.now().toString())
    if (changes.isNotEmpty()) {
        val fixedSum = getPlans().filterKeys { k -> Categories.fixed.any { it.code == k } }.values.sum() * 100L
        broadcastSpending(
            bot,
            "📌 <b>Обов'язкові на ${monthTitle(current).lowercase()}</b> — за фактом ${monthTitle(prev).lowercase()}:\n" +
                changes.joinToString("\n") +
                "\n\nРазом ${uah(fixedSum)}, на змінні лишається ${uah(budgetTargetKop() - fixedSum)}. Змінити вручну: /plan"
        )
    }
}

/** Перевіряє витрати, визначені ШІ або ще без категорії, за свіжими підказками (напр. Rozetka → Маркетплейси). */
fun recheckWithHints(): Int {
    var changed = 0
    for ((id, description) in expensesForHintRecheck()) {
        val code = Categories.byKeyword(normalizePattern(description)) ?: continue
        setExpenseCategory(id, code, "hint")
        changed++
    }
    return changed
}

fun renderMonthSummary(s: MonthSummary): String = buildString {
    append("<b>💰 ${monthTitle(s.month)}</b>")
    if (s.isCurrent) append(" · день ${s.day} з ${s.daysInMonth}")
    append("\n\n")

    val pct = if (s.target > 0) (s.total * 100 / s.target).toInt() else 0
    val mark = when {
        s.total >= s.ceiling -> " 🚨"
        s.total >= s.target -> " ⚠️"
        else -> ""
    }
    append("<b>Разом: ${uah(s.total)}</b> з ${uah(s.target)}$mark\n")
    append("${bar(pct)} $pct% · стеля ${uah(s.ceiling)}\n")
    append("<i>Обов'язкові платежі враховані наперед.</i>\n\n")

    append("<b>📌 Обов'язкові — ${uah(s.fixedCommitted)}</b>\n")
    for (f in s.fixed) {
        append("${f.category.label} — ")
        when {
            f.actualKop > f.planKop -> append("${uah(f.actualKop)} ⚠️ план ${uah(f.planKop)}")
            f.actualKop > 0 -> append("${uah(f.planKop)} <i>(списано ${uah(f.actualKop)})</i>")
            else -> append(uah(f.planKop))
        }
        append("\n")
    }

    append("\n<b>🛍 Змінні — ${uah(s.variableTotal)}</b> з ${uah(s.variableBudget)}\n")
    if (s.isCurrent) {
        val expected = s.expectedVariable
        if (s.variableTotal <= expected) append("✅ Темп у нормі: на сьогодні можна до ${uah(expected)}\n")
        else append("📈 Швидше за план на ${uah(s.variableTotal - expected)}\n")
        val left = s.variableBudget - s.variableTotal
        val daysLeft = s.daysInMonth - s.day + 1
        if (left > 0) append("Лишилось ${uah(left)} — це ≈ ${uah(left / daysLeft)} на день\n")
        else append("Змінний бюджет вичерпано, перевищення ${uah(-left)}\n")
    }
    if (s.variable.isEmpty()) append("Поки що нічого\n")
    for ((c, sum) in s.variable) {
        val share = if (s.variableTotal > 0) sum * 100 / s.variableTotal else 0
        append("${c.label} — ${uah(sum)} · $share%\n")
        s.stores[c.code]?.takeIf { it.isNotEmpty() }?.let { stores ->
            append("   <i>" + stores.joinToString(" · ") { "${esc(it.first)} ${uah(it.second)}" } + "</i>\n")
        }
    }

    if (s.byOwner.isNotEmpty()) {
        append("\n👥 З карток: ")
        append(s.byOwner.toSortedMap().entries.joinToString(" · ") { "${esc(SpendingConfig.memberName(it.key))} ${uah(it.value)}" })
        append("\n")
    }
    if (s.pendingCount > 0) append("\n❓ Без категорії: ${s.pendingCount} на ${uah(s.pendingSum)} — у суму ще не входять\n")
}

fun summaryKeyboard(ym: YearMonth): InlineKeyboardMarkup {
    val rows = mutableListOf<List<InlineKeyboardButton>>()
    rows.add(listOf(
        InlineKeyboardButton.CallbackData("📋 Останні", "spr:$ym"),
        InlineKeyboardButton.CallbackData("🔄 Оновити", "spm:$ym"),
    ))
    val pending = pendingCount()
    if (pending > 0) rows.add(listOf(InlineKeyboardButton.CallbackData("❓ Розібрати без категорії ($pending)", "spn")))
    val nav = mutableListOf<InlineKeyboardButton>(
        InlineKeyboardButton.CallbackData("◀️ ${monthTitle(ym.minusMonths(1))}", "spm:${ym.minusMonths(1)}")
    )
    if (ym.isBefore(YearMonth.now(KYIV))) {
        nav.add(InlineKeyboardButton.CallbackData("${monthTitle(ym.plusMonths(1))} ▶️", "spm:${ym.plusMonths(1)}"))
    }
    rows.add(nav)
    return InlineKeyboardMarkup.create(rows)
}

fun renderRecent(ym: YearMonth): Pair<String, InlineKeyboardMarkup> {
    val (from, to) = monthRange(ym)
    val list = recentExpenses(from, to, 12)
    val text = buildString {
        append("<b>📋 Останні витрати · ${monthTitle(ym)}</b>\n\n")
        if (list.isEmpty()) append("Поки що порожньо.")
        list.forEach { append("${Categories.get(it.category)?.emoji ?: "❓"} ${expenseLine(it)}\n") }
        if (list.isNotEmpty()) append("\nНатисни ✏️, щоб змінити категорію.")
    }
    val rows = mutableListOf<List<InlineKeyboardButton>>()
    list.forEach {
        val title = it.description.ifBlank { "без опису" }.take(24)
        rows.add(listOf(InlineKeyboardButton.CallbackData("✏️ ${uah(it.amountKop)} · $title", "spe:${it.id}")))
    }
    rows.add(listOf(InlineKeyboardButton.CallbackData("⬅️ До підсумку", "spm:$ym")))
    return text to InlineKeyboardMarkup.create(rows)
}

fun renderPlan(): String = buildString {
    val plans = getPlans()
    append("<b>📌 Обов'язкові платежі на місяць</b>\n")
    var sum = 0L
    for (c in Categories.fixed) {
        val amount = plans[c.code] ?: 0
        sum += amount
        append("${c.label} — ${uah(amount * 100L)} · <code>/plan ${c.code} $amount</code>\n")
    }
    val target = budgetTargetKop()
    append("\nРазом обов'язкових: <b>${uah(sum * 100)}</b>\n")
    append("Ціль ${uah(target)}, стеля ${uah(budgetCeilingKop())} · <code>/budget ${target / 100} ${budgetCeilingKop() / 100}</code>\n")
    append("На змінні витрати лишається <b>${uah(target - sum * 100)}</b>")
    append("\n\n<i>1-го числа план кожного платежу стає рівним сплаченому за минулий місяць (якщо платіж був). /plan змінює вручну.</i>")
}

fun renderRules(): Pair<String, InlineKeyboardMarkup?> {
    val rules = getRules()
    if (rules.isEmpty()) {
        return "🧭 Правил поки немає. Вони з'являються, коли ви обираєте категорію для покупки." to null
    }
    val shown = rules.take(40)
    val text = buildString {
        append("<b>🧭 Правила</b> (текст в описі → категорія)\n\n")
        shown.forEach {
            val what = if (it.pattern.startsWith("to:")) "➡️ " + Recipients.label(it.pattern.removePrefix("to:")) else it.pattern
            append("• ${esc(what)} → ${Categories.get(it.category)?.label ?: it.category}\n")
        }
        if (rules.size > shown.size) append("…і ще ${rules.size - shown.size}\n")
        append("\nНатисни 🗑, щоб видалити правило.")
    }
    val rows = shown.map {
        val what = if (it.pattern.startsWith("to:")) "➡️ " + Recipients.label(it.pattern.removePrefix("to:")) else it.pattern
        listOf(InlineKeyboardButton.CallbackData("🗑 ${what.take(30)}", "spd:${it.id}"))
    }
    return text to InlineKeyboardMarkup.create(rows)
}

// === ПОПЕРЕДЖЕННЯ ПРО БЮДЖЕТ ===

fun checkBudgetAlerts(bot: Bot) {
    if (SpendingConfig.allowedChatIds.isEmpty()) return
    try {
        val today = LocalDate.now(KYIV)
        val ym = YearMonth.from(today)
        val s = monthSummary(ym)
        val key = "alert:$ym"
        when {
            s.total >= s.ceiling -> if (kvGet("$key:ceiling") == null) {
                kvSet("$key:ceiling", Instant.now().toString())
                kvSet("$key:target", Instant.now().toString())
                broadcastSpending(bot, "🚨 <b>Перевищено стелю ${uah(s.ceiling)}</b> за ${monthTitle(ym).lowercase()}: вже ${uah(s.total)}.")
            }
            s.total >= s.target -> if (kvGet("$key:target") == null) {
                kvSet("$key:target", Instant.now().toString())
                broadcastSpending(bot, "⚠️ <b>Досягли цілі ${uah(s.target)}</b> за ${monthTitle(ym).lowercase()}: зараз ${uah(s.total)}. До стелі лишилось ${uah(s.ceiling - s.total)}.")
            }
            else -> {
                val expected = s.expectedVariable
                val ahead = s.variableTotal - expected
                val paceKey = "$key:pace:$today"
                if (s.day < s.daysInMonth && ahead > 50_000 && s.variableTotal * 100 > expected * 115 && kvGet(paceKey) == null) {
                    kvSet(paceKey, Instant.now().toString())
                    val daysLeft = s.daysInMonth - s.day + 1
                    val perDay = maxOf(0L, s.variableBudget - s.variableTotal) / daysLeft
                    broadcastSpending(
                        bot,
                        "📈 <b>Витрачаємо швидше за план.</b> Змінні — ${uah(s.variableTotal)}, а на ${s.day}-й день норма до ${uah(expected)}.\n" +
                            "Щоб вкластися в ${uah(s.target)}, далі ≈ ${uah(perDay)} на день."
                    )
                }
            }
        }
    } catch (e: Exception) {
        println("Budget alert error: ${e.message}")
    }
}

// === ЩОТИЖНЕВЕ НАГАДУВАННЯ ===

fun weeklyText(): String = buildString {
    val now = ZonedDateTime.now(KYIV)
    val rows = categoryTotals(now.minusDays(7).toInstant(), now.toInstant())
    val byCat = rows.filter { it.category != null }.groupBy { it.category!! }.mapValues { (_, v) -> v.sumOf { it.sumKop } }
    val variable = Categories.variable.mapNotNull { c -> byCat[c.code]?.takeIf { it > 0 }?.let { c to it } }.sortedByDescending { it.second }
    append("📅 <b>Тиждень у витратах</b>\n\n")
    if (variable.isEmpty()) append("Змінних витрат за 7 днів не знайшов.\n")
    else {
        append("Змінні за 7 днів: <b>${uah(variable.sumOf { it.second })}</b>\n")
        variable.take(5).forEach { (c, sum) -> append("${c.label} — ${uah(sum)}\n") }
    }
    val s = monthSummary(YearMonth.from(now))
    append("\nМісяць: ${uah(s.total)} з ${uah(s.target)}")
    if (s.isCurrent) {
        val left = s.variableBudget - s.variableTotal
        append(if (left > 0) ", на змінні лишилось ${uah(left)}" else ", змінний бюджет вичерпано")
    }
    append("\n\n📎 <b>Час завантажити виписку ПУМБ за тиждень</b> — просто надішли файл сюди.")
    val pending = pendingCount()
    if (pending > 0) append("\n❓ Без категорії: $pending — натисни «💰 Витрати» → «Розібрати».")
}
