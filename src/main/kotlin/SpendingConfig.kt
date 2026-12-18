// Налаштування трекера витрат. Усе береться зі змінних середовища, у коді немає жодних токенів.
//
// ALLOWED_CHAT_IDS    — через кому: перший id — особа 1 (власник MONO_TOKEN_1), другий — особа 2.
//                       Можна додати й інші чати (наприклад, спільну групу) — вони лише бачать витрати.
//                       Якщо змінна порожня, розділ витрат вимкнений для всіх.
// MEMBER_NAMES        — необов'язково, імена через кому в тому ж порядку (типово «Особа 1,Особа 2»).
// MONO_TOKEN_1/2      — персональні токени monobank (api.monobank.ua).
// MONO_WEBHOOK_SECRET — випадковий рядок від 16 символів, частина секретної адреси вебхука.
// PUBLIC_URL          — https-адреса сервісу; на Render можна не задавати (є RENDER_EXTERNAL_URL).
object SpendingConfig {
    val members = listOf(1, 2)

    val allowedChatIds: List<Long> = System.getenv("ALLOWED_CHAT_IDS").orEmpty()
        .split(',', ';', ' ')
        .mapNotNull { it.trim().toLongOrNull() }

    private val memberNames: List<String> = System.getenv("MEMBER_NAMES").orEmpty()
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val webhookSecret: String? = System.getenv("MONO_WEBHOOK_SECRET")?.trim()?.takeIf { it.length >= 16 }

    val publicUrl: String? = (System.getenv("PUBLIC_URL") ?: System.getenv("RENDER_EXTERNAL_URL"))
        ?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") }

    fun monoToken(member: Int): String? = System.getenv("MONO_TOKEN_$member")?.trim()?.takeIf { it.isNotEmpty() }

    fun isAllowed(chatId: Long) = chatId in allowedChatIds

    /** Номер учасника (1 або 2) за id користувача Telegram. */
    fun memberOf(userId: Long): Int? = allowedChatIds.indexOf(userId).takeIf { it in 0..1 }?.plus(1)

    /** Особистий чат учасника — туди йдуть питання про його витрати. */
    fun chatOf(member: Int): Long? = allowedChatIds.getOrNull(member - 1)

    fun memberName(member: Int): String = memberNames.getOrNull(member - 1) ?: "Особа $member"

    fun webhookUrl(member: Int): String? {
        val base = publicUrl ?: return null
        val secret = webhookSecret ?: return null
        return "$base/mono/$secret/$member"
    }
}
