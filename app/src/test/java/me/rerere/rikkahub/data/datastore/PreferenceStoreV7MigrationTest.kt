package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV7Migration
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferenceStoreV7MigrationTest {
    @Test
    fun `legacy preference migrates to every assistant and is removed`() = runBlocking {
        val assistants = listOf(Assistant(name = "local"), Assistant(name = "online"))
        // Serialize the actual V6 shape, not the new fields with their defaults.
        val serialized = JsonInstant.parseToJsonElement(JsonInstant.encodeToString(assistants)) as JsonArray
        val legacy = JsonArray(serialized.map {
            JsonObject(it.jsonObject - setOf("enableAutoCompress", "autoCompressThreshold"))
        })
        val prefs = mutablePreferencesOf(
            SettingsStore.VERSION to 6,
            SettingsStore.ASSISTANTS to JsonInstant.encodeToString(legacy),
            SettingsStore.ENABLE_AUTO_COMPRESS to false,
            SettingsStore.AUTO_COMPRESS_THRESHOLD to 0.85f,
        )
        val migration = PreferenceStoreV7Migration()
        assertTrue(migration.shouldMigrate(prefs))
        val migrated = migration.migrate(prefs)
        assertFalse(migration.shouldMigrate(migrated))
        assertFalse(SettingsStore.ENABLE_AUTO_COMPRESS in migrated)
        assertFalse(SettingsStore.AUTO_COMPRESS_THRESHOLD in migrated)
        assertEquals(assistants.map { it.copy(enableAutoCompress = false, autoCompressThreshold = 0.85f) },
            migrated.toSettings().assistants)
    }

    @Test
    fun `legacy values apply to default assistants even when none are stored`() = runBlocking {
        val prefs = mutablePreferencesOf(SettingsStore.ENABLE_AUTO_COMPRESS to false)
        val migrated = PreferenceStoreV7Migration().migrate(prefs).toSettings()
        assertEquals(DEFAULT_ASSISTANTS.map { it.copy(enableAutoCompress = false) }, migrated.assistants)
    }

    @Test
    fun `old backup migration preserves explicit assistant overrides and is idempotent`() {
        val old = """{"enableAutoCompress":false,"autoCompressThreshold":0.9,"assistants":[{"name":"local","enableAutoCompress":true},{"name":"online","autoCompressThreshold":0.7}]}"""
        val json = SettingsJsonMigrator.migrate(old)
        val root = JsonInstant.parseToJsonElement(json) as JsonObject
        assertFalse("enableAutoCompress" in root)
        assertFalse("autoCompressThreshold" in root)
        val assistants = JsonInstant.decodeFromString<Settings>(json).assistants
        assertTrue(assistants[0].enableAutoCompress)
        assertEquals(0.9f, assistants[0].autoCompressThreshold)
        assertFalse(assistants[1].enableAutoCompress)
        assertEquals(0.7f, assistants[1].autoCompressThreshold)
        assertEquals(root, JsonInstant.parseToJsonElement(SettingsJsonMigrator.migrate(json)))
    }

    @Test
    fun `new defaults and independent settings survive normalization`() {
        val local = Assistant(autoCompressThreshold = 0.1f)
        val online = Assistant(enableAutoCompress = false, autoCompressThreshold = 1f)
        val normalized = Settings(assistants = listOf(local, online)).normalized().assistants
        assertTrue(normalized[0].enableAutoCompress)
        assertEquals(0.5f, normalized[0].autoCompressThreshold)
        assertFalse(normalized[1].enableAutoCompress)
        assertEquals(0.95f, normalized[1].autoCompressThreshold)
        assertEquals(0.8f, Assistant().autoCompressThreshold)
    }
}
