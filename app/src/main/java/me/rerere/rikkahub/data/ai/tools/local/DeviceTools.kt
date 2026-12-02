package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import android.content.Intent
import android.content.IntentFilter
import android.app.NotificationManager
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.provider.Settings
import android.telephony.TelephonyManager
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.roundToInt

/** Each device group exposes its full set of capabilities. */
internal fun buildDeviceTool(context: Context, control: Boolean): Tool {
    val kinds = if (control) listOf("volume", "brightness", "torch", "ringer", "dnd")
        else listOf("battery", "audio", "wifi", "mobile", "bluetooth", "location")
    return Tool(
        name = if (control) "device_control" else "device_info",
        description = if (control) "Read or change volume, brightness, ringer mode and Do Not Disturb; switch flashlight. Relative changes use delta instead of percent. On Android 15+, DND controls this app's rule only; other rules may remain active."
            else "Read battery, audio outputs, Wi-Fi, mobile network, Bluetooth status or device location. Location requires permission; check age/source before describing it as current.",
        parameters = {
            InputSchema.Obj(properties = buildJsonObject {
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { kinds.forEach { add(it) } })
                })
                if (control) {
                    put("percent", buildJsonObject {
                        put("type", "integer")
                        put("description", "Absolute 0-100; omit percent and delta to query")
                    })
                    put("delta", buildJsonObject {
                        put("type", "integer")
                        put("description", "Relative percentage points, -100 to 100")
                    })
                }
                if (control) put("stream", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { listOf("media", "ring", "notification", "alarm", "voice_call", "system").forEach { add(it) } })
                    put("description", "Default media; volume only")
                })
                if (control) put("on", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Required for torch; optional for dnd (omit to query)")
                })
                if (control) put("mode", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { listOf("normal", "vibrate", "silent").forEach { add(it) } })
                    put("description", "Ringer only; omit to query")
                })
            }, required = listOf("kind"))
        },
        execute = { args ->
            val result = try {
                val params = args.jsonObject
                val kind = params["kind"]?.jsonPrimitive?.contentOrNull
                require(kind in kinds) { "Unknown device capability" }
                val percent = params["percent"]?.jsonPrimitive?.intOrNull
                val delta = params["delta"]?.jsonPrimitive?.intOrNull
                require("percent" !in params || percent != null && percent in 0..100) { "percent must be an integer from 0 to 100" }
                require("delta" !in params || delta != null && delta in -100..100) { "delta must be an integer from -100 to 100" }
                require(percent == null || delta == null) { "Use percent or delta, not both" }
                require((percent == null && delta == null) || kind == "volume" || kind == "brightness") { "percent/delta only apply to volume or brightness" }
                require("stream" !in params || kind == "volume") { "stream only applies to volume" }
                require("on" !in params || kind == "torch" || kind == "dnd") { "on only applies to torch or dnd" }
                require("mode" !in params || kind == "ringer") { "mode only applies to ringer" }
                val on = params["on"]?.jsonPrimitive?.booleanOrNull
                require("on" !in params || on != null) { "on must be a boolean" }
                val mode = params["mode"]?.jsonPrimitive?.contentOrNull
                require("mode" !in params || mode in listOf("normal", "vibrate", "silent")) { "Invalid ringer mode" }
                if (kind == "location") {
                    deviceLocation(context)
                } else buildJsonObject {
                    when (kind) {
                        "volume" -> {
                            val am = context.getSystemService(AudioManager::class.java)
                            val stream = params["stream"]?.jsonPrimitive?.contentOrNull ?: "media"
                            val id = when (stream) {
                                "media" -> AudioManager.STREAM_MUSIC
                                "ring" -> AudioManager.STREAM_RING
                                "notification" -> AudioManager.STREAM_NOTIFICATION
                                "alarm" -> AudioManager.STREAM_ALARM
                                "voice_call" -> AudioManager.STREAM_VOICE_CALL
                                "system" -> AudioManager.STREAM_SYSTEM
                                else -> error("Unknown stream")
                            }
                            val max = am.getStreamMaxVolume(id)
                            val min = if (android.os.Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(id) else 0
                            if (percent != null || delta != null) {
                                if (stream in listOf("ring", "notification")) {
                                    check(context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted) { "Grant Do Not Disturb access in Android settings" }
                                }
                                am.setStreamVolume(id, deviceLevel(am.getStreamVolume(id), min, max, percent, delta), 0)
                            }
                            put("stream", stream)
                            put("percent", if (max > 0) (am.getStreamVolume(id) * 100f / max).roundToInt() else 0)
                        }
                        "brightness" -> {
                            val cr = context.contentResolver
                            if (percent != null || delta != null) {
                                check(Settings.System.canWrite(context)) { "Grant Modify system settings access in Android settings" }
                                val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
                                val target = deviceLevel(current, 1, 255, percent, delta)
                                check(Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
                                check(Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target))
                            }
                            put("percent", (Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) * 100f / 255).roundToInt())
                            put("automatic", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                        }
                        "torch" -> {
                            checkNotNull(on) { "on is required" }
                            val cm = context.getSystemService(CameraManager::class.java)
                            val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: error("No flashlight")
                            cm.setTorchMode(id, on)
                            put("on", on)
                        }
                        "ringer" -> {
                            val am = context.getSystemService(AudioManager::class.java)
                            if (mode != null) {
                                val target = when (mode) {
                                    "normal" -> AudioManager.RINGER_MODE_NORMAL
                                    "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                                    "silent" -> AudioManager.RINGER_MODE_SILENT
                                    else -> error("Invalid ringer mode")
                                }
                                if (target == AudioManager.RINGER_MODE_SILENT || am.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                                    check(context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted) {
                                        "Grant Do Not Disturb access in Android settings"
                                    }
                                }
                                am.ringerMode = target
                            }
                            put("mode", ringerModeName(am.ringerMode))
                        }
                        "dnd" -> {
                            val nm = context.getSystemService(NotificationManager::class.java)
                            if (on != null) {
                                check(nm.isNotificationPolicyAccessGranted) { "Grant Do Not Disturb access in Android settings" }
                                nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
                                put("status", "requested")
                                put("scope", if (Build.VERSION.SDK_INT >= 35) "app_rule" else "global")
                            }
                            put("effective_filter", when (nm.currentInterruptionFilter) {
                                NotificationManager.INTERRUPTION_FILTER_ALL -> "all"
                                NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
                                NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
                                NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
                                else -> "unknown"
                            })
                        }
                        "bluetooth" -> {
                            if (Build.VERSION.SDK_INT >= 31) {
                                check(hasDevicePermission(context, Manifest.permission.BLUETOOTH_CONNECT)) { "Grant Nearby devices permission in assistant tool settings" }
                            }
                            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                            put("supported", adapter != null)
                            if (adapter != null) put("enabled", adapter.isEnabled)
                        }
                        "battery" -> {
                            val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: error("Battery unavailable")
                            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                            if (level >= 0 && scale > 0) put("percent", level * 100 / scale)
                            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                            put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
                            put("temperature_c", i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
                        }
                        "audio" -> {
                            val am = context.getSystemService(AudioManager::class.java)
                            put("ringer_mode", ringerModeName(am.ringerMode))
                            put("outputs", buildJsonArray {
                                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { d -> add(buildJsonObject { put("name", d.productName.toString()); put("type", d.type) }) }
                            })
                        }
                        "wifi" -> {
                            val cm = context.getSystemService(ConnectivityManager::class.java)
                            put("connected", cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true })
                            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
                            put("enabled", wm.isWifiEnabled)
                            @Suppress("DEPRECATION")
                            val info = wm.connectionInfo
                            if (info.ssid != "<unknown ssid>") put("ssid", info.ssid)
                        }
                        "mobile" -> {
                            val cm = context.getSystemService(ConnectivityManager::class.java)
                            put("connected", cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true })
                            val tm = context.getSystemService(TelephonyManager::class.java)
                            put("operator", tm.networkOperatorName)
                            put("roaming", tm.isNetworkRoaming)
                        }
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
}

// A nonzero relative adjustment moves at least one hardware step, unless already at a limit.
internal fun deviceLevel(current: Int, min: Int, max: Int, percent: Int?, delta: Int?): Int {
    val target = when {
        percent != null -> (max * percent / 100f).roundToInt()
        delta != null -> {
            val steps = (max * delta / 100f).roundToInt()
            current + if (steps == 0 && delta != 0) { if (delta > 0) 1 else -1 } else steps
        }
        else -> current
    }
    return target.coerceIn(min, max)
}

internal fun hasDevicePermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun ringerModeName(mode: Int): String = when (mode) {
    AudioManager.RINGER_MODE_SILENT -> "silent"
    AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
    AudioManager.RINGER_MODE_NORMAL -> "normal"
    else -> "unknown"
}

private fun locationAgeSeconds(location: Location): Long =
    ((SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000_000L).coerceAtLeast(0)

@SuppressLint("MissingPermission")
private suspend fun deviceLocation(context: Context): JsonObject {
    val fine = hasDevicePermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
    check(fine || hasDevicePermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)) {
        "Grant location permission in assistant tool settings"
    }
    val manager = context.getSystemService(LocationManager::class.java)
    val enabled = manager.getProviders(true)
    val providers = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        .filter { it in enabled && (fine || it != LocationManager.GPS_PROVIDER) }
    check(providers.isNotEmpty()) { "No enabled location provider" }
    val cached = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
        .minByOrNull(::locationAgeSeconds)
    val fresh = if (cached != null && locationAgeSeconds(cached) <= 30) cached else
        if (Build.VERSION.SDK_INT >= 30) {
            withTimeoutOrNull(8_000L) {
                suspendCancellableCoroutine<Location?> { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    manager.getCurrentLocation(providers.first(), signal, ContextCompat.getMainExecutor(context)) { location ->
                        if (continuation.isActive) continuation.resume(location)
                    }
                }
            }
        } else null
    val location = fresh ?: cached ?: error("No location fix available")
    return buildJsonObject {
        put("latitude", location.latitude)
        put("longitude", location.longitude)
        if (location.hasAccuracy()) put("accuracy_m", location.accuracy)
        put("age_seconds", locationAgeSeconds(location))
        put("source", if (fresh != null && fresh !== cached) "current_request" else "cached")
        put("permission", if (fine) "precise" else "approximate")
    }
}
