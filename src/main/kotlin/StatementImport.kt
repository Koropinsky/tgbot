import com.github.kotlintelegrambot.Bot
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime

/** Одна витрата з файлу виписки. amountKop — додатна сума витрати в копійках. */
data class ParsedTx(
    val externalId: String,
    val occurredAt: Instant,
    val amountKop: Long,
    val description: String,
    val mcc: Int? = null,
    val transfer: Boolean = false,
    val counterparty: String? = null,
)

interface StatementParser {
    val source: String
    fun canParse(fileName: String, content: ByteArray): Boolean
    /** Повертає лише витрати (надходження пропустити). externalId має бути стабільним, щоб повторний файл не дублював записи. */
    fun parse(fileName: String, content: ByteArray): List<ParsedTx>
}

/**
 * Розбір PDF-виписки ПУМБ («Виписка по рахунку»). Кожна операція — рядок виду
 *   <дата> <сума> <вал> <дата постінгу> <сума у валюті рахунку> <вал> <комісія> <вал> <картка/рахунок> <опис> <тип>
 * а час операції — на наступному рядку. Типи: «Покупка», «Списання» (витрати), «Надходження» (пропускаємо).
 * Ідентифікатора операції у виписці немає, тому ключ — рахунок + дата й час + сума + опис
 * (+ порядковий номер для однакових операцій в одну секунду). Перетин виписок за датами не дає дублів.
 */
object PumbStatementParser : StatementParser {
    override val source = "pumb"

    private const val AMOUNT = """(\d[\d ]*\.\d{2})"""
    private val opLine = Regex("""^(\d{4}-\d{2}-\d{2}) $AMOUNT ([A-Z]{3}) (\d{4}-\d{2}-\d{2}) $AMOUNT ([A-Z]{3}) $AMOUNT ([A-Z]{3}) (.*?)\s*(\S+)$""")
    private val timeLine = Regex("""^(\d{2}:\d{2}:\d{2})\s*(.*)$""")
    private val iban = Regex("""UA\d{27}""")
    private val ibanSpaced = Regex("""UA\d{2}(?: ?\d){25}""")
    private val cardMask = Regex("""^\d{6,8}\*{4}\d{4}\s*""")
    private val accountNo = Regex("""ACCOUNT\s+(\d{10,})""")
    private val incomeTypes = setOf("надходження", "зарахування", "повернення")

    private fun pdfText(content: ByteArray): String? = try {
        Loader.loadPDF(content).use { doc -> PDFTextStripper().apply { sortByPosition = true }.getText(doc) }
    } catch (e: Exception) {
        null
    }

    override fun canParse(fileName: String, content: ByteArray): Boolean {
        if (content.size < 5 || String(content, 0, 5, Charsets.ISO_8859_1) != "%PDF-") return false
        val text = pdfText(content) ?: return false
        return text.contains("ПУМБ") && text.contains("Інформація про рух коштів")
    }

    override fun parse(fileName: String, content: ByteArray): List<ParsedTx> {
        val lines = (pdfText(content) ?: error("PDF не читається")).lines().map { it.trim() }
        val statementAccount = lines.take(40).firstNotNullOfOrNull { ibanSpaced.find(it)?.value?.replace(" ", "") } ?: "unknown"
        val seen = HashMap<String, Int>()
        val result = mutableListOf<ParsedTx>()

        for ((i, line) in lines.withIndex()) {
            val m = opLine.matchEntire(line) ?: continue
            val (date, _, _, _, accountAmount, _, commission, _, rest, type) = m.destructured
            if (type.lowercase() in incomeTypes) continue

            var time: String? = null
            var timeTail = ""
            val following = mutableListOf<String>()
            for (j in i + 1..minOf(i + 3, lines.lastIndex)) {
                if (opLine.matches(lines[j])) break
                val t = timeLine.matchEntire(lines[j])
                if (t != null && time == null) { time = t.groupValues[1]; timeTail = t.groupValues[2] } else following.add(lines[j])
            }

            val body = rest.replace(cardMask, "").trim()
            val description = when {
                iban.containsMatchIn(body) -> {
                    // перший IBAN — рахунок виписки, отримувач — у наступних рядках
                    val target = following.firstNotNullOfOrNull { iban.find(it)?.value }
                    if (target != null) "Переказ на рахунок …${target.takeLast(4)}" else "Переказ між рахунками"
                }
                accountNo.containsMatchIn(body) -> "Переказ на рахунок …${accountNo.find(body)!!.groupValues[1].takeLast(4)}"
                else -> "$body $timeTail".replace(Regex("\\s+"), " ").trim()
            }

            val kop = BigDecimal(accountAmount.replace(" ", "")).add(BigDecimal(commission.replace(" ", "")))
                .movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
            if (kop <= 0) continue
            val whenStr = "${date}T${time ?: "00:00:00"}"
            val occurredAt = LocalDateTime.parse(whenStr).atZone(KYIV).toInstant()

            val base = "$statementAccount|$whenStr|$kop|${normalizePattern(description)}"
            val n = seen.merge(base, 1, Int::plus)!!
            val transfer = description.startsWith("Переказ")
            val counterparty = if (transfer) Recipients.fromDescription(description) else null
            result.add(ParsedTx(sha256("$base#$n").take(40), occurredAt, kop, description, null, transfer, counterparty))
        }
        return result
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

val statementParsers: List<StatementParser> = listOf(PumbStatementParser)

data class ImportResult(val status: String, val message: String)

/** Виписки ПУМБ завжди належать особі 2 — хоч би хто з вас надіслав файл. */
const val PUMB_OWNER = 2

fun importStatement(bot: Bot, uploader: Int, fileName: String, content: ByteArray): ImportResult {
    val parser = statementParsers.firstOrNull { it.canParse(fileName, content) }
        ?: return ImportResult(
            "unsupported",
            "📎 Файл «${esc(fileName)}» збережено. Розбір виписки ПУМБ ще не налаштований — " +
                "щойно його додамо, команда /reimport обробить усі збережені файли."
        )
    val owner = if (parser.source == PumbStatementParser.source) PUMB_OWNER else uploader
    return try {
        val txs = parser.parse(fileName, content)
        var added = 0
        var pending = 0
        for (tx in txs) {
            val id = insertExpense(parser.source, tx.externalId, owner, null, tx.occurredAt, tx.amountKop, tx.description, tx.mcc, tx.transfer, tx.counterparty) ?: continue
            added++
            processNewExpense(bot, id, interactive = false)
            if (getExpense(id)?.category == null) pending++
        }
        checkBudgetAlerts(bot)
        val pendingNote = if (pending > 0) "\n❓ Без категорії: $pending — «💰 Витрати» → «Розібрати»." else ""
        ImportResult("parsed", "✅ «${esc(fileName)}»: у файлі ${txs.size} витрат, нових $added.$pendingNote")
    } catch (e: Exception) {
        println("Statement parse error: ${e.message}")
        ImportResult("error", "❌ Не вдалося розібрати «${esc(fileName)}». Файл збережено, спробуємо ще раз через /reimport.")
    }
}
