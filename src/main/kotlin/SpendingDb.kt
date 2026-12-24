import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant

data class Expense(
    val id: Int,
    val source: String,
    val owner: Int,
    val occurredAt: Instant,
    val amountKop: Long,
    val description: String,
    val mcc: Int?,
    val category: String?,
    /** Переказ людині/на рахунок: категорію визначає лише правило для цього отримувача або людина. */
    val transfer: Boolean = false,
    /** Ключ отримувача переказу (iban:…, card:…, name:…), якщо його видно. */
    val counterparty: String? = null,
)

data class CategoryTotal(val category: String?, val owner: Int, val sumKop: Long, val count: Int)
data class CategoryRule(val id: Int, val pattern: String, val category: String)
data class StatementUpload(val id: Int, val owner: Int, val fileName: String, val content: ByteArray, val status: String)

fun initSpendingTables() {
    try {
        getDatabaseConnection().use { conn ->
            conn.createStatement().execute(
                """
                CREATE TABLE IF NOT EXISTS expenses (
                    id SERIAL PRIMARY KEY,
                    source TEXT NOT NULL,
                    external_id TEXT,
                    owner INT NOT NULL,
                    account TEXT,
                    occurred_at TIMESTAMPTZ NOT NULL,
                    amount_kop BIGINT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    mcc INT,
                    category TEXT,
                    category_source TEXT,
                    asked BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    UNIQUE (source, external_id)
                );
                CREATE INDEX IF NOT EXISTS expenses_occurred_at_idx ON expenses (occurred_at);
                ALTER TABLE expenses ADD COLUMN IF NOT EXISTS ignored BOOLEAN NOT NULL DEFAULT FALSE;
                ALTER TABLE expenses ADD COLUMN IF NOT EXISTS transfer BOOLEAN NOT NULL DEFAULT FALSE;
                ALTER TABLE expenses ADD COLUMN IF NOT EXISTS counterparty TEXT;
                CREATE TABLE IF NOT EXISTS category_rules (
                    id SERIAL PRIMARY KEY,
                    pattern TEXT NOT NULL UNIQUE,
                    category TEXT NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                );
                CREATE TABLE IF NOT EXISTS budget_plan (category TEXT PRIMARY KEY, amount_uah INT NOT NULL);
                CREATE TABLE IF NOT EXISTS bot_kv (key TEXT PRIMARY KEY, value TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS statement_uploads (
                    id SERIAL PRIMARY KEY,
                    owner INT NOT NULL,
                    file_name TEXT NOT NULL,
                    content BYTEA NOT NULL,
                    status TEXT NOT NULL DEFAULT 'new',
                    note TEXT,
                    uploaded_at TIMESTAMPTZ NOT NULL DEFAULT now()
                );
                """.trimIndent()
            )
            val ps = conn.prepareStatement("INSERT INTO budget_plan (category, amount_uah) VALUES (?, ?) ON CONFLICT DO NOTHING")
            Categories.defaultPlans.forEach { (code, amount) ->
                ps.setString(1, code); ps.setInt(2, amount); ps.executeUpdate()
            }
        }
        println("Spending tables initialized.")
    } catch (e: Exception) {
        println("Spending tables init error: ${e.message}")
    }
}

private fun ResultSet.toExpense() = Expense(
    id = getInt("id"),
    source = getString("source"),
    owner = getInt("owner"),
    occurredAt = getTimestamp("occurred_at").toInstant(),
    amountKop = getLong("amount_kop"),
    description = getString("description") ?: "",
    mcc = getInt("mcc").let { if (wasNull()) null else it },
    category = getString("category"),
    transfer = getBoolean("transfer"),
    counterparty = getString("counterparty"),
)

private const val EXPENSE_COLUMNS = "id, source, owner, occurred_at, amount_kop, description, mcc, category, transfer, counterparty"

