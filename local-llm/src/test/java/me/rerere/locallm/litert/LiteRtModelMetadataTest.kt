package me.rerere.locallm.litert

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import org.junit.Assert.assertEquals
import org.junit.Test

class LiteRtModelMetadataTest {

    @Test
    fun `Gemma-4-E2B-it derives multimodal + thinking + tool (Gallery-parity)`() {
        val caps = LiteRtModelMetadata.deriveCapabilities("gemma-4-E2B-it.litertlm")
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            caps.inputModalities,
        )
        assertEquals(
            setOf(ModelAbility.TOOL, ModelAbility.REASONING),
            caps.abilities.toSet(),
        )
    }

    @Test
    fun `Gemma-4-E4B-it derives multimodal + thinking + tool (Gallery-parity)`() {
        val caps = LiteRtModelMetadata.deriveCapabilities("gemma-4-E4B-it.litertlm")
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            caps.inputModalities,
        )
        assertEquals(
            setOf(ModelAbility.TOOL, ModelAbility.REASONING),
            caps.abilities.toSet(),
        )
    }

    @Test
    fun `Qwen2_5-1_5B-Instruct derives text + tool only`() {
        val caps = LiteRtModelMetadata.deriveCapabilities(
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        )
        assertEquals(listOf(Modality.TEXT), caps.inputModalities)
        assertEquals(listOf(ModelAbility.TOOL), caps.abilities)
    }

    @Test
    fun `Qwen3 derives text + thinking + tool`() {
        val caps = LiteRtModelMetadata.deriveCapabilities("qwen3_4b_mixed_int4.litertlm")
        assertEquals(listOf(Modality.TEXT), caps.inputModalities)
        assertEquals(
            setOf(ModelAbility.TOOL, ModelAbility.REASONING),
            caps.abilities.toSet(),
        )
    }

    @Test
    fun `Phi-4-mini derives text + tool only`() {
        val caps = LiteRtModelMetadata.deriveCapabilities(
            "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        )
        assertEquals(listOf(Modality.TEXT), caps.inputModalities)
        assertEquals(listOf(ModelAbility.TOOL), caps.abilities)
    }

    @Test
    fun `unknown HF-URL-pasted model does not advertise unverified tools`() {
        val caps = LiteRtModelMetadata.deriveCapabilities("some-random-model-i-pasted.litertlm")
        assertEquals(listOf(Modality.TEXT), caps.inputModalities)
        assertEquals(emptyList<ModelAbility>(), caps.abilities)
    }

    @Test
    fun `SDK capability and known legacy Qwen exports permit tools`() {
        assertEquals(true, LiteRtModelMetadata.canDeclareTools("unknown.litertlm", true))
        assertEquals(false, LiteRtModelMetadata.canDeclareTools("unknown.litertlm", false))
        assertEquals(true, LiteRtModelMetadata.canDeclareTools("Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm", false))
        assertEquals(true, LiteRtModelMetadata.canDeclareTools("Qwen3.5-0.8B_mixed48_h1024.litertlm", false))
        assertEquals(false, LiteRtModelMetadata.canDeclareTools("Qwen3-unknown-renamed.litertlm", false))
    }

    @Test
    fun `LFM v0200 exact export permits tools without SDK flag`() {
        val name = "LFM2.5-1.2B-Instruct_int4_v0200.litertlm"
        assertEquals(true, LiteRtModelMetadata.canDeclareTools(name, false))
        assertEquals(true, LiteRtModelMetadata.canDeclareTools(name, null))
        assertEquals(listOf(ModelAbility.TOOL), LiteRtModelMetadata.deriveCapabilities(name).abilities)
        assertEquals(false, LiteRtModelMetadata.canDeclareTools("LFM2.5-1.2B-Instruct_int4.litertlm", false))
    }

    @Test
    fun `SDK encoder metadata overrides catalog guesses but missing fields retain compatibility`() {
        val base = LiteRtModelDefaults.forModelFile("gemma-4-E2B-it.litertlm")
        val info = LiteRtModelMetadata.FileInfo(4096, false, false, false, false, 0, Double.NaN, Double.NaN)
        val actual = LiteRtModelMetadata.applyNativeInfo(base, info)
        assertEquals(false, actual.supportsImage)
        assertEquals(false, actual.supportsAudio)
        assertEquals(null, actual.visionAccelerator)
        val missing = LiteRtModelMetadata.applyNativeInfo(base, info.copy(vision = null, audio = null))
        assertEquals(true, missing.supportsImage)
        assertEquals(true, missing.supportsAudio)
    }

    @Test
    fun `native metadata cache reuses a file fingerprint and retries failures`() {
        val file = java.io.File.createTempFile("litert-metadata", ".litertlm")
        try {
            file.writeText("model")
            var reads = 0
            val info = LiteRtModelMetadata.FileInfo(4096, false, false, false, false, 0, Double.NaN, Double.NaN,
                dynamicContext = true, speculativeDecoding = true)
            val cache = LiteRtModelMetadata.FileInfoCache {
                reads++
                if (reads == 1) null else info
            }
            assertEquals(null, cache.inspect(file))
            assertEquals(info, cache.inspect(file))
            assertEquals(info, cache.inspect(file))
            assertEquals(2, reads)
            file.appendText("changed")
            assertEquals(info, cache.inspect(file))
            assertEquals(3, reads)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `merge preserves user-set abilities and modalities, only adds catalog ones`() {
        val current = LiteRtModelMetadata.Capabilities(
            inputModalities = listOf(Modality.TEXT),
            abilities = emptyList(),
        )
        val target = LiteRtModelMetadata.Capabilities(
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        val merged = LiteRtModelMetadata.mergeAdditive(current, target)
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            merged.inputModalities,
        )
        assertEquals(
            setOf(ModelAbility.TOOL, ModelAbility.REASONING),
            merged.abilities.toSet(),
        )
    }

    @Test
    fun `merge does NOT remove abilities the user kept`() {
        val current = LiteRtModelMetadata.Capabilities(
            inputModalities = listOf(Modality.TEXT),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        val target = LiteRtModelMetadata.Capabilities(
            inputModalities = listOf(Modality.TEXT),
            abilities = listOf(ModelAbility.TOOL),
        )
        val merged = LiteRtModelMetadata.mergeAdditive(current, target)
        assertEquals(
            setOf(ModelAbility.TOOL, ModelAbility.REASONING),
            merged.abilities.toSet(),
        )
    }

    @Test
    fun `model default retains GPU whenever native metadata allows it`() {
        assertEquals("GPU", LiteRtModelHardware().defaultTextBackend())
        assertEquals("GPU", LiteRtModelHardware(text = LiteRtBackendProfile(listOf("CPU", "GPU"))).defaultTextBackend())
        assertEquals("CPU", LiteRtModelHardware(text = LiteRtBackendProfile(listOf("CPU"))).defaultTextBackend())
        assertEquals("NPU", LiteRtModelHardware(text = LiteRtBackendProfile(listOf("NPU"))).defaultTextBackend())
    }

    @Test
    fun `backend metadata rejects definite conflicts but preserves legacy trials`() {
        assertEquals(null, LiteRtBackendProfile().selectionIssue("NPU", "GOOGLE_TENSOR"))
        // The SDK's default CPU/GPU list can mean no explicit backend constraint.
        assertEquals(null, LiteRtBackendProfile(listOf("CPU", "GPU")).selectionIssue("NPU", "GOOGLE_TENSOR"))
        val npuOnly = LiteRtBackendProfile(listOf("NPU"), "QUALCOMM", "SM8650")
        assertEquals(true, npuOnly.selectionIssue("GPU", null) != null)
        assertEquals(true, npuOnly.selectionIssue("NPU", "GOOGLE_TENSOR") != null)
        assertEquals(null, npuOnly.selectionIssue("NPU", "QUALCOMM"))
        assertEquals(null, npuOnly.selectionIssue("NPU", null))
        assertEquals("GOOGLE_TENSOR", identifyNpuBrand("Google"))
        assertEquals(null, identifyNpuBrand("unknown"))
    }

    @Test
    fun `minimum runtime versions compare numerically and tolerate unknown metadata`() {
        val hardware = LiteRtModelHardware(minRuntimeVersion = "0.21.0")
        assertEquals(null, hardware.runtimeVersionIssue("0.21.0"))
        assertEquals(null, hardware.runtimeVersionIssue("0.100.0"))
        assertEquals(true, hardware.runtimeVersionIssue("0.9.0") != null)
        assertEquals(true, hardware.runtimeVersionIssue("0.20.9") != null)
        assertEquals(null, hardware.runtimeVersionIssue("0.21.0-dev"))
        assertEquals(null, LiteRtModelHardware().runtimeVersionIssue("0.21.0"))
        assertEquals(null, LiteRtModelHardware(minRuntimeVersion = "unknown").runtimeVersionIssue("0.21.0"))
    }

    @Test
    fun `media backend retains working preference or uses native supported priority`() {
        val dual = LiteRtBackendProfile(listOf("CPU", "GPU"))
        assertEquals("GPU", dual.resolveMediaBackend("GPU", null))
        assertEquals("CPU", dual.resolveMediaBackend("CPU", null))
        assertEquals("CPU", LiteRtBackendProfile(listOf("CPU")).resolveMediaBackend("GPU", null))
        assertEquals("GPU", LiteRtBackendProfile(listOf("GPU")).resolveMediaBackend("CPU", null))
        assertEquals("GPU", LiteRtBackendProfile(listOf("NPU", "GPU"), "QUALCOMM").resolveMediaBackend("CPU", "GOOGLE_TENSOR"))
        assertEquals("CPU", LiteRtBackendProfile().resolveMediaBackend("CPU", null))
    }

    @Test
    fun `metadata cache retains bounded scalar snapshots of different files`() {
        val files = List(2) { java.io.File.createTempFile("litert-hardware", ".litertlm") }
        try {
            val info = LiteRtModelMetadata.FileInfo(4096, false, false, false, false, 0, Double.NaN, Double.NaN)
            var reads = 0
            val cache = LiteRtModelMetadata.FileInfoCache { reads++; info }
            files.forEach { cache.inspect(it) }
            files.forEach { cache.inspect(it) }
            assertEquals(2, reads)
            files.first().appendText("replacement")
            cache.inspect(files.first())
            cache.inspect(files.last())
            assertEquals(3, reads)
        } finally {
            files.forEach { it.delete() }
        }
    }
}
