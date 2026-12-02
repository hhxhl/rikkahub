package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class LocalToolOption {
    @Serializable
    @SerialName("javascript_engine")
    data object JavascriptEngine : LocalToolOption()

    @Serializable
    @SerialName("time_info")
    data object TimeInfo : LocalToolOption()

    @Serializable
    @SerialName("clipboard")
    data object Clipboard : LocalToolOption()

    @Serializable
    @SerialName("tts")
    data object Tts : LocalToolOption()

    @Serializable
    @SerialName("ask_user")
    data object AskUser : LocalToolOption()

    @Serializable
    @SerialName("screen_time")
    data object ScreenTime : LocalToolOption()

    @Serializable
    @SerialName("calendar")
    data object Calendar : LocalToolOption()

    @Serializable
    @SerialName("chart_display")
    data object ChartDisplay : LocalToolOption()

    @Serializable
    @SerialName("device_volume")
    data object DeviceVolume : LocalToolOption()

    @Serializable
    @SerialName("device_brightness")
    data object DeviceBrightness : LocalToolOption()

    @Serializable
    @SerialName("device_torch")
    data object DeviceTorch : LocalToolOption()

    @Serializable
    @SerialName("device_battery")
    data object DeviceBattery : LocalToolOption()

    @Serializable
    @SerialName("device_audio_info")
    data object DeviceAudioInfo : LocalToolOption()

    @Serializable
    @SerialName("device_wifi_info")
    data object DeviceWifiInfo : LocalToolOption()

    @Serializable
    @SerialName("device_telephony_info")
    data object DeviceTelephonyInfo : LocalToolOption()

    @Serializable
    @SerialName("device_info")
    data object DeviceInfo : LocalToolOption()

    @Serializable
    @SerialName("device_control")
    data object DeviceControl : LocalToolOption()

    @Serializable
    @SerialName("media_control")
    data object MediaControl : LocalToolOption()

    @Serializable
    @SerialName("phone_use")
    data object PhoneUse : LocalToolOption()
}

// Keep old serialized options readable. Legacy selections expose only the capabilities
// previously enabled; explicitly toggling the new group enables the entire group.
private val legacyInfo = linkedMapOf(
    LocalToolOption.DeviceBattery to "battery",
    LocalToolOption.DeviceAudioInfo to "audio",
    LocalToolOption.DeviceWifiInfo to "wifi",
    LocalToolOption.DeviceTelephonyInfo to "mobile",
)
private val legacyControl = linkedMapOf(
    LocalToolOption.DeviceVolume to "volume",
    LocalToolOption.DeviceBrightness to "brightness",
    LocalToolOption.DeviceTorch to "torch",
)

private fun legacyGroup(option: LocalToolOption): Map<LocalToolOption, String> = when (option) {
    LocalToolOption.DeviceInfo -> legacyInfo
    LocalToolOption.DeviceControl -> legacyControl
    else -> emptyMap()
}

internal fun deviceKinds(options: List<LocalToolOption>, group: LocalToolOption): List<String> =
    legacyGroup(group).filterKeys { group in options || it in options }.values.toList()

internal fun isLocalToolEnabled(options: List<LocalToolOption>, option: LocalToolOption): Boolean =
    option in options || deviceKinds(options, option).isNotEmpty()

internal fun isPartialDeviceGroup(options: List<LocalToolOption>, option: LocalToolOption): Boolean {
    val size = deviceKinds(options, option).size
    return size > 0 && size < legacyGroup(option).size
}

internal fun setLocalToolEnabled(
    options: List<LocalToolOption>, option: LocalToolOption, enabled: Boolean,
): List<LocalToolOption> {
    val remaining = options.filterNot { it == option || it in legacyGroup(option) }
    return if (enabled) remaining + option else remaining
}
