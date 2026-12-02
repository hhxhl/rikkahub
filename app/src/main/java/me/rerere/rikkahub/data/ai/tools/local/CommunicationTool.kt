package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

private val communicationActions = listOf("lookup", "dial", "sms")
private const val MAX_CONTACT_MATCHES = 8

internal fun buildCommunicationTool(context: Context): Tool = Tool(
    name = "communication",
    description = "Find a contact by name, open dialer or compose SMS for a name/number. Never places calls or sends SMS automatically. Ask the user to choose if multiple contacts/numbers match; never guess. Contacts permission is required only for name lookup.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray { communicationActions.forEach { add(it) } })
            })
            put("target", buildJsonObject {
                put("type", "string")
                put("description", "Contact name or phone number; lookup uses name")
            })
            put("text", buildJsonObject {
                put("type", "string")
                put("description", "SMS draft body; sms only")
            })
        }, required = listOf("action", "target"))
    },
    execute = { args ->
        val result = try {
            val params = args.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull
            val target = params["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            require(action in communicationActions) { "Unknown communication action" }
            require(target.isNotBlank()) { "Contact name or number required" }
            require("text" !in params || action == "sms") { "text is only for SMS" }
            val number = if (action != "lookup") normalizeDialNumber(target) else null
            val matches = if (number == null) withContext(Dispatchers.IO) { findContacts(context, target) } else emptyList()
            if (action == "lookup" || (number == null && matches.size != 1)) {
                buildJsonObject {
                    put("status", when {
                        matches.isEmpty() -> "not_found"
                        action == "lookup" -> "found"
                        else -> "choose_contact"
                    })
                    put("matches", buildJsonArray {
                        matches.take(MAX_CONTACT_MATCHES).forEach { match ->
                            add(buildJsonObject { put("name", match.name); put("number", match.number) })
                        }
                    })
                    if (matches.size > MAX_CONTACT_MATCHES) put("more", true)
                }
            } else {
                val recipient = number ?: matches.single().number
                val intent = if (action == "dial") {
                    Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", recipient, null))
                } else {
                    Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", recipient, null)).apply {
                        params["text"]?.jsonPrimitive?.contentOrNull?.let { putExtra("sms_body", it) }
                    }
                }
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                buildJsonObject {
                    put("status", "requested")
                    put("action", if (action == "dial") "open_dialer" else "compose_sms")
                    put("number", recipient)
                    put("user_confirmation_required", true)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
        }
        listOf(UIMessagePart.Text(result.toString()))
    }
)

private data class ContactMatch(val name: String, val number: String)

// Do not interpret MMI/USSD codes, URIs, or arbitrary text as phone numbers.
internal fun normalizeDialNumber(raw: String): String? {
    val compact = raw.filterNot { it.isWhitespace() || it in "-()." }
    return compact.takeIf { Regex("\\+?[0-9]{1,32}").matches(it) }
}

@SuppressLint("MissingPermission")
private fun findContacts(context: Context, name: String): List<ContactMatch> {
    check(hasDevicePermission(context, Manifest.permission.READ_CONTACTS)) { "Grant Contacts permission in assistant tool settings" }
    val projection = arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER)
    fun query(selection: String, argument: String): List<ContactMatch> {
        val results = linkedSetOf<ContactMatch>()
        val cursor = context.contentResolver.query(Phone.CONTENT_URI, projection, selection, arrayOf(argument), null)
            ?: error("Contacts provider unavailable")
        cursor.use {
            while (it.moveToNext() && results.size <= MAX_CONTACT_MATCHES) {
                val displayName = it.getString(0).orEmpty()
                val number = normalizeDialNumber(it.getString(1).orEmpty()) ?: continue
                results.add(ContactMatch(displayName, number))
            }
        }
        return results.toList()
    }
    val exact = query(Phone.DISPLAY_NAME + " = ? COLLATE NOCASE", name)
    if (exact.isNotEmpty()) return exact
    val escaped = name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    return query(Phone.DISPLAY_NAME + " LIKE ? ESCAPE '\\'", "%$escaped%")
}
