package me.rerere.locallm.litert

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.Modality as NativeModality
import com.google.ai.edge.litertlm.NpuBrand
import com.google.ai.edge.litertlm.ExperimentalApi
import java.io.File

/**
 * Derives `Model.inputModalities` + `Model.abilities` for a LiteRT model file from the
 * curated [LiteRtModelDefaults] config. Mirrors how cloud models populate the same fields
 * via `ModelRegistry.MODEL_INPUT_MODALITIES` / `MODEL_ABILITIES` — but driven by the
 * LiteRT catalog instead of the cloud model definitions.
 *
 * For unknown files (HF-URL-pasted models that aren't in our catalog), falls back to the
 * safest assumption: TEXT-only input and no unverified tool ability.
 */
object LiteRtModelMetadata {

    // Native metadata may omit capabilities in legacy exports. Keep curated defaults
    // for those files rather than disabling features that already work.
    internal data class FileInfo(
        val ceiling: Int?,
        val vision: Boolean?,
        val audio: Boolean?,
        val thinking: Boolean?,
        val tools: Boolean?,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
        val dynamicContext: Boolean? = null,
        val speculativeDecoding: Boolean? = null,
        val hardware: LiteRtModelHardware? = null,
        val embedding: Boolean = false,
        val embeddingContext: Int? = null,
    )

    // Keep only scalar metadata, never a native ModelInfo handle. Serialize concurrent
    // preload/request reads and invalidate on file replacement, just like EngineKey.
    internal class FileInfoCache(private val read: (String) -> FileInfo?) {
        private data class Key(val path: String, val size: Long, val modified: Long)
        // A few installed models may be inspected together by the settings page.
        // Bound the cache to scalar snapshots; never retain the model or native handle.
        private val cached = LinkedHashMap<Key, FileInfo>(8, 0.75f, true)

        private fun key(file: File) = Key(file.absolutePath, file.length(), file.lastModified())

        @Synchronized
        fun inspect(file: File): FileInfo? {
            val before = key(file)
            cached[before]?.let { return it }
            cached.keys.removeAll { it.path == before.path }
            val info = read(before.path)
            // Do not return or cache metadata from a concurrently replaced file.
            if (key(file) != before) return null
            if (info != null) {
                cached[before] = info
                if (cached.size > 8) cached.remove(cached.keys.first())
            }
            return info
        }
    }

    private val fileInfoCache = FileInfoCache(::readFileInfo)

    internal fun inspect(file: File): FileInfo? = fileInfoCache.inspect(file)

    /** Read the same cached snapshot used by inference; call from an IO coroutine. */
    fun hardwareInfo(file: File): LiteRtModelHardware? = inspect(file)?.hardware

    @OptIn(ExperimentalApi::class)
    private fun readBackendProfile(model: ModelInfo, modality: NativeModality): LiteRtBackendProfile =
        LiteRtBackendProfile(
            backends = runCatching { model.supportedBackends(modality).map { it.name } }.getOrDefault(emptyList()),
            npuBrand = runCatching { model.npuBrand(modality).takeUnless { it == NpuBrand.UNKNOWN }?.name }.getOrNull(),
            socName = runCatching { model.socName(modality) }.getOrNull()?.takeIf { it.isNotBlank() },
        )

    @OptIn(ExperimentalApi::class)
    private fun readFileInfo(path: String): FileInfo? =
        runCatching {
            ModelInfo.from(path).use { model ->
                if (model !is ModelInfo.Llm && model !is ModelInfo.Embedding) return@use null
                val llm = model as? ModelInfo.Llm
                // An unavailable field must not discard all other successfully read metadata.
                val modalities = runCatching { model.inputModalities() }.getOrNull()
                val sampler = llm?.let { runCatching { it.defaultSamplerParams() }.getOrNull() }
                val context = runCatching { model.maxContextTokens() }.getOrNull()
                FileInfo(
                    ceiling = context?.takeIf { it in 128..(1 shl 20) },
                    vision = modalities?.vision,
                    audio = modalities?.audio,
                    thinking = llm?.let { runCatching { it.supportsThinking() }.getOrNull() },
                    tools = llm?.let { runCatching { it.supportsFunctionCalling() }.getOrNull() },
                    topK = sampler?.topK ?: 0,
                    topP = sampler?.topP?.toDouble() ?: Double.NaN,
                    temperature = sampler?.temperature?.toDouble() ?: Double.NaN,
                    dynamicContext = runCatching { model.isDynamicContext() }.getOrNull(),
                    speculativeDecoding = llm?.let { runCatching { it.hasSpeculativeDecodingSupport() }.getOrNull() },
                    hardware = LiteRtModelHardware(
                        text = readBackendProfile(model, NativeModality.TEXT),
                        vision = if (modalities?.vision == true) readBackendProfile(model, NativeModality.VISION) else null,
                        audio = if (modalities?.audio == true) readBackendProfile(model, NativeModality.AUDIO) else null,
                        minRuntimeVersion = runCatching { model.minRuntimeVersion() }.getOrNull()?.takeIf { it.isNotBlank() },
                    ),
                    embedding = model is ModelInfo.Embedding,
                    embeddingContext = context?.takeIf { it > 0 && model is ModelInfo.Embedding },
                )
            }
        }.getOrNull()

