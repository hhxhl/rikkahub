package me.rerere.locallm.litert

import android.os.Build
import me.rerere.locallm.BuildConfig

/**
 * Immutable copy of the native ModelInfo backend metadata. The public UI does not
 * need the LiteRT-LM dependency or a live native metadata handle.
 */
data class LiteRtBackendProfile(
    val backends: List<String> = emptyList(),
    val npuBrand: String? = null,
    val socName: String? = null,
) {
    /**
     * The SDK reports [CPU, GPU] even for exports with no explicit backend constraint.
     * That result is ambiguous for legacy NPU exports, so allow an explicit NPU trial.
     * An empty list is also unknown, not proof that all backends are unsupported.
     */
    fun selectionIssue(backend: String, deviceNpuBrand: String? = currentNpuBrand()): String? {
        if (backends.isNotEmpty() && backend !in backends &&
            !(backend == "NPU" && backends == listOf("CPU", "GPU"))
        ) {
            return "模型不支持 $backend（原生报告：${backends.joinToString("/")}）"
        }
        if (backend == "NPU" && npuBrand != null && deviceNpuBrand != null &&
            npuBrand != deviceNpuBrand
        ) {
            return "模型的 NPU 目标为 $npuBrand${socName?.let { " ($it)" }.orEmpty()}，设备芯片为 $deviceNpuBrand"
        }
        return null
    }

    /** Preserve the previous media backend if supported, otherwise use native priority. */
    internal fun resolveMediaBackend(preferred: String, deviceNpuBrand: String? = currentNpuBrand()): String {
        if (backends.isEmpty()) {
            require(selectionIssue(preferred, deviceNpuBrand) == null) {
                selectionIssue(preferred, deviceNpuBrand).orEmpty()
            }
            return preferred
        }
        return (listOf(preferred) + backends).firstOrNull {
            it in backends && selectionIssue(it, deviceNpuBrand) == null
        } ?: error("模型没有可用的媒体推理后端（${backends.joinToString("/")}）")
    }
}

data class LiteRtModelHardware(
    val text: LiteRtBackendProfile = LiteRtBackendProfile(),
    val vision: LiteRtBackendProfile? = null,
    val audio: LiteRtBackendProfile? = null,
    val minRuntimeVersion: String? = null,
) {
    /** Do not override a saved user choice. This is only for an unconfigured chat model. */
    fun defaultTextBackend(): String = when {
        text.backends.isEmpty() || "GPU" in text.backends -> "GPU"
        "CPU" in text.backends -> "CPU"
        else -> text.backends.first()
    }

    fun runtimeVersionIssue(currentVersion: String = BuildConfig.LITERTLM_SDK_VERSION): String? {
        val required = minRuntimeVersion ?: return null
        val actualParts = stableVersion(currentVersion) ?: return null
        val requiredParts = stableVersion(required) ?: return null
        val difference = actualParts.zip(requiredParts).firstOrNull { (a, b) -> a != b }
        return if (difference != null && difference.first < difference.second) {
            "模型需要 LiteRT-LM $required 或更高版本（当前 $currentVersion）"
        } else null
    }

    fun textBackendIssue(backend: String): String? =
        runtimeVersionIssue() ?: text.selectionIssue(backend)

    internal fun requireTextBackend(backend: String) {
        textBackendIssue(backend)?.let { error(it) }
    }

    internal fun visionBackend(preferred: String): String =
        vision?.resolveMediaBackend(preferred) ?: preferred

    internal fun audioBackend(): String =
        audio?.resolveMediaBackend("CPU") ?: "CPU"
}

// Only compare unambiguous stable numeric versions. Unknown/custom/pre-release version
// strings must not cause false rejections of otherwise working models.
private fun stableVersion(version: String): List<Int>? {
    val match = Regex("""^v?(\d+)\.(\d+)\.(\d+)$""").matchEntire(version.trim()) ?: return null
    return match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
}

/**
 * The SOC manufacturer is not the phone manufacturer. Only identify known vendors;
 * unknown values (including old Android versions) must not block NPU trials.
 * Marketing names and codenames cannot safely be compared for exact SoC matching.
 */
internal fun identifyNpuBrand(manufacturer: String?): String? =
    when (manufacturer?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "google", "google tensor" -> "GOOGLE_TENSOR"
        "qualcomm", "qualcomm technologies", "qualcomm technologies, inc." -> "QUALCOMM"
        "mediatek", "mediatek inc." -> "MEDIATEK"
        "intel", "intel corporation" -> "INTEL"
        "samsung", "samsung electronics", "samsung electronics co., ltd." -> "SAMSUNG"
        else -> null
    }

private fun currentNpuBrand(): String? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) identifyNpuBrand(Build.SOC_MANUFACTURER) else null
