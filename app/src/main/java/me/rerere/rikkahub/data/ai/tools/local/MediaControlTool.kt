package me.rerere.rikkahub.data.ai.tools.local

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal fun buildMediaControlTool(context: Context, defaultMusicApp: String): Tool = Tool(
    name = "media_control",
    description = "Control external media: play, pause, next, previous. Play with query/app searches a music app; other actions target current system media. Results are requests, not confirmed playback.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray { listOf("play", "pause", "next", "previous").forEach { add(it) } })
            })
            put("query", buildJsonObject {
                put("type", "string")
                put("description", "Song/artist; play only")
            })
            put("app", buildJsonObject {
                put("type", "string")
                put("description", "App label or package; play only; defaults to configured app")
            })
        }, required = listOf("action"))
    },
    execute = { args ->
        val result = try {
            val params = args.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull
            val query = params["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val explicitApp = params["app"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            require(action == "play" || (query.isEmpty() && explicitApp.isEmpty())) { "query and app are supported only for play" }
            val requestedApp = if (action == "play") explicitApp.ifEmpty { defaultMusicApp.trim() } else ""
            val key = when (action) {
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> error("Unknown media action")
            }
            if (action == "play" && (query.isNotEmpty() || requestedApp.isNotEmpty())) {
                val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                    .putExtra(SearchManager.QUERY, query)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val target = requestedApp.takeIf { it.isNotEmpty() }?.let { resolveMusicApp(context, it) }
                target?.let { intent.setPackage(it) }
                check(intent.resolveActivity(context.packageManager) != null) {
                    "No compatible music search/play activity; use the music app directly"
                }
                context.startActivity(intent)
                buildJsonObject {
                    put("status", "requested")
                    put("action", action)
                    target?.let { put("app", it) }
                    put("query", query)
                }
            } else {
                val audio = context.getSystemService(AudioManager::class.java)
                val now = SystemClock.uptimeMillis()
                audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0))
                audio.dispatchMediaKeyEvent(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, key, 0))
                buildJsonObject {
                    put("status", "requested")
                    put("action", action)
                }
            }
        } catch (e: Exception) {
            buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
        }
        listOf(UIMessagePart.Text(result.toString()))
    }
)

private fun resolveMusicApp(context: Context, requested: String): String {
    val pm = context.packageManager
    // Package names also work for apps without a launcher activity.
    if (requested.contains('.') && runCatching { pm.getApplicationInfo(requested, 0) }.isSuccess) return requested
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val matches = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
        .filter { it.loadLabel(pm).toString().equals(requested, ignoreCase = true) }
        .map { it.activityInfo.packageName }
        .distinct()
    require(matches.size == 1) { "Music app not found or ambiguous; specify its exact package name" }
    return matches.single()
}
