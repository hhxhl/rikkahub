package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

private val appActions = listOf("open_app", "settings", "map", "navigate", "camera", "video")
private val settingsActions = mapOf(
    "general" to Settings.ACTION_SETTINGS,
    "wifi" to Settings.ACTION_WIFI_SETTINGS,
    "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
    "mobile" to Settings.ACTION_WIRELESS_SETTINGS,
    "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
    "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
    "sound" to Settings.ACTION_SOUND_SETTINGS,
    "display" to Settings.ACTION_DISPLAY_SETTINGS,
    "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
    "dnd" to "android.settings.ZEN_MODE_SETTINGS",
    "apps" to Settings.ACTION_APPLICATION_SETTINGS,
)

internal fun buildAppControlTool(context: Context): Tool = Tool(
    name = "app_control",
    description = "Launch apps, Android settings, maps/navigation or camera. Use exact app name/package. Navigation uses a compatible map app; if unavailable, opens map search instead. Camera/video opens UI, does not capture.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray { appActions.forEach { add(it) } })
            })
            put("target", buildJsonObject {
                put("type", "string")
                put("description", "App name/package, map destination, or settings: general,wifi,bluetooth,mobile,airplane,location,sound,display,battery,dnd,apps; omit for camera/video")
            })
        }, required = listOf("action"))
    },
    execute = { args ->
        val result = try {
            val params = args.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull
            require(action in appActions) { "Unknown app action" }
            val target = params["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            var actualAction = action
            val intent = when (action) {
                "open_app" -> {
                    require(target.isNotBlank()) { "App name or package required" }
                    val packageName = resolveLaunchableApp(context, target)
                    check(packageName !in PHONE_USE_BLOCKED_APPS) { "Open this app yourself" }
                    context.packageManager.getLaunchIntentForPackage(packageName)
                        ?: error("App has no launch activity")
                }
                "settings" -> Intent(settingsActions[target.ifEmpty { "general" }] ?: error("Unknown settings page"))
                "map", "navigate" -> {
                    require(target.isNotBlank()) { "Destination required" }
                    val map = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(target)))
                    if (action == "navigate") {
                        val navigation = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(target)))
                        if (navigation.resolveActivity(context.packageManager) != null) navigation
                        else { actualAction = "map"; map }
                    } else map
                }
                "camera" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                "video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
                else -> error("Unknown app action")
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            var fallbackSettings = false
            try {
                context.startActivity(intent)
            } catch (e: android.content.ActivityNotFoundException) {
                if (action != "settings" || target != "dnd") throw e
                context.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                fallbackSettings = true
            }
            buildJsonObject {
                put("status", "requested")
                actualAction?.let { put("action", it) }
                if (actualAction != action) put("note", "Navigation unavailable; opened map search instead")
                if (fallbackSettings) put("note", "DND page unavailable; opened sound settings instead")
            }
        } catch (e: Exception) {
            buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
        }
        listOf(UIMessagePart.Text(result.toString()))
    }
)

private fun resolveLaunchableApp(context: Context, target: String): String {
    val pm = context.packageManager
    if (target.contains('.') && pm.getLaunchIntentForPackage(target) != null) return target
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
    val exact = apps.filter { it.loadLabel(pm).toString().equals(target, ignoreCase = true) }
        .map { it.activityInfo.packageName }.distinct()
    require(exact.size == 1) {
        if (exact.isEmpty()) "App not found; provide exact name or package"
        else "Multiple apps match; choose exact package: " + exact.take(8).joinToString()
    }
    return exact.single()
}
