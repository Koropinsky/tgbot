import com.github.kotlintelegrambot.Bot
import java.time.Instant

/** Одна витрата з файлу виписки. amountKop — додатна сума витрати в копійках. */
data class ParsedTx(
    val externalId: String,
    val occurredAt: Instant,
    val amountKop: Long,
    val description: String,
    val mcc: Int? = null,
)

interface StatementParser {
    val source: String
    fun canParse(fileName: String, content: ByteArray): Boolean
    /** Повертає лише витрати (надходження пропустити). externalId має бути стабільним, щоб повторний файл не дублював записи. */
    fun parse(fileName: String, content: ByteArray): List<ParsedTx>
}

/**
 * Розбір виписки ПУМБ. Формат експорту ще не бачили, тому поки нічого не розбирається:
 * файли зберігаються в statement_uploads, а коли з'явиться справжній зразок —
 * реалізуйте canParse/parse тут і надішліть боту /reimport, щоб обробити вже завантажені.
 */
object PumbStatementParser : StatementParser {
    override val source = "pumb"
    override fun canParse(fileName: String, content: ByteArray): Boolean = false
    override fun parse(fileName: String, content: ByteArray): List<ParsedTx> = emptyList()
}

val statementParsers: List<StatementParser> = listOf(PumbStatementParser)

data class ImportResult(val status: String, val message: String)

fun importStatement(bot: Bot, owner: Int, fileName: String, content: ByteArray): ImportResult {
    val parser = statementParsers.firstOrNull { it.canParse(fileName, content) }
        ?: return ImportResult(
            "unsupported",
            "📎 Файл «${esc(fileName)}» збережено. Розбір виписки ПУМБ ще не налаштований — " +
                "щойно його додамо, команда /reimport обробить усі збережені файли."
        )
    return try {
        val txs = parser.parse(fileName, content)
        var added = 0
        var pending = 0
        for (tx in txs) {
            val id = insertExpense(parser.source, tx.externalId, owner, null, tx.occurredAt, tx.amountKop, tx.description, tx.mcc) ?: continue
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
