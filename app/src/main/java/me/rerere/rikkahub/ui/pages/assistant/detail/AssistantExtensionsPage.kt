package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import me.rerere.rikkahub.data.model.KnowledgeRetrievalMode
import androidx.compose.material3.ListItem
import androidx.compose.material3.TextButton
import me.rerere.rikkahub.data.knowledge.KnowledgeLibrary
import me.rerere.rikkahub.data.knowledge.KnowledgeRepository
import me.rerere.rikkahub.ui.components.ui.PagerTab
import org.koin.compose.koinInject
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ai.ExtensionEmptyState
import me.rerere.rikkahub.ui.components.ai.LorebooksContent
import me.rerere.rikkahub.ui.components.ai.ModeInjectionsContent
import me.rerere.rikkahub.ui.components.ai.QuickMessagesContent
import me.rerere.rikkahub.ui.components.ai.SkillsContent
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.ExtensionTab
import me.rerere.rikkahub.ui.components.ui.PagerTabs
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantExtensionsPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val knowledgeTab = remember { object : PagerTab {
        override val icon = ExtensionTab.LOREBOOKS.icon
        override val label: String @Composable get() = "知识库"
    } }
    val tabs = remember { ExtensionTab.entries.toList() + knowledgeTab }
    val pagerState = rememberPagerState { tabs.size }
    val knowledge = koinInject<KnowledgeRepository>()
    var libraries by remember { mutableStateOf(emptyList<KnowledgeLibrary>()) }
    LaunchedEffect(pagerState.currentPage) { if (pagerState.currentPage == 4) libraries = knowledge.libraries() }
    var editSetting by remember { mutableStateOf<String?>(null) }
    var settingValue by remember { mutableStateOf("") }
    val listPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    // 页面背景比 sheet 深，列表项用更亮的容器色才分得开
    val listColors = ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceBright,
    )

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.assistant_extensions_page_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            PagerTabs(
                pagerState = pagerState,
                tabs = tabs,
                modifier = Modifier.padding(bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
            )

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { page ->
                when (page) {
                    0 -> {
                        if (settings.quickMessages.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_quick_messages),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_extensions),
                                onAction = { navController.navigate(Screen.QuickMessages) },
                                icon = ExtensionTab.QUICK_MESSAGES.icon,
                            )
                        } else {
                            QuickMessagesContent(
                                contentPadding = listPadding,
                                colors = listColors,
                                quickMessages = settings.quickMessages,
                                selectedIds = assistant.quickMessageIds,
                                onToggle = { quickMessageId, checked ->
                                    val newIds = if (checked) assistant.quickMessageIds + quickMessageId
                                    else assistant.quickMessageIds - quickMessageId
                                    vm.update(assistant.copy(quickMessageIds = newIds))
                                },
                                onManage = { navController.navigate(Screen.QuickMessages) },
                            )
                        }
                    }

                    1 -> {
                        if (settings.modeInjections.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_mode_injections),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_prompts),
                                onAction = { navController.navigate(Screen.Prompts) },
                                icon = ExtensionTab.MODE_INJECTIONS.icon,
                            )
                        } else {
                            ModeInjectionsContent(
                                contentPadding = listPadding,
                                colors = listColors,
                                modeInjections = settings.modeInjections,
                                selectedIds = assistant.modeInjectionIds,
                                onToggle = { injId, checked ->
                                    val newIds = if (checked) assistant.modeInjectionIds + injId
                                    else assistant.modeInjectionIds - injId
                                    vm.update(assistant.copy(modeInjectionIds = newIds))
                                },
                                onManage = { navController.navigate(Screen.Prompts) },
                            )
                        }
                    }

                    2 -> {
                        if (settings.lorebooks.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_lorebooks),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_prompts),
                                onAction = { navController.navigate(Screen.Prompts) },
                                icon = ExtensionTab.LOREBOOKS.icon,
                            )
                        } else {
                            LorebooksContent(
                                contentPadding = listPadding,
                                colors = listColors,
                                lorebooks = settings.lorebooks,
                                selectedIds = assistant.lorebookIds,
                                onToggle = { injId, checked ->
                                    val newIds = if (checked) assistant.lorebookIds + injId
                                    else assistant.lorebookIds - injId
                                    vm.update(assistant.copy(lorebookIds = newIds))
                                },
                                onManage = { navController.navigate(Screen.Prompts) },
                            )
                        }
                    }

                    4 -> {
                        LazyColumn(contentPadding = listPadding) {
                            item { TextButton(onClick = { navController.navigate(Screen.Knowledge) }) { Text("管理知识库") } }
                            item { Text("关联知识库", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 12.dp)) }
                            items(libraries, key = { it.id }) { library ->
                                ListItem(headlineContent = { Text(library.name) }, trailingContent = {
                                    Checkbox(checked = library.id in assistant.knowledgeBaseIds, onCheckedChange = { checked ->
                                        vm.update(assistant.copy(knowledgeBaseIds = if (checked) assistant.knowledgeBaseIds + library.id else assistant.knowledgeBaseIds - library.id))
                                    })
                                })
                            }
                            if (libraries.isEmpty()) {
                                item { Text("暂无知识库，请先创建。", modifier = Modifier.padding(vertical = 8.dp)) }
                            }
                            item {
                                Text("检索设置", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 12.dp))
                                ListItem(headlineContent = { Text("最大注入 Token") }, supportingContent = { Text("所有关联知识库共享上限") }, trailingContent = {
                                    TextButton(onClick = { settingValue = assistant.knowledgeMaxTokens.toString(); editSetting = "最大注入 Token" }) { Text(assistant.knowledgeMaxTokens.toString()) }
                                })
                                ListItem(headlineContent = { Text("最大检索分块数") }, trailingContent = {
                                    TextButton(onClick = { settingValue = assistant.knowledgeTopK.toString(); editSetting = "最大检索分块数" }) { Text(assistant.knowledgeTopK.toString()) }
                                })
                                if (assistant.knowledgeSearchMode != KnowledgeRetrievalMode.KEYWORD) {
                                    ListItem(headlineContent = { Text("语义相似度阈值") }, trailingContent = {
                                        TextButton(onClick = { settingValue = assistant.knowledgeMinCosine.toString(); editSetting = "语义相似度阈值" }) { Text(assistant.knowledgeMinCosine.toString()) }
                                    })
                                }
                                Text("检索方式", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                                KnowledgeRetrievalMode.entries.forEach { mode ->
                                    ListItem(headlineContent = { Text(when (mode) {
                                        KnowledgeRetrievalMode.KEYWORD -> "关键词"
                                        KnowledgeRetrievalMode.SEMANTIC -> "语义"
                                        KnowledgeRetrievalMode.HYBRID -> "混合"
                                    }) }, trailingContent = {
                                        RadioButton(selected = assistant.knowledgeSearchMode == mode, onClick = { vm.update(assistant.copy(knowledgeSearchMode = mode)) })
                                    })
                                }
                            }
                            if (assistant.knowledgeSearchMode != KnowledgeRetrievalMode.KEYWORD) {
                                item {
                                    Text("Embedding 检索任务", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp))
                                    Text("仅 EmbeddingGemma 使用任务前缀，无需重建索引。", modifier = Modifier.padding(bottom = 8.dp))
                                    me.rerere.rikkahub.data.model.KnowledgeTask.entries.forEach { task ->
                                        ListItem(headlineContent = { Text(task.label) }, trailingContent = {
                                            RadioButton(selected = assistant.knowledgeTask == task, onClick = { vm.update(assistant.copy(knowledgeTask = task)) })
                                        })
                                    }
                                }
                            }

                        }
                    }
                    3 -> {
                        if (skills.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_skills),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_extensions),
                                onAction = { navController.navigate(Screen.Skills) },
                                icon = ExtensionTab.SKILLS.icon,
                            )
                        } else {
                            SkillsContent(
                                contentPadding = listPadding,
                                colors = listColors,
                                skills = skills,
                                enabledSkills = assistant.enabledSkills,
                                onToggle = { name, checked ->
                                    val newSkills = if (checked) assistant.enabledSkills + name
                                    else assistant.enabledSkills - name
                                    vm.update(assistant.copy(enabledSkills = newSkills))
                                },
                                onManage = { navController.navigate(Screen.Skills) },
                            )
                        }
                    }
                }
            }
        }
    }
    editSetting?.let { field ->
        val valid = when (field) {
            "最大注入 Token" -> settingValue.toIntOrNull()?.let { it in 0..32768 } == true
            "最大检索分块数" -> settingValue.toIntOrNull()?.let { it in 1..100 } == true
            else -> settingValue.toFloatOrNull()?.let { it.isFinite() && it in 0f..1f } == true
        }
        AlertDialog(
            onDismissRequest = { editSetting = null },
            title = { Text(field) },
            text = { OutlinedTextField(settingValue, { settingValue = it }, singleLine = true, isError = !valid) },
            confirmButton = { TextButton(enabled = valid, onClick = {
                vm.update(when (field) {
                    "最大注入 Token" -> assistant.copy(knowledgeMaxTokens = settingValue.toInt())
                    "最大检索分块数" -> assistant.copy(knowledgeTopK = settingValue.toInt())
                    else -> assistant.copy(knowledgeMinCosine = settingValue.toFloat())
                })
                editSetting = null
            }) { Text("保存") } },
            dismissButton = { TextButton(onClick = { editSetting = null }) { Text("取消") } }
        )
    }

}