/** Повертає id нового запису або null, якщо така транзакція вже є. */
fun insertExpense(
    source: String, externalId: String?, owner: Int, account: String?,
    occurredAt: Instant, amountKop: Long, description: String, mcc: Int?,
    transfer: Boolean = false, counterparty: String? = null,
): Int? = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        """INSERT INTO expenses (source, external_id, owner, account, occurred_at, amount_kop, description, mcc, transfer, counterparty)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (source, external_id) DO NOTHING RETURNING id"""
    )
    ps.setString(1, source)
    ps.setString(2, externalId)
    ps.setInt(3, owner)
    ps.setString(4, account)
    ps.setTimestamp(5, Timestamp.from(occurredAt))
    ps.setLong(6, amountKop)
    ps.setString(7, description)
    if (mcc != null) ps.setInt(8, mcc) else ps.setNull(8, Types.INTEGER)
    ps.setBoolean(9, transfer)
    ps.setString(10, counterparty)
    val rs = ps.executeQuery()
    if (rs.next()) rs.getInt(1) else null
}

fun getExpense(id: Int): Expense? = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("SELECT $EXPENSE_COLUMNS FROM expenses WHERE id = ?")
    ps.setInt(1, id)
    val rs = ps.executeQuery()
    if (rs.next()) rs.toExpense() else null
}

fun setExpenseCategory(id: Int, category: String, source: String) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("UPDATE expenses SET category = ?, category_source = ? WHERE id = ?")
    ps.setString(1, category); ps.setString(2, source); ps.setInt(3, id)
    ps.executeUpdate()
}

fun markAsked(id: Int) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("UPDATE expenses SET asked = TRUE WHERE id = ?")
    ps.setInt(1, id)
    ps.executeUpdate()
}

fun pendingExpenses(limit: Int): List<Expense> = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("SELECT $EXPENSE_COLUMNS FROM expenses WHERE category IS NULL AND NOT ignored ORDER BY occurred_at LIMIT ?")
    ps.setInt(1, limit)
    val rs = ps.executeQuery()
    buildList { while (rs.next()) add(rs.toExpense()) }
}

fun pendingCount(): Int = getDatabaseConnection().use { conn ->
    val rs = conn.createStatement().executeQuery("SELECT COUNT(*) FROM expenses WHERE category IS NULL AND NOT ignored")
    if (rs.next()) rs.getInt(1) else 0
}

fun recentExpenses(from: Instant, to: Instant, limit: Int): List<Expense> = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        """SELECT $EXPENSE_COLUMNS FROM expenses WHERE occurred_at >= ? AND occurred_at < ? AND NOT ignored
           AND (category IS NULL OR NOT (category = ANY(?))) ORDER BY occurred_at DESC LIMIT ?"""
    )
    ps.setTimestamp(1, Timestamp.from(from)); ps.setTimestamp(2, Timestamp.from(to))
    ps.setArray(3, conn.createArrayOf("text", Categories.hiddenCodes.toTypedArray())); ps.setInt(4, limit)
    val rs = ps.executeQuery()
    buildList { while (rs.next()) add(rs.toExpense()) }
}

fun categoryTotals(from: Instant, to: Instant): List<CategoryTotal> = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        """SELECT category, owner, SUM(amount_kop) AS s, COUNT(*) AS c FROM expenses
           WHERE occurred_at >= ? AND occurred_at < ? AND NOT ignored GROUP BY category, owner"""
    )
    ps.setTimestamp(1, Timestamp.from(from)); ps.setTimestamp(2, Timestamp.from(to))
    val rs = ps.executeQuery()
    buildList { while (rs.next()) add(CategoryTotal(rs.getString("category"), rs.getInt("owner"), rs.getLong("s"), rs.getInt("c"))) }
}

/** Виключає з підрахунку вже імпортовані операції з цих рахунків (дані лишаються в базі). */
fun ignoreMonoAccounts(accounts: Collection<String>): Int {
    if (accounts.isEmpty()) return 0
    return getDatabaseConnection().use { conn ->
        val ps = conn.prepareStatement("UPDATE expenses SET ignored = TRUE WHERE source = 'mono' AND NOT ignored AND account = ANY(?)")
        ps.setArray(1, conn.createArrayOf("text", accounts.toTypedArray()))
        ps.executeUpdate()
    }
}