    @OptIn(ExperimentalApi::class)
    internal fun supportsSpeculativeDecoding(file: File): Boolean =
        inspect(file)?.speculativeDecoding ?: runCatching {
            // Preserve the previous direct probe as a fallback for incomplete metadata.
            ModelInfo.from(file.absolutePath).use { info ->
                (info as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport() == true
            }
        }.getOrDefault(false)

    internal fun runtimeConfig(file: File, modelId: String): LiteRtModelConfig {
        val base = LiteRtModelDefaults.forModelFile(modelId)
        return applyNativeInfo(base, inspect(file))
    }

    internal fun applyNativeInfo(base: LiteRtModelConfig, info: FileInfo?): LiteRtModelConfig {
        if (info == null) return base
        // The SDK inspects actual encoder sections for media support, not the name.
        val vision = info.vision ?: base.supportsImage
        val hasSampler = info.topK > 0 && info.topP in 0.0..1.0 && info.temperature.isFinite() && info.temperature >= 0.0
        return base.copy(
            supportsImage = vision,
            visionAccelerator = if (vision) base.visionAccelerator ?: "gpu" else null,
            supportsAudio = info.audio ?: base.supportsAudio,
            // Older exports can omit the proto thinking flag. Retain explicit catalog defaults.
            supportsThinking = info.thinking == true || base.supportsThinking,
            topK = if (hasSampler) info.topK else base.topK,
            topP = if (hasSampler) info.topP else base.topP,
            temperature = if (hasSampler) info.temperature else base.temperature,
        )
    }

    fun modelForFile(file: File, modelId: String = file.name): Model {
        val info = inspect(file)
        if (info?.embedding == true) {
            return Model(
                modelId = modelId,
                displayName = LiteRtCatalog.displayNameFor(modelId),
                type = ModelType.EMBEDDING,
                outputModalities = emptyList(),
                contextLength = info.embeddingContext ?: 0,
            )
        }
        val config = runtimeConfig(file, modelId)
        val modalities = if (config.supportsImage) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT)
        val abilities = buildList {
            if (canDeclareTools(modelId, info?.tools)) add(ModelAbility.TOOL)
            if (config.supportsThinking) add(ModelAbility.REASONING)
        }
        return Model(modelId = modelId, displayName = LiteRtCatalog.displayNameFor(modelId),
            inputModalities = modalities, abilities = abilities,
            contextLength = (LiteRtModelFile.resolveContextCeiling(file, modelId, config) ?: config.maxTokens).coerceAtMost(32768))
    }

    // The proto boolean does not distinguish an omitted legacy flag from false.
    // Permit only explicitly known working exports, not an entire filename family.
    private val legacyToolExports = setOf(
        "qwen3-0.6b_dynamic_wi4b32_afp32.litertlm",
        "qwen3-0.6b_ekv1280.litertlm",
        "qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm",
        "qwen3.5-0.8b_mixed48_h1024.litertlm",
        "lfm2.5-1.2b-instruct_int4_v0200.litertlm",
    )

    internal fun canDeclareTools(modelId: String, nativeTools: Boolean?): Boolean =
        nativeTools == true || LiteRtModelDefaults.isCuratedModel(modelId) ||
            modelId.lowercase(java.util.Locale.ROOT) in legacyToolExports

    data class Capabilities(
        val inputModalities: List<Modality>,
        val abilities: List<ModelAbility>,
    )

    /**
     * Pure mapper: catalog file -> `(inputModalities, abilities)`. JVM-unit-testable.
     *
     * Mapping rules (matches [LiteRtModelConfig]):
     *   - `supportsImage = true`  -> add Modality.IMAGE.
     *   - `supportsThinking = true` -> add ModelAbility.REASONING.
     *   - ModelAbility.TOOL is added for known tool-tuned exports, or from SDK metadata.
     */
    fun deriveCapabilities(modelFile: String): Capabilities {
        val config = LiteRtModelDefaults.forModelFile(modelFile)
        val modalities = buildList {
            add(Modality.TEXT)
            if (config.supportsImage) add(Modality.IMAGE)
        }
        val abilities = buildList {
            if (canDeclareTools(modelFile, null)) add(ModelAbility.TOOL)
            if (config.supportsThinking) add(ModelAbility.REASONING)
        }
        return Capabilities(modalities, abilities)
    }

    /**
     * Additive merge for the startup migration: take the persisted model's current
     * capabilities and UNION them with the catalog's. Never removes anything the user
     * had — so a user who manually checked REASONING on a model the catalog says is
     * text-only keeps their override.
     *
     * Stable order: TEXT before IMAGE in modalities; TOOL before REASONING in abilities.
     */
    fun mergeAdditive(current: Capabilities, target: Capabilities): Capabilities {
        val modalitySet = current.inputModalities.toMutableSet().apply {
            addAll(target.inputModalities)
        }
        val abilitySet = current.abilities.toMutableSet().apply {
            addAll(target.abilities)
        }
        return Capabilities(
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE).filter { it in modalitySet },
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING).filter { it in abilitySet },
        )
    }
}
