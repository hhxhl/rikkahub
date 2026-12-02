package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal fun parseAppLaunchTarget(args: JsonElement): String {
    val params = args as? JsonObject ?: error("Expected an object with target")
    require(params.keys == setOf("target")) { "Only target (app name or package) is accepted" }
    val value = params["target"] as? JsonPrimitive
    require(value != null && value.isString) { "App name or package must be a string" }
    return value.content.trim().also {
        require(it.isNotBlank()) { "App name or package required" }
    }
}

internal fun buildAppControlTool(context: Context): Tool = Tool(
    name = "app_control",
    description = "Open a visible Launcher app. Copy the requested app name verbatim. Use a known exact package only; on failure choose the intended candidate or ask. Never repeat failed arguments.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("target", buildJsonObject {
                put("type", "string")
                put("description", "App name exactly as written by user; do not translate. Exact known package also allowed; never invent one.")
            })
        }, required = listOf("target"))
    },
    execute = { args ->
        val result = try {
            val target = parseAppLaunchTarget(args)
            val packageName = resolveLaunchableApp(context, target)
            check(packageName !in PHONE_USE_BLOCKED_APPS) { "Open this app yourself" }
            val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                ?: error("App has no launch activity")
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            buildJsonObject {
                put("status", "requested")
                put("target", target)
                put("package", packageName)
            }
        } catch (e: AppLookupFailure) {
            e.result
        } catch (e: Exception) {
            buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
        }
        listOf(UIMessagePart.Text(result.toString()))
    }
)

private class AppLookupFailure(val result: JsonObject) : IllegalArgumentException()

internal data class AppLookupCandidate(
    val name: String,
    val applicationName: String,
    val packageName: String,
    val launchable: Boolean,
)

/** Exact package first, then exact Activity or Application label.
 * Keep blocked packages in ambiguity checks; the executor still rejects them.
 * Never use fuzzy matches for execution.
 */
internal fun exactAppPackages(target: String, apps: List<AppLookupCandidate>): List<String> {
    val query = target.trim()
    if (query.isEmpty()) return emptyList()
    val visible = apps.filter { it.launchable }
    if (visible.any { it.packageName == query }) return listOf(query)
    return visible.filter {
        it.name.equals(query, ignoreCase = true) ||
            it.applicationName.equals(query, ignoreCase = true)
    }.map { it.packageName }.distinct()
}

/** Suggestions only: never silently launch a fuzzy match or a disabled component. */
internal fun relatedAppCandidates(target: String, apps: List<AppLookupCandidate>): List<AppLookupCandidate> {
    val query = target.trim().lowercase(java.util.Locale.ROOT)
    if (query.isEmpty()) return emptyList()
    fun rank(app: AppLookupCandidate): Int? {
        val names = listOf(app.name, app.applicationName, app.packageName)
            .map { it.lowercase(java.util.Locale.ROOT) }.filter { it.isNotBlank() }
        return when {
            names.any { it == query } -> 0
            names.any { it.startsWith(query) || it.endsWith(".$query") } -> 1
            names.any { it.contains(query) || (it.length >= 2 && query.contains(it)) } -> 2
            else -> null
        }
    }
    return apps.filter { it.launchable && it.packageName !in PHONE_USE_BLOCKED_APPS }
        .mapNotNull { app -> rank(app)?.let { app to it } }
        .sortedWith(compareBy<Pair<AppLookupCandidate, Int>> { it.second }
            .thenBy { it.first.packageName }.thenBy { it.first.name })
        .map { it.first }.distinctBy { it.packageName }.take(5)
}

private fun resolveLaunchableApp(context: Context, target: String): String {
    val pm = context.packageManager
    // The ordinary enabled Launcher entry set is the visibility boundary, even for
    // exact package requests. Do not enumerate installed apps or disabled aliases.
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val apps = pm.queryIntentActivities(intent, 0).filter { info ->
        val activity = info.activityInfo
        activity.enabled && activity.exported && activity.applicationInfo.enabled &&
            pm.getLaunchIntentForPackage(activity.packageName) != null
    }
    // Match and suggest from exactly the same enabled Launcher result set.
    // A label lookup failure must not prevent a valid exact package match.
    fun candidate(info: ResolveInfo): AppLookupCandidate {
        val activity = info.activityInfo
        return AppLookupCandidate(
            name = runCatching { info.loadLabel(pm).toString() }.getOrDefault(""),
            applicationName = runCatching { pm.getApplicationLabel(activity.applicationInfo).toString() }.getOrDefault(""),
            packageName = activity.packageName,
            launchable = true,
        )
    }
    val visibleApps = apps.map(::candidate)
    val exact = exactAppPackages(target, visibleApps)
    if (exact.size == 1) return exact.single()
    val candidates = relatedAppCandidates(target, visibleApps)
    throw AppLookupFailure(buildJsonObject {
        put("error", if (exact.isEmpty()) "No matching launcher app found" else "Multiple apps match")
        put("code", if (exact.isEmpty()) "APP_NOT_FOUND" else "APP_AMBIGUOUS")
        put("target", target)
        put("candidates", buildJsonArray {
            candidates.forEach { app ->
                add(buildJsonObject {
                    put("name", app.name.ifBlank { app.applicationName }.ifBlank { app.packageName })
                    put("package", app.packageName)
                    put("launchable", app.launchable)
                })
            }
        })
        put("message", if (candidates.isNotEmpty()) {
            "Use intended candidate package or ask; never repeat failed target."
        } else {
            "Ask for exact app name or package; never repeat failed target."
        })
    })
}
