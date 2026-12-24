/**
 * HIDDEN — категорію можна обрати (і бот визначає її сам), але витрати в ній не рахуються
 * і ніде не показуються: це покупки для інших людей.
 */
enum class CatKind { FIXED, VARIABLE, HIDDEN, EXCLUDED }

data class SpendCategory(val code: String, val emoji: String, val title: String, val kind: CatKind) {
    val label: String get() = "$emoji $title"
    /** Чи входить у суми бюджету. */
    val counted: Boolean get() = kind == CatKind.FIXED || kind == CatKind.VARIABLE
}

object Categories {
    val all = listOf(
        // Обов'язкові: план на місяць враховується наперед, фактичні списання йдуть у цей же рядок
        SpendCategory("loans", "🏦", "Кредити", CatKind.FIXED),
        SpendCategory("rent", "🏠", "Оренда і комуналка", CatKind.FIXED),
        SpendCategory("subs", "📺", "Підписки", CatKind.FIXED),
        SpendCategory("water", "💧", "Вода", CatKind.FIXED),
        // Змінні
        SpendCategory("food", "🛒", "Продукти", CatKind.VARIABLE),
        SpendCategory("cafe", "🍽", "Кафе і доставка", CatKind.VARIABLE),
        SpendCategory("transport", "🚕", "Транспорт і таксі", CatKind.VARIABLE),
        SpendCategory("health", "💊", "Здоров'я і аптека", CatKind.VARIABLE),
        SpendCategory("home", "🧴", "Дім і побут", CatKind.VARIABLE),
        SpendCategory("clothes", "👕", "Одяг і краса", CatKind.VARIABLE),
        // Ігри й розваги купуємо для друга (у нього дорожче) — не рахуємо і не показуємо
        SpendCategory("fun", "🎮", "Розваги і хобі", CatKind.HIDDEN),
        SpendCategory("gifts", "🎁", "Подарунки", CatKind.VARIABLE),
        SpendCategory("mobile", "📱", "Зв'язок", CatKind.VARIABLE),
        SpendCategory("cash", "🏧", "Готівка", CatKind.VARIABLE),
        SpendCategory("cats", "🐈", "Коти", CatKind.VARIABLE),
        SpendCategory("market", "🏬", "Маркетплейси", CatKind.VARIABLE),
        SpendCategory("other", "📦", "Інше", CatKind.VARIABLE),
        // Не рахується у витратах: перекази між собою, на свої рахунки, поповнення банок тощо
        SpendCategory("skip", "🚫", "Не витрата", CatKind.EXCLUDED),
    )

    private val byCode = all.associateBy { it.code }
    fun get(code: String?): SpendCategory? = code?.let { byCode[it] }

    val fixed = all.filter { it.kind == CatKind.FIXED }
    val variable = all.filter { it.kind == CatKind.VARIABLE }
    /** Коди категорій, витрати в яких не показуємо у списках. */
    val hiddenCodes = all.filter { it.kind == CatKind.HIDDEN }.map { it.code }

    /** План обов'язкових платежів (грн), з якого стартує база. Змінюється командою /plan. */
    val defaultPlans = linkedMapOf("loans" to 5000, "rent" to 8500, "subs" to 1600, "water" to 660)

    /** Перекази: лише людина знає, чи це витрата, тому бот завжди питає. */
    val transferMcc = setOf(4829, 6012, 6051, 6536, 6537, 6538, 6540)

    private val mccMap = HashMap<Int, String>().apply {
        fun add(code: String, vararg mccs: Int) { for (m in mccs) put(m, code) }
        add("food", 5411, 5422, 5441, 5451, 5462, 5499, 5297, 5298)
        add("cafe", 5812, 5813, 5814)
        add("transport", 4111, 4112, 4121, 4131, 4511, 4784, 4789, 5172, 5541, 5542, 5983, 7512, 7523, 7531, 7538, 7542)
        add("health", 5122, 5912, 5975, 5976, 8011, 8021, 8031, 8041, 8042, 8043, 8049, 8050, 8062, 8071, 8099)
        add("cats", 742, 5995)
        add("home", 5200, 5211, 5231, 5251, 5261, 5310, 5331, 5712, 5713, 5714, 5718, 5719, 5722, 5732, 7210, 7216, 7217)
        add("clothes", 5611, 5621, 5631, 5641, 5651, 5655, 5661, 5681, 5691, 5697, 5698, 5699, 5948, 5977, 7230, 7298)
        add("fun", 4722, 5733, 5735, 5816, 5940, 5941, 5942, 5945, 5994, 7011, 7832, 7841, 7922, 7929, 7932, 7933, 7941, 7991, 7992, 7994, 7996, 7997, 7998, 7999)
        add("gifts", 5944, 5947, 5992)
        add("mobile", 4812, 4814, 4816)
        add("subs", 4899, 5815, 5817, 5818, 5968)
        add("rent", 4900, 6513)
        add("cash", 6010, 6011)
        add("market", 5964, 5969)
    }

