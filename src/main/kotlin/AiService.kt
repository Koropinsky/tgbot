import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

// === БЕЗПЕЧНА ФУНКЦІЯ ДЛЯ ЗАПИТІВ ДО ШІ З ПОШУКОМ ПОМИЛОК ===
fun fetchFromGemini(prompt: String, fallbackMessages: List<String>): String {
    val apiKey = System.getenv("GEMINI_API_KEY") ?: return fallbackMessages.random()
    val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent?key=$apiKey"

    // Використовуємо Gson для створення ідеального JSON, щоб ніякі лапки не ламали запит
    val jsonBody = JsonObject().apply {
        add("contents", JsonArray().apply {
            add(JsonObject().apply {
                add("parts", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("text", prompt)
                    })
                })
            })
        })
    }.toString()

    return try {
        val client = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofString())

        if (response.statusCode() != 200) {
            // Тепер бот скаже, ЯКА САМЕ помилка, замість того, щоб мовчати
            return "Помилка API ${response.statusCode()}: ${response.body()}"
        }

        JsonParser.parseString(response.body()).asJsonObject.getAsJsonArray("candidates")
            .get(0).asJsonObject
            .getAsJsonObject("content")
            .getAsJsonArray("parts")
            .get(0).asJsonObject
            .get("text").asString.trim()

    } catch (e: Exception) {
        "Внутрішня помилка: ${e.message}"
    }
}

// === ФУНКЦІЯ ІНТЕЛЕКТУАЛЬНОГО ДОДАВАННЯ/ОНОВЛЕННЯ З ШІ ===
fun addOrUpdateWatchedItemIntelligently(category: String, rawTitle: String, rating: Int): Boolean {
    val existingItems = getWatchedListWithRatings(category)
    if (existingItems.isEmpty()) {
        addWatchedItem(category, rawTitle, rating)
        return false
    }

    val listStr = existingItems.joinToString(", ") { it.first }
    val prompt = """
        Ось назва фільму/серіалу/аніме, яку ввів користувач: "$rawTitle".
        Ось список того, що вже є в базі: [$listStr].
        
        Чи є "$rawTitle" тим самим твором (враховуючи переклади, оригінальні назви або друкарські помилки), що й якийсь із списку?
        Якщо ТАК, напиши ТІЛЬКИ точну назву зі списку, з якою відбувся збіг.
        Якщо НІ, напиши слово "NEW".
        Не пиши жодних інших слів.
    """.trimIndent()
    
    val response = fetchFromGemini(prompt, listOf("NEW"))
    
    if (response.trim() == "NEW" || response.contains("Помилка API") || response.contains("Внутрішня помилка")) {
        addWatchedItem(category, rawTitle, rating)
        return false
    } else {
        val matchedTitle = response.trim()
        val exists = existingItems.any { it.first.equals(matchedTitle, ignoreCase = true) }
        if (exists) {
            updateWatchedItemRating(category, matchedTitle, rating)
            return true
        } else {
            addWatchedItem(category, rawTitle, rating)
            return false
        }
    }
}

// === ФУНКЦІЯ РОЗУМНИХ РЕКОМЕНДАЦІЙ З ОЦІНКАМИ ===
fun generateRecommendation(category: String): String {
    val watchedItems = getWatchedListWithRatings(category)

    // Формуємо контекст з оцінками
    val watchedContext = if (watchedItems.isNotEmpty()) {
        val listStr = watchedItems.joinToString(", ") { "${it.first} (${it.second}/5)" }
        "Ось що ми вже дивилися та наші оцінки (від 1 до 5): $listStr. " +
                "НІЯК НЕ РЕКОМЕНДУЙ ТЕ, ЩО МИ ВЖЕ ДИВИЛИСЯ! " +
                "Аналізуй оцінки: рекомендуй щось схоже за вайбом на те, що ми оцінили на 4 або 5, і уникай того, що схоже на наші оцінки 1-3."
    } else ""

    // Враховуємо ваші смаки в аніме за замовчуванням
    val extraAnimeContext = if (category == "anime") "Ми обожнюємо екшен і дарк-фентезі. 'Людина-бензопила', 'Магічна битва', 'Пекельний рай' та 'Аркейн' — це наші еталони на 5/5! " else ""

    val categoryContext = when (category) {
        "movie" -> "цікавий фільм"
        "series" -> "захоплюючий серіал"
        "anime" -> "аніме"
        else -> "фільм"
    }

    val prompt = "Порекомендуй один $categoryContext для вечірнього перегляду для пари. $extraAnimeContext $watchedContext " +
            "ВАЖЛИВО: Відповідь має складатися з двох частин. " +
            "На САМОМУ ПЕРШОМУ РЯДКУ напиши ТІЛЬКИ назву українською мовою (без слів 'Назва', без лапок, без зірочок). " +
            "Починаючи з другого рядка напиши короткий і захоплюючий опис без спойлерів українською мовою."

    return fetchFromGemini(prompt, listOf("Здається, я передивився всі бази! Спробуйте ще раз пізніше. 😅"))
}
