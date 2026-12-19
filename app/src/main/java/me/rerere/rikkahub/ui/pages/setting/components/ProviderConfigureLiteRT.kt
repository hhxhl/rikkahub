package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import me.rerere.locallm.LiteRtRuntimeSettings
import me.rerere.locallm.DEFAULT_IDLE_TEARDOWN_SECONDS
import me.rerere.locallm.MAX_IDLE_TEARDOWN_SECONDS
import me.rerere.locallm.LiteRtDecodingSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.ModelInstall
import me.rerere.locallm.litert.EmbeddingBackend
import me.rerere.locallm.litert.LiteRtCatalog
import me.rerere.locallm.litert.LiteRtModelMetadata
import me.rerere.locallm.litert.LiteRtModelHardware
import me.rerere.locallm.litert.LiteRtRuntime
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.toast.ToastType
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import java.io.File

private enum class LiteRtConfigSection { RUNTIME, CONTEXT, MODELS, IMPORT }

/** Plain numeric rows; no icons or preset-selection menus. */
@Composable
private fun LiteRtNumericSettingRow(
    title: String,
    description: String,
    value: String,
    onValueChange: (String) -> Unit,
    unit: String,
    enabled: Boolean,
    placeholder: String? = null,
    decimal: Boolean = false,
    signed: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(if (unit.isBlank()) title else "$title（$unit）", style = MaterialTheme.typography.titleSmall)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = value,
            onValueChange = { input ->
                if (!decimal) onValueChange(input.filter(Char::isDigit))
                else if (input.matches(if (signed) Regex("-?\\d*(\\.\\d*)?") else Regex("\\d*(\\.\\d*)?"))) onValueChange(input)
            },
            placeholder = if (placeholder != null) {
                { Text(placeholder, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.End) }
            } else null,
            modifier = Modifier.width(100.dp),
            textStyle = MaterialTheme.typography.bodyLarge.copy(textAlign = TextAlign.End),
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(keyboardType = if (signed) KeyboardType.Text else if (decimal) KeyboardType.Decimal else KeyboardType.Number),
        )
    }
}

/**
 * Thin Compose adapter for the Agent's self-contained local-llm module.
 *
 * Keeps the original RikkaHub Provider UI, navigation, and model editor untouched.
 * The provider setting remains the canonical chat-model list; installed-model files,
 * CPU/GPU preference, and token limit live in Agent's LocalRuntimePreferences.
 */
