import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import com.github.kotlintelegrambot.bot
import com.github.kotlintelegrambot.dispatch

fun main() {
    // 1. Створення бота та реєстрація обробників подій Telegram
    val bot = bot {
        token = System.getenv("BOT_TOKEN") ?: "ТВІЙ_ТОКЕН"
        dispatch {
            setupBotHandlers()
            setupSpendingHandlers()
        }
    }

    // 2. HTTP-сервер: перевірка активності для хостингу + вебхук monobank
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    HttpServer.create(InetSocketAddress(port), 0).apply {
        createContext("/") { ex ->
            val res = "Bot is running!".toByteArray()
            ex.sendResponseHeaders(200, res.size.toLong())
            ex.responseBody.use { it.write(res) }
        }
        createContext("/mono/", monoWebhookHandler(bot))
        start()
    }

    // 3. Ініціалізація бази даних
    initDatabase()

    // 4. Трекер витрат: monobank, щотижневе нагадування
    startSpending(bot)

    // 5. Запуск пулінгу бота
    bot.startPolling()
}
