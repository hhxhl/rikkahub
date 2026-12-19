package me.rerere.rikkahub.ui.pages.setting.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tools
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.litert.LiteRtBenchmarkRunner
import me.rerere.locallm.litert.LiteRtModelHardware
import me.rerere.locallm.litert.LiteRtRuntime
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import org.koin.compose.koinInject
import java.util.Locale

/** A model-scoped benchmark action displayed immediately after the NPU chip. */
@Composable
fun LiteRtBenchmarkTester(
    modelId: String,
    configuredAccelerator: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    hardware: LiteRtModelHardware? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = koinInject<LiteRtRuntime>()
    val preferences = koinInject<LocalRuntimePreferences>()
    val runner = remember(context, runtime, preferences) {
        LiteRtBenchmarkRunner(context.applicationContext, runtime, preferences)
    }

    var dialogOpen by remember { mutableStateOf(false) }
    var accelerator by remember { mutableStateOf(configuredAccelerator) }
    var prefill by remember { mutableStateOf("256") }
    var decode by remember { mutableStateOf("256") }
    var runCount by remember { mutableStateOf("3") }
    var realPrompt by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var completed by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<LiteRtBenchmarkRunner.Result?>(null) }
    var exported by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        val snapshot = result
        if (uri != null && snapshot != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openOutputStream(uri))
                            .bufferedWriter(Charsets.UTF_8).use {
                                it.write(snapshot.toCsv(BuildConfig.VERSION_NAME))
                            }
                    }
                    exported = true
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                }
            }
        }
    }

    IconButton(onClick = {
        // Start each new test with the model's current provider setting. A temporary
        // override in this dialog never changes the persisted model accelerator.
        accelerator = configuredAccelerator
        if (result?.accelerator != accelerator) {
            result = null
            error = null
            exported = false
        }
        dialogOpen = true
    }, enabled = enabled && !running, modifier = modifier) {
        Icon(HugeIcons.Tools, contentDescription = stringResource(R.string.litert_benchmark_title))
    }

    if (dialogOpen) {
        val p = prefill.toIntOrNull()
        val d = decode.toIntOrNull()
        val n = runCount.toIntOrNull()
        val backendIssue = hardware?.textBackendIssue(accelerator)
        val valid = p != null && p in 1..8192 &&
            d != null && d in 1..4096 && n != null && n in 1..10 && backendIssue == null
        AlertDialog(
            onDismissRequest = { if (!running) dialogOpen = false },
            title = { Text(stringResource(R.string.litert_benchmark_title)) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(stringResource(R.string.litert_benchmark_tip))
                    Text(modelId.removeSuffix(".litertlm"))
                    Text("模型推理后端：$configuredAccelerator；此处切换仅用于本次测试，不修改模型设置。")
                    Text("继承模型运行设置：上下文容量、视觉/音频、推测解码、IrModel、模型默认采样和重复惩罚。测试为独立文本性能测试，不包含聊天历史、工具和知识库。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LiteRtBenchmarkRunner.SUPPORTED_ACCELERATORS.forEach { backend ->
                            FilterChip(
                                selected = accelerator == backend,
                                onClick = {
                                    if (!running && accelerator != backend) {
                                        accelerator = backend
                                        result = null
                                        error = null
                                        exported = false
                                    }
                                },
                                label = { Text(backend) },
                                enabled = !running && hardware?.textBackendIssue(backend) == null,
                            )
                        }
                    }
                    backendIssue?.let { Text(it) }
                    FilterChip(selected = realPrompt, onClick = { realPrompt = !realPrompt }, label = { Text("实际文本测试") }, enabled = !running)
                    Text("推测解码启用时自动使用实际文本测试；关闭推测解码后也可选择它进行同条件对比。预填充长度为近似值，结果显示实际 Token 数。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = prefill, onValueChange = { prefill = it },
                            label = { Text(stringResource(R.string.litert_benchmark_prefill)) },
                            enabled = !running, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = decode, onValueChange = { decode = it },
                            label = { Text(stringResource(R.string.litert_benchmark_decode)) },
                            enabled = !running, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = runCount, onValueChange = { runCount = it },
                        label = { Text(stringResource(R.string.litert_benchmark_runs)) },
                        enabled = !running, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (running) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.litert_benchmark_progress, completed, n ?: 0))
                    }
                    error?.let { Text(stringResource(R.string.litert_benchmark_error, it)) }
                    result?.let { stats ->
                        Text(stringResource(R.string.litert_benchmark_results))
                        Text("${stats.accelerator} · ${stats.modelName}")
                        stats.configuration?.let { config ->
                            val actual = stats.runs.map { it.metrics.actualContextTokens }
                                .filter { it > 0 }.distinct().joinToString("/").ifBlank { "未报告" }
                            Text("上下文：请求 ${config.contextTokens}t · 实际 $actual")
                            Text("IrModel：${if (config.gpuUseIrModel) "开" else "关"} · 推测解码：${config.speculativeMode}")
                            Text(if (stats.realPrompt) "实际文本测试（非固定 Token）" else "固定 Token 测试")
                            Text("视觉：${config.visionBackend ?: "关"} · 音频：${config.audioBackend ?: "关"}")
                            if (stats.accelerator != "NPU") {
                                Text("Top K：${config.topK} · Top P：${config.topP} · Temperature：${config.temperature}")
                            }
                            val penalty = config.decoding
                            Text("重复惩罚：${penalty.repetitionPenalty} · 存在惩罚：${penalty.presencePenalty} · 频率惩罚：${penalty.frequencyPenalty} · 窗口：${penalty.penaltyWindowSize}")
                            if (penalty.noRepeatNgramSize > 0 && !stats.realPrompt) Text("N-gram 限制：固定 Token Benchmark 接口不支持")
                        }
                        Text(stringResource(R.string.litert_benchmark_avg,
                            formatMetric(stats.prefillTps), formatMetric(stats.decodeTps),
                            formatMetric(stats.ttftSeconds)))
                        Text(stringResource(R.string.litert_benchmark_init,
                            formatMetric(stats.firstInitMs),
                            stats.steadyInitMs?.let(::formatMetric) ?: "—"))
                        stats.initToFirstTokenSeconds?.let { Text("初始化至首 Token：${formatMetric(it)} 秒") }
                        stats.runs.forEach { run ->
                            Text(stringResource(R.string.litert_benchmark_one_run,
                                run.index, formatMetric(run.metrics.lastPrefillTokensPerSecond),
                                formatMetric(run.metrics.lastDecodeTokensPerSecond),
                                formatMetric(run.metrics.timeToFirstTokenInSecond)))
                        }
                        if (stats.realPrompt) Text("实际预填充 / 生成 Token：${stats.runs.joinToString { "${it.metrics.lastPrefillTokenCount}/${it.metrics.lastDecodeTokenCount}" }}")
                        if (exported) Text(stringResource(R.string.litert_benchmark_exported))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { dialogOpen = false }, enabled = !running) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                Row {
                    if (!running && result != null) {
                        TextButton(onClick = {
                            exported = false
                            exportLauncher.launch("litert-benchmark-${System.currentTimeMillis()}.csv")
                        }) { Text(stringResource(R.string.litert_benchmark_export)) }
                    }
                    TextButton(
                        enabled = !running && valid && accelerator in LiteRtBenchmarkRunner.SUPPORTED_ACCELERATORS,
                        onClick = {
                            val id = modelId
                            val prefillCount = p ?: return@TextButton
                            val decodeCount = d ?: return@TextButton
                            val repeatCount = n ?: return@TextButton
                            val selectedAccelerator = accelerator
                            val selectedRealPrompt = realPrompt
                            running = true
                            completed = 0
                            error = null
                            result = null
                            exported = false
                            scope.launch {
                                try {
                                    result = runner.run(
                                        modelId = id,
                                        accelerator = selectedAccelerator,
                                        prefillTokens = prefillCount,
                                        decodeTokens = decodeCount,
                                        runCount = repeatCount,
                                        realPrompt = selectedRealPrompt,
                                        onProgress = { count ->
                                            withContext(Dispatchers.Main) { completed = count }
                                        },
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: e.javaClass.simpleName
                                } finally {
                                    running = false
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.litert_benchmark_start)) }
                }
            },
        )
    }
}

private fun formatMetric(value: Double): String =
    if (value.isFinite()) String.format(Locale.US, "%.2f", value) else "—"
