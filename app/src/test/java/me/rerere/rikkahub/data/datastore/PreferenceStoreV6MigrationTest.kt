package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.migration.migrateSubscriptionNames
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceStoreV6MigrationTest {
    @Test
    fun renamesOnlyOldSubscriptionDefaultsAndPreservesAllOtherFields() {
        val input = """[
            {"type":"chatgpt","id":"legacy","credential":{"accessToken":"test"},"models":[{"id":"model"}]},
            {"type":"chatgpt","name":"ChatGPT","enabled":false},
            {"type":"chatgpt","officialOAuth":true,"name":"ChatGPT (Official OAuth)","registrationClientId":"client","useResponsesWebSocket":true},
            {"type":"chatgpt","name":"Personal"},
            {"type":"chatgpt","officialOAuth":true,"name":"Work"},
            {"type":"openai","name":"ChatGPT"}
        ]"""
        val before = JsonInstant.parseToJsonElement(input) as JsonArray
        val result = migrateSubscriptionNames(input, "Codex 订阅", "ChatGPT 订阅")
        val after = JsonInstant.parseToJsonElement(result) as JsonArray
        val expected = JsonArray(before.mapIndexed { index, item ->
            when (index) {
                0, 1 -> JsonObject((item as JsonObject) + ("name" to JsonPrimitive("Codex 订阅")))
                2 -> JsonObject((item as JsonObject) + ("name" to JsonPrimitive("ChatGPT 订阅")))
                else -> item
            }
        })
        assertEquals(expected, after)
        assertEquals(result, migrateSubscriptionNames(result, "Codex 订阅", "ChatGPT 订阅"))
    }
}