/** Суми за описами всередині категорії за період — щоб показати, які магазини стоять за «Інше» чи «Маркетплейси». */
fun descriptionTotals(category: String, from: Instant, to: Instant): List<Pair<String, Long>> = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        """SELECT description, SUM(amount_kop) AS s FROM expenses
           WHERE category = ? AND occurred_at >= ? AND occurred_at < ? AND NOT ignored GROUP BY description"""
    )
    ps.setString(1, category); ps.setTimestamp(2, Timestamp.from(from)); ps.setTimestamp(3, Timestamp.from(to))
    val rs = ps.executeQuery()
    buildList { while (rs.next()) add((rs.getString("description") ?: "") to rs.getLong("s")) }
}

/** Витрати, які визначив ШІ або які ще без категорії — кандидати на перегляд за новими підказками. */
fun expensesForHintRecheck(): List<Pair<Int, String>> = getDatabaseConnection().use { conn ->
    val rs = conn.createStatement().executeQuery(
        "SELECT id, description FROM expenses WHERE NOT ignored AND NOT transfer AND (category IS NULL OR category_source = 'ai')"
    )
    buildList { while (rs.next()) add(rs.getInt("id") to (rs.getString("description") ?: "")) }
}

/** Переносить уже імпортовані операції ПУМБ на особу 2 (нічого не видаляє). */
fun reassignPumbOwner(): Int = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("UPDATE expenses SET owner = ? WHERE source = 'pumb' AND owner <> ?")
    ps.setInt(1, PUMB_OWNER); ps.setInt(2, PUMB_OWNER)
    ps.executeUpdate()
}

// === ПРАВИЛА КАТЕГОРІЙ ===

fun getRules(): List<CategoryRule> = getDatabaseConnection().use { conn ->
    val rs = conn.createStatement().executeQuery("SELECT id, pattern, category FROM category_rules ORDER BY pattern")
    buildList { while (rs.next()) add(CategoryRule(rs.getInt("id"), rs.getString("pattern"), rs.getString("category"))) }
}

fun upsertRule(pattern: String, category: String) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        "INSERT INTO category_rules (pattern, category) VALUES (?, ?) ON CONFLICT (pattern) DO UPDATE SET category = EXCLUDED.category"
    )
    ps.setString(1, pattern); ps.setString(2, category)
    ps.executeUpdate()
}

fun deleteRule(id: Int) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("DELETE FROM category_rules WHERE id = ?")
    ps.setInt(1, id)
    ps.executeUpdate()
}

/** Застосовує нове правило до витрат, що ще чекають на категорію. Повертає кількість. */
fun applyRuleToPending(pattern: String, category: String): Int = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        "UPDATE expenses SET category = ?, category_source = 'rule' WHERE category IS NULL AND NOT ignored AND NOT transfer AND POSITION(? IN LOWER(description)) > 0"
    )
    ps.setString(1, category); ps.setString(2, pattern)
    ps.executeUpdate()
}

fun findRule(pattern: String): String? = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("SELECT category FROM category_rules WHERE pattern = ?")
    ps.setString(1, pattern)
    val rs = ps.executeQuery()
    if (rs.next()) rs.getString(1) else null
}

/** Застосовує правило отримувача до переказів, що чекають на категорію. */
fun applyRecipientRuleToPending(counterparty: String, category: String): Int = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        "UPDATE expenses SET category = ?, category_source = 'rule' WHERE category IS NULL AND NOT ignored AND transfer AND counterparty = ?"
    )
    ps.setString(1, category); ps.setString(2, counterparty)
    ps.executeUpdate()
}

/** Старі записи (до появи полів transfer/counterparty): позначаємо перекази. */
fun untaggedTransferCandidates(): List<Triple<Int, String, String>> = getDatabaseConnection().use { conn ->
    val rs = conn.createStatement().executeQuery(
        """SELECT id, source, description FROM expenses WHERE NOT transfer AND (
             (source = 'mono' AND mcc IN (${Categories.transferMcc.joinToString(",")}))
             OR (source = 'pumb' AND description LIKE 'Переказ%'))"""
    )
    buildList { while (rs.next()) add(Triple(rs.getInt("id"), rs.getString("source"), rs.getString("description") ?: "")) }
}

