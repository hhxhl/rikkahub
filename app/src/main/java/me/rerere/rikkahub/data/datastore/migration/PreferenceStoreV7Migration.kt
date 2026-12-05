package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant

/** Transfer the old global policy once, preserving all existing assistant fields. */
class PreferenceStoreV7Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        (currentData[SettingsStore.VERSION] ?: 0) < 7

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        val enabled = prefs[SettingsStore.ENABLE_AUTO_COMPRESS]
        val threshold = prefs[SettingsStore.AUTO_COMPRESS_THRESHOLD]
        if (enabled != null || threshold != null) {
            val assistants = prefs[SettingsStore.ASSISTANTS]?.let {
                JsonInstant.parseToJsonElement(it) as JsonArray
            }
            prefs[SettingsStore.ASSISTANTS] = JsonInstant.encodeToString(
                migrateCompressionAssistants(assistants, JsonPrimitive(enabled ?: true), JsonPrimitive(threshold ?: 0.8f))
            )
        }
        prefs.remove(SettingsStore.ENABLE_AUTO_COMPRESS)
        prefs.remove(SettingsStore.AUTO_COMPRESS_THRESHOLD)
        prefs[SettingsStore.VERSION] = 7
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

/** Share the migration with old settings.json backups. Existing per-assistant values win. */
internal fun migrateGlobalCompression(root: MutableMap<String, JsonElement>) {
    if ("enableAutoCompress" !in root && "autoCompressThreshold" !in root) return
    root["assistants"] = migrateCompressionAssistants(
        root["assistants"] as? JsonArray,
        root["enableAutoCompress"] ?: JsonPrimitive(true),
        root["autoCompressThreshold"] ?: JsonPrimitive(0.8f),
    )
    root.remove("enableAutoCompress")
    root.remove("autoCompressThreshold")
}

private fun migrateCompressionAssistants(
    assistants: JsonArray?,
    enabled: JsonElement,
    threshold: JsonElement,
): JsonArray {
    val useDefaults = assistants.isNullOrEmpty()
    val existing = if (useDefaults) {
        JsonInstant.parseToJsonElement(JsonInstant.encodeToString(DEFAULT_ASSISTANTS)) as JsonArray
    } else {
        checkNotNull(assistants)
    }
    return JsonArray(existing.map { item ->
        val assistant = item as? JsonObject ?: return@map item
        JsonObject(
            assistant.toMutableMap().apply {
                // The default list is serialized by the new version and already
                // contains the new fields. It must inherit the old global values.
                if (useDefaults || "enableAutoCompress" !in this) put("enableAutoCompress", enabled)
                if (useDefaults || "autoCompressThreshold" !in this) put("autoCompressThreshold", threshold)
            }
        )
    })
}