@Composable
fun ProviderConfigureLiteRT(
    provider: ProviderSetting.LiteRtLocal,
    onEdit: (ProviderSetting.LiteRtLocal) -> Unit,
) {
    val context = LocalContext.current
    val prefs = koinInject<LocalRuntimePreferences>()
    val runtime = koinInject<LiteRtRuntime>()
    val embeddingRuntime = koinInject<me.rerere.locallm.litert.LiteRtEmbeddingRuntime>()
    val settingsStore = koinInject<SettingsStore>()
    val client = koinInject<OkHttpClient>()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val currentProvider by rememberUpdatedState(provider)
    val currentOnEdit by rememberUpdatedState(onEdit)

    val installed by prefs.installedModelsFlow(LocalRuntime.LiteRT).collectAsState(initial = emptyMap())
    val modelAccelerators by prefs.modelAcceleratorsFlow(LocalRuntime.LiteRT).collectAsState(initial = emptyMap())
    val activeBackend by runtime.backendStatus.collectAsState()
    val runSettings by prefs.liteRtRuntimeSettingsFlow(LocalRuntime.LiteRT).collectAsState(initial = null)
    var tokenField by remember(runSettings) { mutableStateOf(runSettings?.maxNumTokensOverride?.toString().orEmpty()) }
    var systemMessageField by remember(runSettings) { mutableStateOf((runSettings?.systemMessageCharLimit ?: 500).toString()) }
    var reservePercentField by remember(runSettings) { mutableStateOf((runSettings?.responseReservePercent ?: 25).toString()) }
    var toolBudgetPercentField by remember(runSettings) { mutableStateOf((runSettings?.toolBudgetPercent ?: 50).toString()) }
    var toolThresholdField by remember(runSettings) { mutableStateOf((runSettings?.toolEnableThresholdTokens ?: 1280).toString()) }
    var visionEnabled by remember(runSettings) { mutableStateOf(runSettings?.visionEnabled ?: true) }
    var audioEnabled by remember(runSettings) { mutableStateOf(runSettings?.audioEnabled ?: true) }
    var speculativeDecoding by remember(runSettings) { mutableStateOf(runSettings?.speculativeDecoding ?: false) }
    var adaptiveSpeculativeDecoding by remember(runSettings) { mutableStateOf(runSettings?.adaptiveSpeculativeDecoding ?: false) }
    var gpuUseIrModel by remember(runSettings) { mutableStateOf(runSettings?.gpuUseIrModel ?: false) }
    var constrainedDecoding by remember(runSettings) { mutableStateOf(runSettings?.constrainedDecoding ?: true) }
    var idleSecondsField by remember(runSettings) { mutableStateOf((runSettings?.idleTeardownSeconds ?: DEFAULT_IDLE_TEARDOWN_SECONDS).toString()) }
    var repetitionField by remember(runSettings) { mutableStateOf((runSettings?.decoding?.repetitionPenalty ?: 1.1f).toString()) }
    var presenceField by remember(runSettings) { mutableStateOf((runSettings?.decoding?.presencePenalty ?: 0f).toString()) }
    var frequencyField by remember(runSettings) { mutableStateOf((runSettings?.decoding?.frequencyPenalty ?: 0f).toString()) }
    var penaltyWindowField by remember(runSettings) { mutableStateOf((runSettings?.decoding?.penaltyWindowSize ?: 0).toString()) }
    var ngramField by remember(runSettings) { mutableStateOf((runSettings?.decoding?.noRepeatNgramSize ?: 0).toString()) }
    var ngramWindowField by remember(runSettings) { mutableStateOf((runSettings?.decoding?.ngramWindowSize ?: 0).toString()) }
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusSection by remember { mutableStateOf<LiteRtConfigSection?>(null) }
    var showUrlInput by rememberSaveable { mutableStateOf(false) }
    var transferProgress by remember { mutableStateOf<Float?>(null) }

    // ModelInfo reads the file, not the engine. Inspect on IO and refresh after
    // imports/removals. The shared fingerprint cache keeps repeated reads cheap.
    val hardwareByModel by produceState<Map<String, LiteRtModelHardware?>>(emptyMap(), installed, busy) {
        if (!busy) {
            value = emptyMap()
            for ((modelId, path) in installed) {
                val info = withContext(Dispatchers.IO) {
                    LiteRtModelMetadata.hardwareInfo(File(path))
                }
                value = value + (modelId to info)
            }
        }
    }

    /** Register only after the file exists and has passed the LiteRT-LM magic check. */
    suspend fun registerModel(file: File) {
        prefs.addInstalledModel(LocalRuntime.LiteRT, file.name, file.absolutePath)
        val newModel = withContext(Dispatchers.IO) { LiteRtModelMetadata.modelForFile(file) }
        val active = currentProvider
        if (active.models.none { it.modelId == file.name }) {
            currentOnEdit(active.copy(models = active.models + newModel))
        }
        // This tab normally saves only via its floating Save button. Model imports are
        // irreversible disk operations, so persist the model registration immediately.
        settingsStore.update { settings ->
            settings.copy(providers = settings.providers.map { setting ->
                if (setting is ProviderSetting.LiteRtLocal && setting.id == active.id &&
                    setting.models.none { it.modelId == file.name }
                ) setting.copy(models = setting.models + newModel) else setting
            })
        }
    }

    fun submit(section: LiteRtConfigSection, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = null
        statusSection = section
        scope.launch {
            try {
                task()
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                if (section == LiteRtConfigSection.RUNTIME) {
                    toaster.show(message, type = ToastType.Error)
                } else {
                    status = message
                }
            } finally {
                busy = false
                transferProgress = null
            }
        }
    }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        submit(LiteRtConfigSection.IMPORT) {
            val file = withContext(Dispatchers.IO) { importLiteRtFile(context, uri) }
            registerModel(file)
            status = "已导入 ${file.name}"
        }
    }

    // Keep the original provider's "是否启用" card in ProviderConfigure.kt.
    // This component only owns the LiteRT-specific runtime/model controls.
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("运行时", style = MaterialTheme.typography.titleMedium)
            Text(
                "推理后端与运行状态",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LiteRtStatusRow(
                        label = "运行后端",
                        value = activeBackend?.backend ?: "未加载",
                    )
                    LiteRtStatusRow(
                        label = "Engine 状态",
                        value = when {
                            activeBackend == null -> "未加载"
                            activeBackend?.preloadedOnly == true -> "预加载（Conversation 未创建）"
                            else -> "已加载（Conversation 已创建）"
                        },
                    )
                    LiteRtStatusRow(
                        label = "当前模型",
                        value = activeBackend?.modelName?.removeSuffix(".litertlm") ?: "未加载",
                    )
                }
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("模型运行设置", style = MaterialTheme.typography.titleMedium)
            Text(
                "配置上下文、回复预留、系统消息、工具预算、模型释放及原生解码策略",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "上下文长度",
                description = "Engine 实际运行容量；留空自动使用识别出的安全容量，无法识别时使用模型默认值。",
                value = tokenField,
                onValueChange = { tokenField = it },
                placeholder = "默认",
                unit = "Token",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "系统消息长度上限",
                description = "限制发送给本地模型的系统消息长度，超出部分将被截断。",
                value = systemMessageField,
                onValueChange = { systemMessageField = it },
                unit = "字符",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "回复预留比例",
                description = "从上下文中为本轮回复预留空间（至少 256 Token），不等于实际回复长度上限。",
                value = reservePercentField,
                onValueChange = { reservePercentField = it },
                unit = "%",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "工具预算比例",
                description = "扣除回复预留、模板开销和实际系统消息后，剩余输入 Token 预算中工具声明可占用的最大比例（10–90%）；未用部分仍可用于对话历史。",
                value = toolBudgetPercentField,
                onValueChange = { toolBudgetPercentField = it },
                unit = "%",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "工具启用阈值",
                description = "上下文不超过此值时禁用原生工具；0 表示不按长度禁用，仍受工具声明预算限制。",
                value = toolThresholdField,
                onValueChange = { toolThresholdField = it },
                unit = "Token",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("约束解码", style = MaterialTheme.typography.titleSmall)
                    Text("约束原生工具调用的输出格式。模型不支持时请关闭；关闭不禁用工具调用。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = constrainedDecoding, onCheckedChange = { constrainedDecoding = it }, enabled = !busy && runSettings != null)
            }
            HorizontalDivider()
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("视觉输入", style = MaterialTheme.typography.titleSmall)
                    Text("启用模型支持的视觉后端。关闭可减少初始化耗时和内存占用。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = visionEnabled, onCheckedChange = { visionEnabled = it }, enabled = !busy && runSettings != null)
            }
            HorizontalDivider()
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("音频输入", style = MaterialTheme.typography.titleSmall)
                    Text("启用模型支持的音频后端。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = audioEnabled, onCheckedChange = { audioEnabled = it }, enabled = !busy && runSettings != null)
            }
            HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("推测解码", style = MaterialTheme.typography.titleSmall)
                Text("模型支持时加速 Token 生成，可能增加初始化耗时和内存占用。自适应模式根据实测效果决定是否推测，部分后端等同于开启。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !speculativeDecoding, onClick = {
                        speculativeDecoding = false
                        adaptiveSpeculativeDecoding = false
                    }, label = { Text("关闭") }, enabled = !busy && runSettings != null)
                    FilterChip(selected = speculativeDecoding && !adaptiveSpeculativeDecoding, onClick = {
                        speculativeDecoding = true
                        adaptiveSpeculativeDecoding = false
                    }, label = { Text("开启") }, enabled = !busy && runSettings != null)
                    FilterChip(selected = speculativeDecoding && adaptiveSpeculativeDecoding, onClick = {
                        speculativeDecoding = true
                        adaptiveSpeculativeDecoding = true
                    }, label = { Text("自适应") }, enabled = !busy && runSettings != null)
                }
            }
            HorizontalDivider()
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("GPU IrModel（实验性）", style = MaterialTheme.typography.titleSmall)
                    Text("使用新的 GPU 计算图初始化管线。可能影响内存、速度和兼容性；默认关闭，出现异常时请关闭。仅 GPU 后端生效。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = gpuUseIrModel, onCheckedChange = { gpuUseIrModel = it }, enabled = !busy && runSettings != null)
            }
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "模型空闲释放时间",
                description = "聊天模型与 Embedding 共用常规空闲释放时间。应用进入后台后，空闲聊天模型约 2 秒内提前释放，避免系统冻结；0 表示不自动释放。",
                value = idleSecondsField,
                onValueChange = { idleSecondsField = it },
                unit = "秒",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            Text("原生解码 · 重复抑制", style = MaterialTheme.typography.titleSmall)
            Text("仅影响后续生成，不重载模型或清空 KV Cache。过强的抑制可能影响工具调用和正常表达。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "重复惩罚",
                description = "1.0 关闭；大于 1.0 抑制已生成 Token 的重复。",
                value = repetitionField,
                onValueChange = { repetitionField = it },
                unit = "",
                enabled = !busy && runSettings != null,
                decimal = true,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "存在惩罚",
                description = "0 关闭；正值抑制已出现的 Token，负值鼓励重复。",
                value = presenceField,
                onValueChange = { presenceField = it },
                unit = "",
                enabled = !busy && runSettings != null,
                decimal = true,
                signed = true,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "频率惩罚",
                description = "0 关闭；按 Token 出现次数施加惩罚，负值鼓励重复。",
                value = frequencyField,
                onValueChange = { frequencyField = it },
                unit = "",
                enabled = !busy && runSettings != null,
                decimal = true,
                signed = true,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "惩罚历史窗口",
                description = "0 表示全部生成历史；三个惩罚共享此窗口。",
                value = penaltyWindowField,
                onValueChange = { penaltyWindowField = it },
                unit = "Token",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "禁止重复 N-gram",
                description = "0 关闭；大于 0 禁止相同长度的 Token 序列再次生成。",
                value = ngramField,
                onValueChange = { ngramField = it },
                unit = "Token",
                enabled = !busy && runSettings != null,
            )
            HorizontalDivider()
            LiteRtNumericSettingRow(
                title = "N-gram 历史窗口",
                description = "0 表示全部生成历史；独立于惩罚历史窗口。",
                value = ngramWindowField,
                onValueChange = { ngramWindowField = it },
                unit = "Token",
                enabled = !busy && runSettings != null,
            )
            Button(
                onClick = {
                    submit(LiteRtConfigSection.CONTEXT) {
                        val tokens = tokenField.takeIf(String::isNotBlank)?.toIntOrNull()
                        require(tokenField.isBlank() || (tokens != null && tokens in 512..32768)) {
                            "上下文长度请输入 512–32768，或留空"
                        }
                        val systemLimit = systemMessageField.toIntOrNull()
                        require(systemLimit != null && systemLimit in 1..32768) {
                            "系统消息长度上限请输入 1–32768"
                        }
                        val reservePercent = reservePercentField.toIntOrNull()
                        require(reservePercent != null && reservePercent in 10..75) {
                            "回复预留比例请输入 10–75%（至少预留 256 Token）"
                        }
                        val toolBudgetPercent = toolBudgetPercentField.toIntOrNull()
                        require(toolBudgetPercent != null && toolBudgetPercent in 10..90) {
                            "工具预算比例请输入 10–90%"
                        }
                        val toolThreshold = toolThresholdField.toIntOrNull()
                        require(toolThreshold != null && toolThreshold in 0..32768) {
                            "工具启用阈值请输入 0–32768 Token（0 为取消固定阈值）"
                        }
                        val idleSeconds = idleSecondsField.toIntOrNull()
                        require(idleSeconds != null && idleSeconds in 0..MAX_IDLE_TEARDOWN_SECONDS) {
                            "空闲释放时间请输入 0–$MAX_IDLE_TEARDOWN_SECONDS 秒（0 为不自动释放）"
                        }
                        val repetition = repetitionField.toFloatOrNull()
                        require(repetition != null && repetition.isFinite() && repetition >= 1f) {
                            "重复惩罚请输入大于等于 1 的有限数值"
                        }
                        val presence = presenceField.toFloatOrNull()
                        require(presence != null && presence.isFinite()) { "存在惩罚请输入有限数值" }
                        val frequency = frequencyField.toFloatOrNull()
                        require(frequency != null && frequency.isFinite()) { "频率惩罚请输入有限数值" }
                        val penaltyWindow = penaltyWindowField.toIntOrNull()
                        require(penaltyWindow != null && penaltyWindow >= 0) { "惩罚历史窗口请输入非负整数" }
                        val ngram = ngramField.toIntOrNull()
                        require(ngram != null && ngram >= 0) { "N-gram 长度请输入非负整数" }
                        val ngramWindow = ngramWindowField.toIntOrNull()
                        require(ngramWindow != null && ngramWindow >= 0) { "N-gram 历史窗口请输入非负整数" }
                        val contextChanged = runSettings?.maxNumTokensOverride != tokens
                        val engineChanged = contextChanged || runSettings?.visionEnabled != visionEnabled ||
                            runSettings?.audioEnabled != audioEnabled || runSettings?.speculativeDecoding != speculativeDecoding ||
                            runSettings?.adaptiveSpeculativeDecoding != adaptiveSpeculativeDecoding ||
                            runSettings?.gpuUseIrModel != gpuUseIrModel
                        prefs.setLiteRtRuntimeSettings(
                            LocalRuntime.LiteRT,
                            LiteRtRuntimeSettings(
                                maxNumTokensOverride = tokens,
                                systemMessageCharLimit = systemLimit,
                                responseReservePercent = reservePercent,
                                toolEnableThresholdTokens = toolThreshold,
                                toolBudgetPercent = toolBudgetPercent,
                                constrainedDecoding = constrainedDecoding,
                                speculativeDecoding = speculativeDecoding,
                                adaptiveSpeculativeDecoding = speculativeDecoding && adaptiveSpeculativeDecoding,
                                gpuUseIrModel = gpuUseIrModel,
                                audioEnabled = audioEnabled,
                                visionEnabled = visionEnabled,
                                idleTeardownSeconds = idleSeconds,
                                decoding = LiteRtDecodingSettings(
                                    repetitionPenalty = repetition,
                                    presencePenalty = presence,
                                    frequencyPenalty = frequency,
                                    penaltyWindowSize = penaltyWindow,
                                    noRepeatNgramSize = ngram,
                                    ngramWindowSize = ngramWindow,
                                ),
                            ),
                        )
                        // EngineConfig contains the token limit. Reserve-ratio, tool-budget and tool-threshold
                        // changes affect prompt/tool budgeting on the next request without reloading.
                        // System-message changes invalidate the Conversation key on the
                        // next request; retention updates are observed by the runtime.
                        if (engineChanged) runtime.closeIfLoaded()
                        status = if (engineChanged) {
                            "设置已保存；新 Engine 配置将在下次加载模型时生效"
                        } else {
                            "模型运行设置已保存"
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && runSettings != null,
            ) { Text("应用设置") }
            if (statusSection == LiteRtConfigSection.CONTEXT) status?.let { Text(it) }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("已安装模型", style = MaterialTheme.typography.titleMedium)
            if (provider.models.isEmpty()) {
                Text("尚未导入模型", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            provider.models.forEach { model ->
                val hardware = hardwareByModel[model.modelId]
                val metadataReady = model.modelId in hardwareByModel
                val isEmbedding = model.type == me.rerere.ai.provider.ModelType.EMBEDDING
                val selectedBackend = if (isEmbedding) {
                    EmbeddingBackend.fromStored(modelAccelerators[model.modelId]).name
                } else {
                    modelAccelerators[model.modelId]?.takeIf { it in listOf("CPU", "GPU", "NPU") }
                        ?: hardware?.defaultTextBackend() ?: "GPU"
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            model.modelId.removeSuffix(".litertlm"),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (model.displayName.isNotBlank() && model.displayName != model.modelId) {
                            Text(
                                model.displayName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (model.modelId !in installed) {
                            Text("文件未登记；请重新导入模型")
                        } else if (hardware != null) {
                            val details = buildList {
                                if (hardware.text.backends.isNotEmpty()) add("文本：${hardware.text.backends.joinToString("/")}")
                                hardware.vision?.backends?.takeIf { it.isNotEmpty() }?.let { add("视觉：${it.joinToString("/")}") }
                                hardware.audio?.backends?.takeIf { it.isNotEmpty() }?.let { add("音频：${it.joinToString("/")}") }
                                hardware.text.npuBrand?.let { add("NPU：$it${hardware.text.socName?.let { soc -> " ($soc)" }.orEmpty()}") }
                                hardware.minRuntimeVersion?.let { add("最低 LiteRT-LM：$it") }
                            }
                            if (details.isNotEmpty()) Text(
                                details.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            hardware.textBackendIssue(selectedBackend)?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            if (selectedBackend == "NPU" && hardware.text.backends == listOf("CPU", "GPU")) {
                                Text("模型未报告 NPU 支持，需实机验证", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            submit(LiteRtConfigSection.MODELS) {
                                val removeFiles: suspend () -> Unit = {
                                    val path = prefs.installedModels(LocalRuntime.LiteRT)[model.modelId]
                                    if (path != null) {
                                        withContext(Dispatchers.IO) {
                                            ModelInstall.removeOwnedLiteRtModel(
                                                ModelInstall.localModelsDir(context), File(path)
                                            )
                                        }
                                    }
                                    // Preserve registration if disk cleanup fails, so removal can be retried.
                                    prefs.removeInstalledModel(LocalRuntime.LiteRT, model.modelId)
                                }
                                if (model.type == me.rerere.ai.provider.ModelType.EMBEDDING) {
                                    embeddingRuntime.unload(removeFiles)
                                } else {
                                    runtime.closeIfLoaded(removeFiles)
                                }
                                val providerId = currentProvider.id
                                currentOnEdit(currentProvider.copy(models = currentProvider.models.filterNot { it.id == model.id }))
                                settingsStore.update { settings ->
                                    settings.copy(providers = settings.providers.map { setting ->
                                        if (setting is ProviderSetting.LiteRtLocal && setting.id == providerId) {
                                            setting.copy(models = setting.models.filterNot { it.modelId == model.modelId })
                                        } else setting
                                    })
                                }
                                status = "已移除 ${model.modelId}"
                            }
                        },
                    ) { Text("移除") }
                }
                if (isEmbedding) {
                    val backend = EmbeddingBackend.fromStored(selectedBackend)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("推理后端", style = MaterialTheme.typography.bodySmall)
                        EmbeddingBackend.entries.forEach { choice ->
                            FilterChip(
                                selected = backend == choice,
                                onClick = {
                                    submit(LiteRtConfigSection.MODELS) {
                                        prefs.setModelAccelerator(LocalRuntime.LiteRT, model.modelId, choice.name)
                                        embeddingRuntime.unload()
                                        toaster.show("已设置 ${choice.name}，下次加载生效", type = ToastType.Success)
                                    }
                                },
                                label = { Text(choice.name) },
                                enabled = !busy && metadataReady && model.modelId in installed &&
                                    hardware?.textBackendIssue(choice.name) == null,
                            )
                        }
                    }
                    var testText by remember(model.id) { mutableStateOf("如何远程访问家庭网络？") }
                    OutlinedTextField(value = testText, onValueChange = { testText = it }, label = { Text("测试文本") }, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = !busy && metadataReady && model.modelId in installed && testText.isNotBlank() &&
                            hardware?.textBackendIssue(selectedBackend) == null, onClick = {
                            submit(LiteRtConfigSection.MODELS) {
                                val path = checkNotNull(installed[model.modelId])
                                val start = android.os.SystemClock.elapsedRealtime()
                                val selectedBackend = EmbeddingBackend.fromStored(
                                    prefs.modelAcceleratorsFlow(LocalRuntime.LiteRT).first()[model.modelId],
                                )
                                val vector = embeddingRuntime.embed(path, testText, backend = selectedBackend)
                                status = "向量维度：${vector.size}；总耗时：${android.os.SystemClock.elapsedRealtime() - start} ms"
                            }
                        }) { Text("测试向量化") }
                        TextButton(enabled = !busy, onClick = {
                            submit(LiteRtConfigSection.MODELS) { embeddingRuntime.unload(); status = "嵌入模型已释放" }
                        }) { Text("释放") }
                    }
                } else Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("推理后端", style = MaterialTheme.typography.bodySmall)
                    listOf("CPU", "GPU", "NPU").forEach { backend ->
                        FilterChip(
                            selected = selectedBackend == backend,
                            onClick = {
                                submit(LiteRtConfigSection.RUNTIME) {
                                    prefs.setModelAccelerator(LocalRuntime.LiteRT, model.modelId, backend)
                                    runtime.closeIfLoaded()
                                    toaster.show("已设置 $backend，下次加载生效", type = ToastType.Success)
                                }
                            },
                            label = { Text(backend) },
                            enabled = !busy && metadataReady && model.modelId in installed &&
                                hardware?.textBackendIssue(backend) == null,
                        )
                    }
                    key(model.modelId) {
                        LiteRtBenchmarkTester(
                            modelId = model.modelId,
                            configuredAccelerator = selectedBackend,
                            enabled = !busy && metadataReady && model.modelId in installed && hardware?.runtimeVersionIssue() == null,
                            modifier = Modifier.size(40.dp),
                            hardware = hardware,
                        )
                    }
                }
            }
            if (statusSection == LiteRtConfigSection.MODELS) status?.let { Text(it) }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("模型导入", style = MaterialTheme.typography.titleMedium)
            Text(
                "从本地文件导入，或通过 URL 下载模型",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { importPicker.launch("*/*") },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) { Text("本地导入") }
                OutlinedButton(
                    onClick = { showUrlInput = !showUrlInput },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) { Text("URL 下载") }
            }
            if (showUrlInput) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("模型直链（支持 Hugging Face）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !busy,
                )
                OutlinedButton(
                    onClick = {
                        submit(LiteRtConfigSection.IMPORT) {
                            val normalized = ModelInstall.normalizeHuggingFaceUrl(url.trim())
                            require(ModelInstall.isValidDownloadUrl(normalized)) { "请提供 HTTPS 模型下载地址" }
                            val name = safeModelFileName(ModelInstall.extractFileNameFromUrl(normalized))
                            val target = ModelInstall.targetFile(ModelInstall.localModelsDir(context), LocalRuntime.LiteRT, name)
                            require(!target.exists()) { "模型文件已存在：$name" }
                            var completed: File? = null
                            withContext(Dispatchers.IO) {
                                ModelInstall.download(client, normalized, target).collect { progress ->
                                    when (progress) {
                                        is ModelInstall.Progress.Started -> transferProgress = null
                                        is ModelInstall.Progress.Tick -> {
                                            transferProgress = progress.totalBytes?.takeIf { it > 0 }
                                                ?.let { (progress.bytesRead.toDouble() / it).toFloat().coerceIn(0f, 1f) }
                                        }
                                        is ModelInstall.Progress.Done -> completed = progress.file
                                        is ModelInstall.Progress.Failed -> throw progress.cause
                                    }
                                }
                            }
                            val file = completed ?: error("下载未完成")
                            registerModel(file)
                            status = "已安装 ${file.name}"
                        }
                    },
                    enabled = !busy && url.isNotBlank(),
                ) { Text("开始下载") }
            }
            if (busy && statusSection == LiteRtConfigSection.IMPORT) {
                val progress = transferProgress
                if (progress == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            if (statusSection == LiteRtConfigSection.IMPORT) status?.let { Text(it) }
        }
    }

}

@Composable
private fun LiteRtStatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            modifier = Modifier.width(112.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun safeModelFileName(raw: String): String {
    val name = raw.substringAfterLast('/').substringAfterLast('\\').trim()
    require(name.lowercase().endsWith(".litertlm") && name != ".litertlm") {
        "请选择 .litertlm 模型文件"
    }
    require(name.none { it == '/' || it == '\\' || it == '\u0000' }) { "文件名不安全" }
    return name
}

/** Stream-copy large SAF files; never materialize model weights as a ByteArray. */
private fun importLiteRtFile(context: Context, uri: Uri): File {
    val rawName = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty()
    val fileName = safeModelFileName(rawName)
    val target = ModelInstall.targetFile(ModelInstall.localModelsDir(context), LocalRuntime.LiteRT, fileName)
    require(!target.exists()) { "模型文件已存在：$fileName" }
    target.parentFile?.mkdirs()
    val partial = File(target.path + ".importing")
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            partial.outputStream().use { output -> input.copyTo(output) }
        } ?: error("无法读取选择的文件")
        require(partial.inputStream().use { input ->
            val header = ByteArray(16)
            val count = input.read(header)
            ModelInstall.isValidMagicForExtension("litertlm", if (count > 0) header.copyOf(count) else byteArrayOf())
        }) { "文件不是有效的 LiteRT-LM 模型" }
        ModelInstall.publishModelFile(partial, target, replaceExisting = false)
        return target
    } finally {
        partial.delete()
    }
}