fun markTransfer(id: Int, counterparty: String?, resetCategory: Boolean) = getDatabaseConnection().use { conn ->
    val sql = if (resetCategory) {
        "UPDATE expenses SET transfer = TRUE, counterparty = ?, category = NULL, category_source = NULL WHERE id = ?"
    } else {
        "UPDATE expenses SET transfer = TRUE, counterparty = ? WHERE id = ?"
    }
    val ps = conn.prepareStatement(sql)
    ps.setString(1, counterparty); ps.setInt(2, id)
    ps.executeUpdate()
}

fun categorySourceOf(id: Int): String? = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("SELECT category_source FROM expenses WHERE id = ?")
    ps.setInt(1, id)
    val rs = ps.executeQuery()
    if (rs.next()) rs.getString(1) else null
}

// === ПЛАН І НАЛАШТУВАННЯ ===

fun getPlans(): Map<String, Int> = getDatabaseConnection().use { conn ->
    val rs = conn.createStatement().executeQuery("SELECT category, amount_uah FROM budget_plan")
    buildMap { while (rs.next()) put(rs.getString("category"), rs.getInt("amount_uah")) }
}

fun setPlan(category: String, amountUah: Int) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        "INSERT INTO budget_plan (category, amount_uah) VALUES (?, ?) ON CONFLICT (category) DO UPDATE SET amount_uah = EXCLUDED.amount_uah"
    )
    ps.setString(1, category); ps.setInt(2, amountUah)
    ps.executeUpdate()
}

fun kvGet(key: String): String? = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("SELECT value FROM bot_kv WHERE key = ?")
    ps.setString(1, key)
    val rs = ps.executeQuery()
    if (rs.next()) rs.getString(1) else null
}

fun kvSet(key: String, value: String) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("INSERT INTO bot_kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value")
    ps.setString(1, key); ps.setString(2, value)
    ps.executeUpdate()
}

/** Витрати з таким текстом в описі, категорію яких поставив не користувач (для перевірки за новою підказкою). */
fun autoCategorizedWith(text: String): List<Pair<Int, String>> = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement(
        """SELECT id, description FROM expenses WHERE NOT ignored AND NOT transfer
           AND POSITION(? IN LOWER(description)) > 0
           AND (category IS NULL OR category_source IN ('ai', 'mcc', 'hint'))"""
    )
    ps.setString(1, text)
    val rs = ps.executeQuery()
    buildList { while (rs.next()) add(rs.getInt("id") to (rs.getString("description") ?: "")) }
}

// === ЗАВАНТАЖЕНІ ВИПИСКИ ===

fun saveUpload(owner: Int, fileName: String, content: ByteArray): Int = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("INSERT INTO statement_uploads (owner, file_name, content) VALUES (?, ?, ?) RETURNING id")
    ps.setInt(1, owner); ps.setString(2, fileName); ps.setBytes(3, content)
    val rs = ps.executeQuery()
    rs.next(); rs.getInt(1)
}

fun setUploadStatus(id: Int, status: String, note: String?) = getDatabaseConnection().use { conn ->
    val ps = conn.prepareStatement("UPDATE statement_uploads SET status = ?, note = ? WHERE id = ?")
    ps.setString(1, status); ps.setString(2, note); ps.setInt(3, id)
    ps.executeUpdate()
}

fun uploadsToRetry(): List<StatementUpload> = getDatabaseConnection().use { conn ->
    val rs = conn.createStatement().executeQuery(
        "SELECT id, owner, file_name, content, status FROM statement_uploads WHERE status IN ('new', 'unsupported', 'error') ORDER BY id"
    )
    buildList {
        while (rs.next()) add(StatementUpload(rs.getInt("id"), rs.getInt("owner"), rs.getString("file_name"), rs.getBytes("content"), rs.getString("status")))
    }
}
