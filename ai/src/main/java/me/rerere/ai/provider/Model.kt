package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    // 上下文窗口大小(token)
    val contextLength: Int = 1_000_000,
    // Legacy fields from the initial Interactions tool implementation. Read for
    // compatibility only; editing or normalizing migrates them into tools.
    val googleCodeExecution: Boolean = false,
    val googleMaps: Boolean = false,
    val googleFileSearchStores: String = "",
) {
    fun effectiveBuiltInTools(): Set<BuiltInTools> = buildSet {
        addAll(tools)
        if (googleCodeExecution) add(BuiltInTools.CodeExecution)
        if (googleMaps) add(BuiltInTools.GoogleMaps)
        if (googleFileSearchStores.isNotBlank() && tools.none { it is BuiltInTools.FileSearch }) {
            add(BuiltInTools.FileSearch(googleFileSearchStores))
        }
    }

    fun withBuiltInTools(value: Set<BuiltInTools>): Model = copy(
        tools = value,
        googleCodeExecution = false,
        googleMaps = false,
        googleFileSearchStores = "",
    )

    fun normalizeBuiltInTools(): Model =
        if (googleCodeExecution || googleMaps || googleFileSearchStores.isNotEmpty()) {
            withBuiltInTools(effectiveBuiltInTools())
        } else this
}

/**
 * 按空格分隔的关键词筛选模型：忽略大小写，每个关键词都要命中模型 ID 或显示名称的一部分，
 * 关键词之间不要求顺序。没有关键词时返回原列表。
 */
fun List<Model>.filterByKeywords(query: String): List<Model> {
    val keywords = query.split(" ").filter { it.isNotBlank() }
    if (keywords.isEmpty()) return this
    return filter { model ->
        keywords.all { keyword ->
            model.modelId.contains(keyword, ignoreCase = true) ||
                model.displayName.contains(keyword, ignoreCase = true)
        }
    }
}

@Serializable
enum class ModelType {
    CHAT,
    IMAGE,
    EMBEDDING,
}

@Serializable
enum class Modality {
    TEXT,
    IMAGE,
}

@Serializable
enum class ModelAbility {
    TOOL,
    REASONING,
}

// 模型(提供商)提供的内置工具选项
@Serializable
sealed class BuiltInTools {
    // https://ai.google.dev/gemini-api/docs/google-search?hl=zh-cn
    @Serializable
    @SerialName("search")
    data object Search : BuiltInTools()

    // https://ai.google.dev/gemini-api/docs/url-context?hl=zh-cn
    @Serializable
    @SerialName("url_context")
    data object UrlContext : BuiltInTools()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : BuiltInTools()

    @Serializable
    @SerialName("code_execution")
    data object CodeExecution : BuiltInTools()

    @Serializable
    @SerialName("google_maps")
    data object GoogleMaps : BuiltInTools()

    /** Cloud store references; the provider validates its own resource format. */
    @Serializable
    @SerialName("file_search")
    data class FileSearch(val stores: String = "") : BuiltInTools() {
        fun resourceNames(): List<String> =
            stores.split(Regex("[,\\s]+")).filter { it.isNotBlank() }.distinct()
    }
}
