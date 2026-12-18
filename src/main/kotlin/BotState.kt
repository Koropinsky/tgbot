import java.util.concurrent.ConcurrentHashMap

enum class BotState {
    NONE,
    ADDING_SHOPPING,
    ADDING_GOAL,
    ADDING_CALENDAR_EVENT,
    ADDING_WATCHED_TITLE
}

// Пам'ять для тимчасового збереження стану користувача (додавання покупок/цілей/завдань)
val userStates = mutableMapOf<Long, BotState>()

// Пам'ять для тимчасового збереження назви рекомендації перед тим, як поставити оцінку
val lastRecommendations = ConcurrentHashMap<Long, Pair<String, String>>()

// Пам'ять для збереження категорії при ручному додаванні переглянутого
val pendingWatchedCategory = ConcurrentHashMap<Long, String>()