    /**
     * Підказки за текстом опису (нижній регістр). Перевіряються після ваших правил і до MCC,
     * щоб обов'язкові платежі не губились у «Продуктах» чи «Іншому».
     */
    val keywordHints: List<Pair<String, String>> = listOf(
        "погашення кредит" to "loans", "кредит" to "loans", "розстрочк" to "loans", "оплата частинами" to "loans",
        "комунал" to "rent", "оренд" to "rent", "осбб" to "rent", "водоканал" to "rent", "енерго" to "rent",
        "нафтогаз" to "rent", "газопостач" to "rent", "газмереж" to "rent", "квартплат" to "rent",
        "netflix" to "subs", "spotify" to "subs", "youtube" to "subs", "apple.com" to "subs", "icloud" to "subs",
        "megogo" to "subs", "sweet.tv" to "subs", "openai" to "subs", "chatgpt" to "subs",
        "anthropic" to "subs", "claude.ai" to "subs",
        "доставка води" to "water", "питна вода" to "water", "wayforpay" to "water",
        "silpo" to "food", "сільпо" to "food", "atb" to "food", "атб" to "food", "novus" to "food", "varus" to "food",
        "fora " to "food", "auchan" to "food", "metro cash" to "food", "eko market" to "food", "velmart" to "food", "roshen" to "food",
        "uklon" to "transport", "bolt.eu" to "transport", "uber" to "transport", "wog" to "transport", "okko" to "transport", "poltavatrans" to "transport",
        "fuddeliveri" to "cafe", "glovo" to "cafe", "mcdonald" to "cafe", "kfc" to "cafe", "puzata" to "cafe",
        "apteka" to "health", "аптека" to "health",
        "eva" to "clothes", "sinsay" to "clothes", "modamania" to "clothes", "prostor" to "clothes", "watsons" to "clothes", "brocard" to "clothes", "notino" to "clothes",
        "makeup" to "clothes",
        "rozetka" to "market", "allo.ua" to "market", "allo " to "market", "prom.ua" to "market", "epicentr" to "market",
        "епіцентр" to "market", "olx" to "market", "comfy" to "market", "foxtrot" to "market", "kasta" to "market",
        "aliexpress" to "market", "temu" to "market", "amazon" to "market", "moyo" to "market", "citrus" to "market",
        "novapay" to "market", "nova poshta" to "market", "нова пошта" to "market",
        "avrora" to "home", "cable_tv" to "subs",
        "зоомагазин" to "cats", "masterzoo" to "cats", "ветклін" to "cats", "ветеринар" to "cats",
    )

    fun byKeyword(normalizedDescription: String): String? =
        keywordHints.filter { normalizedDescription.contains(it.first) }.maxByOrNull { it.first.length }?.second

    /** Відомі магазини: підрядок опису → назва, яку показуємо в підсумку. */
    private val storeNames = listOf(
        "rozetka" to "Rozetka", "allo" to "Allo", "prom.ua" to "Prom", "epicentr" to "Епіцентр", "епіцентр" to "Епіцентр",
        "olx" to "OLX", "comfy" to "Comfy", "foxtrot" to "Фокстрот", "kasta" to "Kasta", "aliexpress" to "AliExpress",
        "temu" to "Temu", "amazon" to "Amazon", "moyo" to "MOYO", "citrus" to "Цитрус",
        "novapay" to "Нова пошта (NovaPay)", "nova poshta" to "Нова пошта", "нова пошта" to "Нова пошта",
    )

    private val paymentPrefix = Regex("""^(rpay|liqpay|platon|wfp|portmone|ipay\.ua|fondy|p24|google|apple)\s*\*\s*""", RegexOption.IGNORE_CASE)
    private val tail = Regex("""\s+(kyiv|kiev|київ|kharkiv|dnipro|lviv|odesa|poltava|полтава)?\s*[a-z]{2}$""", RegexOption.IGNORE_CASE)

    /** Коротка назва магазину з опису операції: «RPAY*ROZETKA MP KYIV UA» → «Rozetka». */
    fun storeName(description: String): String {
        val lower = description.lowercase()
        storeNames.firstOrNull { lower.contains(it.first) }?.let { return it.second }
        val cleaned = description.replace(paymentPrefix, "").replace(tail, "").replace(Regex("\\s+"), " ").trim()
        return cleaned.split(' ').take(2).joinToString(" ").ifBlank { "без опису" }
    }

    /** Категорія за MCC; null — код невідомий або неоднозначний (маркетплейси, «різне»). */
    fun byMcc(mcc: Int?): String? = mcc?.let { mccMap[it] }
}
