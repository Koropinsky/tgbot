/**
 * Отримувачі переказів. Правило для переказу прив'язується до конкретного отримувача
 * (IBAN, маска картки, ім'я), а не до загального тексту на кшталт «Переказ на картку».
 */
object Recipients {
    private val maskedCard = Regex("""(\d{4,6})?[*•x]{2,}\s*(\d{4})""", RegexOption.IGNORE_CASE)
    private val iban = Regex("""UA\d{27}""")
    private val generic = Regex(
        """^(переказ(и)?|грошовий переказ|переказ коштів|на картку|з картки|на рахунок|поповнення|переказ на картку|переказ з картки|переказ між рахунками|transfer|p2p)$""",
        RegexOption.IGNORE_CASE
    )

    private fun cardKey(text: String): String? = maskedCard.find(text)?.let { m ->
        val first = m.groupValues[1]
        "card:" + (if (first.isNotEmpty()) "$first*" else "*") + m.groupValues[2]
    }

    /** Ключ отримувача для monobank: IBAN → маска картки → ім'я → змістовний опис. */
    fun monoKey(description: String, counterIban: String?, counterName: String?): String? {
        counterIban?.trim()?.takeIf { it.isNotEmpty() }?.let { return "iban:" + it.uppercase() }
        cardKey(description)?.let { return it }
        counterName?.trim()?.takeIf { it.isNotEmpty() }?.let { return "name:" + normalizePattern(it) }
        return descriptionKey(description)
    }

    /** Ключ отримувача з опису (ПУМБ, старі записи). */
    fun fromDescription(description: String): String? {
        iban.find(description)?.let { return "iban:" + it.value }
        Regex("""рахунок …(\d{4})""").find(description)?.let { return "acct:" + it.groupValues[1] }
        cardKey(description)?.let { return it }
        return descriptionKey(description)
    }

    private fun descriptionKey(description: String): String? {
        val d = normalizePattern(description).trim('.', ',', ':', ' ')
        if (d.length < 3 || generic.matches(d)) return null
        return "desc:$d"
    }

    /** Як показати отримувача людині. */
    fun label(key: String?): String = when {
        key == null -> "не видно у виписці"
        key.startsWith("iban:") -> "рахунок …" + key.takeLast(4)
        key.startsWith("acct:") -> "рахунок …" + key.removePrefix("acct:")
        key.startsWith("card:") -> "картка …" + key.takeLast(4)
        key.startsWith("name:") -> key.removePrefix("name:")
        key.startsWith("desc:") -> key.removePrefix("desc:")
        else -> key
    }

    fun ruleKey(counterparty: String) = "to:$counterparty"
}
