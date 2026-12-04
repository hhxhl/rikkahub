package me.rerere.rikkahub.ui.pages.extensions.knowledge

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.knowledge.*
import me.rerere.rikkahub.ui.components.nav.BackButton
import org.koin.compose.koinInject
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KnowledgePage() {
    val repo = koinInject<KnowledgeRepository>()
    val tasks = koinInject<KnowledgeIndexTasks>()
    val task by tasks.status.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var libraries by remember { mutableStateOf(emptyList<KnowledgeLibrary>()) }
    var documents by remember { mutableStateOf(emptyList<KnowledgeDocument>()) }
    var library by remember { mutableStateOf<String?>(null) }
    var libraryName by remember { mutableStateOf("") }
    var docId by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var semantic by remember { mutableStateOf(true) }
    var pageBusy by remember { mutableStateOf(false) }
    val busy = pageBusy || task?.running == true
    var status by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var retrievalTask by remember { mutableStateOf(me.rerere.rikkahub.data.model.KnowledgeTask.SEARCH) }
    var mode by remember { mutableStateOf(KnowledgeSearchMode.HYBRID) }
    var hits by remember { mutableStateOf(emptyList<KnowledgeHit>()) }
    var confirm by remember { mutableStateOf<(() -> Unit)?>(null) }

    suspend fun refresh() {
        libraries = repo.libraries()
        documents = library?.let { repo.documents(it) }.orEmpty()
    }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        pageBusy = true
        status = ""
        scope.launch {
            try { action(); refresh() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = e.message ?: "操作失败" }
            finally { pageBusy = false }
        }
    }
    fun clearEditor() { docId = null; name = ""; body = ""; semantic = true }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            val imported = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val buffer = CharArray(8192)
                    val result = StringBuilder()
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        require(result.length + count <= 500_000) { "文件超过50万字符" }
                        result.append(buffer, 0, count)
                    }
                    result.toString()
                } ?: error("无法读取文件")
            }
            clearEditor()
            name = uri.lastPathSegment?.substringAfterLast('/') ?: "导入文档"
            body = imported
        }
    }
    LaunchedEffect(Unit, task?.running, task?.document) { refresh() }
    Scaffold(topBar = { TopAppBar(title = { Text("知识库") }, navigationIcon = { BackButton() }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            task?.let { current ->
                Text(current.name + " · " + when {
                    current.running -> "向量化 ${current.done} / ${current.total}"
                    current.error != null -> current.error
                    else -> "索引完成"
                })
                if (!current.running) Row {
                    if (current.error != null) TextButton(enabled = !busy, onClick = { tasks.retry() }) { Text("重试") }
                    TextButton(onClick = { tasks.dismiss() }) { Text("关闭") }
                }
            }
            if (status.isNotBlank()) Text(status)
            Text("全局知识库", style = MaterialTheme.typography.titleMedium)
            libraries.forEach { item ->
                TextButton(enabled = !busy, onClick = {
                    library = item.id; libraryName = item.name; clearEditor(); hits = emptyList()
                    run { }
                }) { Text((if (library == item.id) "✓ " else "") + item.name) }
            }
            OutlinedTextField(libraryName, { libraryName = it }, label = { Text("知识库名称") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
            Row {
                TextButton(enabled = !busy && libraryName.isNotBlank(), onClick = { run {
                    val id = UUID.randomUUID().toString()
                    repo.saveLibrary(id, libraryName); library = id; clearEditor(); hits = emptyList()
                } }) { Text("新建") }
                TextButton(enabled = !busy && library != null && libraryName.isNotBlank(), onClick = { run { repo.saveLibrary(checkNotNull(library), libraryName) } }) { Text("重命名") }
                TextButton(enabled = !busy && library != null, onClick = { confirm = { run {
                    repo.deleteLibrary(checkNotNull(library)); library = null; libraryName = ""; clearEditor(); hits = emptyList()
                } } }) { Text("删除") }
            }
            if (library != null) {
                HorizontalDivider()
                Text("文档", style = MaterialTheme.typography.titleMedium)
                documents.forEach { doc ->
                    ListItem(headlineContent = { Text(doc.name) }, supportingContent = { Text("${doc.chunks} 块 · " + if (doc.semantic) "向量索引" else "关键词索引") }, trailingContent = {
                        TextButton(enabled = !busy, onClick = { run {
                            docId = doc.id; name = doc.name; body = repo.original(doc.id).orEmpty(); semantic = doc.semantic
                        } }) { Text("编辑") }
                    })
                }
                Row {
                    TextButton(enabled = !busy, onClick = { clearEditor() }) { Text("新文档") }
                    TextButton(enabled = !busy, onClick = { importer.launch(arrayOf("text/*", "application/markdown")) }) { Text("导入文本") }
                    TextButton(enabled = !busy && docId != null, onClick = { confirm = { run { repo.delete(checkNotNull(docId)); clearEditor() } } }) { Text("删除文档") }
                }
                OutlinedTextField(name, { name = it }, label = { Text("文档名称") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(body, { body = it }, label = { Text("正文") }, enabled = !busy, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth())
                Row { Checkbox(semantic, { semantic = it }, enabled = !busy); Text("建立语义索引") }
                Button(enabled = !busy && name.isNotBlank() && body.isNotBlank(), onClick = {
                    val id = docId ?: UUID.randomUUID().toString()
                    if (tasks.submit(KnowledgeIndexRequest(checkNotNull(library), id, name, body, semantic))) {
                        docId = id
                        status = ""
                        hits = emptyList()
                    }
                }) { Text("保存并建立索引") }
                HorizontalDivider()
                Text("检索测试", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(query, { query = it }, label = { Text("问题") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                Row {
                    KnowledgeSearchMode.entries.forEach { item ->
                        TextButton(enabled = !busy, onClick = { mode = item }) { Text((if (mode == item) "✓" else "") + when(item) {
                            KnowledgeSearchMode.KEYWORD -> "关键词"
                            KnowledgeSearchMode.SEMANTIC -> "语义"
                            KnowledgeSearchMode.HYBRID -> "混合"
                        }) }
                    }
                }
                if (mode != KnowledgeSearchMode.KEYWORD) {
                    Text("Embedding 检索任务")
                    me.rerere.rikkahub.data.model.KnowledgeTask.entries.chunked(2).forEach { tasks ->
                        Row {
                            tasks.forEach { item ->
                                TextButton(enabled = !busy, onClick = { retrievalTask = item; hits = emptyList() }) {
                                    Text((if (retrievalTask == item) "✓ " else "") + item.label)
                                }
                            }
                        }
                    }
                }
                Button(enabled = !busy && query.isNotBlank(), onClick = { run {
                    val start = android.os.SystemClock.elapsedRealtime()
                    hits = repo.search(checkNotNull(library), query, mode, task = retrievalTask)
                    status = "命中 ${hits.size} 块 · ${android.os.SystemClock.elapsedRealtime() - start} ms"
                } }) { Text("检索") }
                hits.forEach { hit ->
                    Text("${documents.firstOrNull { it.id == hit.documentId }?.name ?: hit.documentId} · #${hit.ordinal + 1} · ${"%.3f".format(hit.score)}", style = MaterialTheme.typography.labelMedium)
                    Text(hit.text)
                    HorizontalDivider()
                }
            }
        }
    }
    confirm?.let { action ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("确认删除？") }, text = { Text("相关文档或索引将被删除。") }, confirmButton = { TextButton(onClick = { confirm = null; action() }) { Text("删除") } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
}
