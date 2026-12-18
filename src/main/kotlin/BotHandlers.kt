import com.github.kotlintelegrambot.dispatcher.Dispatcher
import com.github.kotlintelegrambot.dispatcher.callbackQuery
import com.github.kotlintelegrambot.dispatcher.command
import com.github.kotlintelegrambot.dispatcher.text
import com.github.kotlintelegrambot.entities.*
import com.github.kotlintelegrambot.entities.keyboard.KeyboardButton
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

fun Dispatcher.setupBotHandlers() {
    command("start") {
        val chatId = message.chat.id
        saveChatId(chatId)
        userStates[chatId] = BotState.NONE
        val spendingAllowed = SpendingConfig.isAllowed(chatId)
        val keyboard = KeyboardReplyMarkup(
            keyboard = listOf(
                listOf(KeyboardButton("🛒 Список покупок"), KeyboardButton("🎯 Наші цілі")),
                listOf(KeyboardButton("📅 Календар подій"), KeyboardButton("🍿 Порекомендуй щось")),
                if (spendingAllowed) listOf(KeyboardButton("📋 Переглянуте"), KeyboardButton(SPENDING_BUTTON))
                else listOf(KeyboardButton("📋 Переглянуте"))
            ),
            resizeKeyboard = true
        )
        val welcome = """
            Привіт! Я ваш сімейний бот 👋

            📌 Що я вмію:
            🛒 *Список покупок* — натисни або пиши `+молоко` / `-молоко`
            🎯 *Наші цілі* — спільні довгострокові цілі (або `*назва`)
            📅 *Календар подій* — плануй важливі дати
            🍿 *Порекомендуй щось* — ШІ підбере фільм, серіал або аніме
            📋 *Переглянуте* — додай що дивились з оцінкою 1–5⭐
        """.trimIndent() + if (spendingAllowed) "\n" + """
            💰 *Витрати* — бюджет місяця, категорії, темп
            ✍️ `/spend 250 кава` — записати витрату вручну
            📌 `/plan` — обов'язкові платежі, `/budget` — ціль і стеля
            🧭 `/rules` — запам'ятані правила категорій
            📎 Виписку ПУМБ просто надішли файлом
        """.trimIndent() else ""
        bot.sendMessage(ChatId.fromId(chatId), welcome, parseMode = com.github.kotlintelegrambot.entities.ParseMode.MARKDOWN, replyMarkup = keyboard)
    }

    text {
        val chatId = message.chat.id
        val state = userStates[chatId] ?: BotState.NONE
        val safeText = text.trim()

        when {
            state == BotState.ADDING_SHOPPING -> {
                if (safeText.isNotEmpty()) {
                    addShoppingItem(safeText)
                    userStates[chatId] = BotState.NONE
                    bot.sendMessage(ChatId.fromId(chatId), "✅ `$safeText` додано!")
                    showShoppingList(bot, chatId)
                }
            }
            state == BotState.ADDING_GOAL -> {
                if (safeText.isNotEmpty()) {
                    addGoalItem(safeText)
                    userStates[chatId] = BotState.NONE
                    bot.sendMessage(ChatId.fromId(chatId), "🎯 Ціль `$safeText` записана!")
                    showGoalsList(bot, chatId)
                }
            }
            state == BotState.ADDING_WATCHED_TITLE -> {
                if (safeText.isNotEmpty()) {
                    val category = pendingWatchedCategory[chatId] ?: "movie"
                    lastRecommendations[chatId] = Pair(category, safeText)
                    pendingWatchedCategory.remove(chatId)
                    userStates[chatId] = BotState.NONE
                    val ratingKeyboard = InlineKeyboardMarkup.create(
                        listOf(listOf(
                            InlineKeyboardButton.CallbackData("1⭐", "rate_1"),
                            InlineKeyboardButton.CallbackData("2⭐", "rate_2"),
                            InlineKeyboardButton.CallbackData("3⭐", "rate_3"),
                            InlineKeyboardButton.CallbackData("4⭐", "rate_4"),
                            InlineKeyboardButton.CallbackData("5⭐", "rate_5")
                        ))
                    )
                    bot.sendMessage(ChatId.fromId(chatId), "Оцініть «$safeText» від 1 до 5:", replyMarkup = ratingKeyboard)
                }
            }
            state == BotState.ADDING_CALENDAR_EVENT -> {
                if (safeText.isNotEmpty()) {
                    val regex = Regex("""^(\d{2})\.(\d{2})\.(\d{4})\s+(.+)$""")
                    val match = regex.find(safeText)
                    if (match != null) {
                        val day = match.groupValues[1]
                        val month = match.groupValues[2]
                        val year = match.groupValues[3]
                        val eventText = match.groupValues[4].trim()

                        try {
                            val sqlDate = java.sql.Date.valueOf("$year-$month-$day")
                            addCalendarEvent(sqlDate, eventText)
                            userStates[chatId] = BotState.NONE
                            bot.sendMessage(ChatId.fromId(chatId), "✅ Подію «$eventText» заплановано на $day.$month.$year!")
                            showCalendarEvents(bot, chatId)
                        } catch (e: Exception) {
                            bot.sendMessage(ChatId.fromId(chatId), "❌ Невірна дата. Будь ласка, введіть дату у форматі `ДД.ММ.РРРР Текст` (наприклад, `25.05.2026 Вечеря`):")
                        }
                    } else {
                        bot.sendMessage(ChatId.fromId(chatId), "⚠️ Неправильний формат. Спробуйте ще раз у форматі `ДД.ММ.РРРР Текст` (наприклад, `25.05.2026 Вечеря`):")
                    }
                }
            }

            safeText == "🛒 Список покупок" -> showShoppingList(bot, chatId)
            safeText == "🎯 Наші цілі" -> showGoalsList(bot, chatId)
            safeText == "📅 Календар подій" -> showCalendarEvents(bot, chatId)

            safeText == "🍿 Порекомендуй щось" -> {
                val inlineKeyboard = InlineKeyboardMarkup.create(
                    listOf(
                        listOf(InlineKeyboardButton.CallbackData("🎬 Фільм", "rec_movie"), InlineKeyboardButton.CallbackData("📺 Серіал", "rec_series")),
                        listOf(InlineKeyboardButton.CallbackData("⛩️ Аніме", "rec_anime"))
                    )
                )
                bot.sendMessage(ChatId.fromId(chatId), "Що будемо дивитися?", replyMarkup = inlineKeyboard)
            }

            safeText == "📋 Переглянуте" -> {
                val inlineKeyboard = InlineKeyboardMarkup.create(
                    listOf(
                        listOf(
                            InlineKeyboardButton.CallbackData("🎬 Фільм", "manual_add_movie"),
                            InlineKeyboardButton.CallbackData("📺 Серіал", "manual_add_series"),
                            InlineKeyboardButton.CallbackData("⛩️ Аніме", "manual_add_anime")
                        )
                    )
                )
                bot.sendMessage(ChatId.fromId(chatId), "Що додаємо до переглянутого?", replyMarkup = inlineKeyboard)
            }
            safeText.startsWith("+") -> {
                val item = safeText.removePrefix("+").trim()
                if (item.isNotEmpty()) {
                    addShoppingItem(item)
                    bot.sendMessage(ChatId.fromId(chatId), "✅ `$item` додано до покупок!")
                }
            }
            safeText.startsWith("-") -> {
                val item = safeText.removePrefix("-").trim()
                if (item.isNotEmpty()) {
                    val deleted = deleteShoppingItemByName(item)
                    if (deleted) {
                        bot.sendMessage(ChatId.fromId(chatId), "✅ `$item` видалено зі списку покупок!")
                    } else {
                        bot.sendMessage(ChatId.fromId(chatId), "❓ Не знайдено покупку з назвою:\n`$item`")
                    }
                }
            }
            safeText.startsWith("*") -> {
                val goal = safeText.removePrefix("*").trim()
                if (goal.isNotEmpty()) {
                    addGoalItem(goal)
                    bot.sendMessage(ChatId.fromId(chatId), "🎯 `$goal` додано до цілей!")
                }
            }
        }
    }

    callbackQuery {
        val chatId = callbackQuery.message?.chat?.id ?: return@callbackQuery
        val messageId = callbackQuery.message?.messageId
        val data = callbackQuery.data

        when {
            // Покупки та Цілі
            data == "start_add_shop" -> {
                userStates[chatId] = BotState.ADDING_SHOPPING
                bot.sendMessage(ChatId.fromId(chatId), "📝 Напиши назву покупки:")
                bot.answerCallbackQuery(callbackQuery.id)
            }
            data == "start_add_goal" -> {
                userStates[chatId] = BotState.ADDING_GOAL
                bot.sendMessage(ChatId.fromId(chatId), "🚀 Напиши нову ціль:")
                bot.answerCallbackQuery(callbackQuery.id)
            }
            data.startsWith("del_shop_") -> {
                val id = data.removePrefix("del_shop_").toIntOrNull() ?: return@callbackQuery
                deleteShoppingItem(id)
                bot.answerCallbackQuery(callbackQuery.id, "Викреслено!")
                if (messageId != null) updateShoppingMessage(bot, chatId, messageId)
            }
            data.startsWith("del_goal_") -> {
                val id = data.removePrefix("del_goal_").toIntOrNull() ?: return@callbackQuery
                deleteGoalItem(id)
                bot.answerCallbackQuery(callbackQuery.id, "Вітаю з досягненням!")
                if (messageId != null) updateGoalsMessage(bot, chatId, messageId)
            }

            // Календар
            data == "start_add_calendar" -> {
                userStates[chatId] = BotState.ADDING_CALENDAR_EVENT
                bot.sendMessage(ChatId.fromId(chatId), "📝 Введіть дату та опис події у форматі `ДД.ММ.РРРР Текст` (наприклад, `25.05.2026 Вечеря`):")
                bot.answerCallbackQuery(callbackQuery.id)
            }
            data.startsWith("del_calendar_") -> {
                val id = data.removePrefix("del_calendar_").toIntOrNull() ?: return@callbackQuery
                deleteCalendarEvent(id)
                bot.answerCallbackQuery(callbackQuery.id, "Видалено з календаря!")
                if (messageId != null) updateCalendarMessage(bot, chatId, messageId)
            }

            // Ручне додавання переглянутого
            data == "manual_add_movie" || data == "manual_add_series" || data == "manual_add_anime" -> {
                val category = data.removePrefix("manual_add_")
                pendingWatchedCategory[chatId] = category
                userStates[chatId] = BotState.ADDING_WATCHED_TITLE
                val categoryName = when (category) {
                    "movie" -> "фільм"
                    "series" -> "серіал"
                    "anime" -> "аніме"
                    else -> "контент"
                }
                bot.sendMessage(ChatId.fromId(chatId), "📝 Введіть назву ($categoryName):")
                bot.answerCallbackQuery(callbackQuery.id)
            }

            // Рекомендації аніме/кіно
            data.startsWith("rec_") -> {
                val category = data.removePrefix("rec_")
                bot.answerCallbackQuery(callbackQuery.id, "Генерую підбірку...")

                CoroutineScope(Dispatchers.IO).launch {
                    val recommendation = generateRecommendation(category)

                    if (recommendation.startsWith("Помилка API") || recommendation.startsWith("Внутрішня помилка") || recommendation.contains("Здається, я передивився")) {
                        bot.sendMessage(ChatId.fromId(chatId), "🍿 $recommendation")
                    } else {
                        val title = recommendation.lines().firstOrNull()?.replace(Regex("[*\"_]"), "")?.trim() ?: "Невідомий тайтл"

                        lastRecommendations[chatId] = Pair(category, title)

                        val btn = InlineKeyboardMarkup.create(
                            listOf(listOf(InlineKeyboardButton.CallbackData("👀 Вже дивились", "mark_watched")))
                        )
                        bot.sendMessage(ChatId.fromId(chatId), "🍿 $recommendation", replyMarkup = btn)
                    }
                }
            }
            data == "mark_watched" -> {
                val rec = lastRecommendations[chatId]
                if (rec != null) {
                    bot.answerCallbackQuery(callbackQuery.id)
                    val ratingKeyboard = InlineKeyboardMarkup.create(
                        listOf(
                            listOf(
                                InlineKeyboardButton.CallbackData("1⭐", "rate_1"),
                                InlineKeyboardButton.CallbackData("2⭐", "rate_2"),
                                InlineKeyboardButton.CallbackData("3⭐", "rate_3"),
                                InlineKeyboardButton.CallbackData("4⭐", "rate_4"),
                                InlineKeyboardButton.CallbackData("5⭐", "rate_5")
                            )
                        )
                    )
                    if (messageId != null) {
                        bot.editMessageReplyMarkup(ChatId.fromId(chatId), messageId, replyMarkup = ratingKeyboard)
                        bot.sendMessage(ChatId.fromId(chatId), "Оцініть «${rec.second}» від 1 до 5:")
                    }
                } else {
                    bot.answerCallbackQuery(callbackQuery.id, "Час очікування минув.", showAlert = true)
                }
            }
            data.startsWith("rate_") -> {
                val rating = data.removePrefix("rate_").toIntOrNull() ?: 0
                val rec = lastRecommendations[chatId]

                if (rec != null) {
                    bot.answerCallbackQuery(callbackQuery.id, "⏳ Зберігаю...")
                    if (messageId != null) {
                        bot.editMessageReplyMarkup(ChatId.fromId(chatId), messageId, replyMarkup = null)
                    }
                    bot.sendMessage(ChatId.fromId(chatId), "⏳ Перевіряю базу та зберігаю оцінку $rating⭐ для «${rec.second}»...")

                    CoroutineScope(Dispatchers.IO).launch {
                        val isUpdated = addOrUpdateWatchedItemIntelligently(rec.first, rec.second, rating)
                        if (isUpdated) {
                            bot.sendMessage(ChatId.fromId(chatId), "✅ Оцінку для «${rec.second}» успішно оновлено на $rating⭐! ШІ врахує це.")
                        } else {
                            bot.sendMessage(ChatId.fromId(chatId), "✅ Збережено! Ви оцінили «${rec.second}» на $rating⭐. ШІ врахує це наступного разу!")
                        }
                    }
                    lastRecommendations.remove(chatId)
                } else {
                    bot.answerCallbackQuery(callbackQuery.id, "Помилка збереження.", showAlert = true)
                }
            }
        }
    }
}
