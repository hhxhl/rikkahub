package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

/** Rename only the old default names, without decoding or rewriting account credentials. */
class PreferenceStoreV6Migration(
    private val codexName: String,
    private val chatGPTName: String,
) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        (currentData[SettingsStore.VERSION] ?: 0) < 6

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        prefs[SettingsStore.PROVIDERS]?.let { json ->
            prefs[SettingsStore.PROVIDERS] = migrateSubscriptionNames(json, codexName, chatGPTName)
        }
        prefs[SettingsStore.VERSION] = 6
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

internal fun migrateSubscriptionNames(
    providersJson: String,
    codexName: String,
    chatGPTName: String,
): String = runCatching {
    val root = JsonInstant.parseToJsonElement(providersJson) as? JsonArray
        ?: return@runCatching providersJson
    val renamed = JsonArray(root.map { item ->
        val provider = item as? JsonObject ?: return@map item
        if (provider["type"]?.jsonPrimitiveOrNull?.contentOrNull != "chatgpt") return@map item
        val official = provider["officialOAuth"]?.jsonPrimitiveOrNull?.booleanOrNull == true
        val name = provider["name"]?.jsonPrimitiveOrNull?.contentOrNull ?: "ChatGPT"
        val newName = if (official) {
            if (name in setOf("ChatGPT", "ChatGPT (Official OAuth)", "ChatGPT（官方 OAuth）")) chatGPTName else null
        } else {
            if (name == "ChatGPT") codexName else null
        }
        if (newName == null) item else JsonObject(provider + ("name" to JsonPrimitive(newName)))
    })
    if (renamed == root) providersJson else JsonInstant.encodeToString(renamed)
}.getOrDefault(providersJson)
