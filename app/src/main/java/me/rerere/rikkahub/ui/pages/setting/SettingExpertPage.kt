package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.data.model.seedBuiltinExperts
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.ui.components.ai.EXPERT_ICON_OPTIONS
import me.rerere.rikkahub.ui.components.ai.ExpertIconBadge
import me.rerere.rikkahub.ui.components.nav.BackButton
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

/** 工具选项的短标签，专家编辑页用来勾选允许的工具子集 */
private val EXPERT_TOOL_LABELS: List<Pair<LocalToolOption, String>> = listOf(
    LocalToolOption.Shell to "设备命令",
    LocalToolOption.Cli to "工具链命令",
    LocalToolOption.Toolchain to "扩展商店",
    LocalToolOption.Files to "文件读写",
    LocalToolOption.SearchCode to "搜索代码",
    LocalToolOption.FileTree to "目录树",
    LocalToolOption.WebFetch to "网页抓取",
    LocalToolOption.PhoneUse to "手机操作",
    LocalToolOption.UiAutomation to "UI 自动化",
    LocalToolOption.Screenshot to "截屏",
    LocalToolOption.Logcat to "日志",
    LocalToolOption.AppManager to "应用管理",
    LocalToolOption.Calendar to "日历",
    LocalToolOption.Clipboard to "剪贴板",
    LocalToolOption.Tts to "语音朗读",
    LocalToolOption.TimeInfo to "时间",
    LocalToolOption.ScreenTime to "使用时长",
    LocalToolOption.ChartDisplay to "图表",
    LocalToolOption.JavascriptEngine to "JS 计算",
    LocalToolOption.AskUser to "反问用户",
)

/**
 * 专家管理：专家和专家团两个页签横向切换。
 */
@Composable
fun SettingExpertPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val skillManager: SkillManager = koinInject()
    val experts = settings.experts
    val teams = settings.expertTeams

    var skillNames by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        // 技能要读磁盘，放到 IO 线程加载
        skillNames = withContext(Dispatchers.IO) { skillManager.listSkills().map { it.name } }
    }

    var tab by remember { mutableStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    var editingExpert by remember { mutableStateOf<Expert?>(null) }
    var creatingExpert by remember { mutableStateOf(false) }
    var editingTeam by remember { mutableStateOf<ExpertTeam?>(null) }
    var creatingTeam by remember { mutableStateOf(false) }
    var deletingExpert by remember { mutableStateOf<Expert?>(null) }
    var deletingTeam by remember { mutableStateOf<ExpertTeam?>(null) }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("专家") },
                    navigationIcon = { BackButton() },
                    actions = {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(HugeIcons.Add01, contentDescription = "新建")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("新建专家") },
                                onClick = {
                                    menuOpen = false
                                    tab = 0
                                    creatingExpert = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("新建专家团") },
                                onClick = {
                                    menuOpen = false
                                    tab = 1
                                    creatingTeam = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("恢复内置专家") },
                                onClick = {
                                    menuOpen = false
                                    vm.updateSettings { it.seedBuiltinExperts() }
                                },
                            )
                        }
                    },
                )
                TabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("专家") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("专家团") })
                }
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    if (tab == 0) creatingExpert = true else creatingTeam = true
                },
            ) {
                Icon(HugeIcons.Add01, contentDescription = "新建")
            }
        },
    ) { padding ->
        if (tab == 0) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(padding),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (experts.isEmpty()) {
                    item { HintText("还没有专家。创建后在对话里点工具栏的专家图标召唤，由主模型把子任务派发给它。") }
                }
                items(experts, key = { it.id }) { expert ->
                    ExpertCard(
                        expert = expert,
                        onEdit = { editingExpert = expert },
                        onDelete = { deletingExpert = expert },
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(padding),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (teams.isEmpty()) {
                    item { HintText("把常用专家编成团，召唤时一次加入全部成员，对话里只显示团名。") }
                }
                items(teams, key = { it.id }) { team ->
                    TeamCard(
                        team = team,
                        memberCount = team.expertIds.count { id -> experts.any { it.id == id } },
                        onEdit = { editingTeam = team },
                        onDelete = { deletingTeam = team },
                    )
                }
            }
        }
    }

    if (creatingExpert || editingExpert != null) {
        ExpertEditorDialog(
            initial = editingExpert ?: Expert(icon = EXPERT_ICON_OPTIONS.first().key),
            availableSkills = skillNames,
            onDismiss = {
                creatingExpert = false
                editingExpert = null
            },
            onSave = { expert ->
                vm.updateSettings { s ->
                    val exists = s.experts.any { it.id == expert.id }
                    s.copy(
                        experts = if (exists) {
                            s.experts.map { if (it.id == expert.id) expert else it }
                        } else {
                            s.experts + expert
                        }
                    )
                }
                creatingExpert = false
                editingExpert = null
            },
        )
    }

    if (creatingTeam || editingTeam != null) {
        TeamEditorDialog(
            initial = editingTeam ?: ExpertTeam(icon = EXPERT_ICON_OPTIONS.first().key),
            experts = experts,
            onDismiss = {
                creatingTeam = false
                editingTeam = null
            },
            onSave = { team ->
                vm.updateSettings { s ->
                    val exists = s.expertTeams.any { it.id == team.id }
                    s.copy(
                        expertTeams = if (exists) {
                            s.expertTeams.map { if (it.id == team.id) team else it }
                        } else {
                            s.expertTeams + team
                        }
                    )
                }
                creatingTeam = false
                editingTeam = null
            },
        )
    }

    deletingExpert?.let { expert ->
        ConfirmDialog(
            title = "删除专家",
            text = "确定删除「${expert.name.ifBlank { "未命名专家" }}」？专家团里的引用也会一并移除。",
            onDismiss = { deletingExpert = null },
            onConfirm = {
                vm.updateSettings { s ->
                    s.copy(
                        experts = s.experts.filterNot { it.id == expert.id },
                        expertTeams = s.expertTeams.map { team ->
                            team.copy(expertIds = team.expertIds.filterNot { it == expert.id })
                        },
                    )
                }
                deletingExpert = null
            },
        )
    }

    deletingTeam?.let { team ->
        ConfirmDialog(
            title = "删除专家团",
            text = "确定删除「${team.name.ifBlank { "未命名专家团" }}」？只会解散这个团，成员专家仍保留。",
            onDismiss = { deletingTeam = null },
            onConfirm = {
                vm.updateSettings { s -> s.copy(expertTeams = s.expertTeams.filterNot { it.id == team.id }) }
                deletingTeam = null
            },
        )
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    text: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
    )
}

@Composable
private fun ExpertCard(
    expert: Expert,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEdit() },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
    ) {
        ListItem(
            leadingContent = {
                ExpertIconBadge(icon = expert.icon, modifier = Modifier.size(36.dp))
            },
            headlineContent = {
                Text(
                    text = expert.name.ifBlank { "未命名专家" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                val label = buildString {
                    if (expert.description.isNotBlank()) append(expert.description).append(" · ")
                    append(if (expert.localTools == null) "继承工具" else "${expert.localTools.size} 个工具")
                    append(" · ")
                    append("${expert.enabledSkills.size} 个技能")
                }
                Text(text = label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onEdit) {
                        Icon(HugeIcons.Edit03, contentDescription = "编辑", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDelete) {
                        Icon(HugeIcons.Delete01, contentDescription = "删除", modifier = Modifier.size(18.dp))
                    }
                }
            },
        )
    }
}

@Composable
private fun TeamCard(
    team: ExpertTeam,
    memberCount: Int,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEdit() },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
    ) {
        ListItem(
            leadingContent = {
                ExpertIconBadge(icon = team.icon, modifier = Modifier.size(36.dp))
            },
            headlineContent = {
                Text(
                    text = team.name.ifBlank { "未命名专家团" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                Text(
                    text = buildString {
                        if (team.description.isNotBlank()) append(team.description).append(" · ")
                        append("$memberCount 位专家")
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onEdit) {
                        Icon(HugeIcons.Edit03, contentDescription = "编辑", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDelete) {
                        Icon(HugeIcons.Delete01, contentDescription = "删除", modifier = Modifier.size(18.dp))
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IconPicker(
    selected: String,
    onSelect: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EXPERT_ICON_OPTIONS.forEach { option ->
            val isSelected = option.key == selected
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                        shape = CircleShape,
                    )
                    .then(
                        if (isSelected) {
                            Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                        } else {
                            Modifier
                        }
                    )
                    .clickable { onSelect(option.key) },
                contentAlignment = Alignment.Center,
            ) {
                ExpertIconBadge(icon = option.key, modifier = Modifier.size(30.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpertEditorDialog(
    initial: Expert,
    availableSkills: List<String>,
    onDismiss: () -> Unit,
    onSave: (Expert) -> Unit,
) {
    var icon by remember { mutableStateOf(initial.icon.ifBlank { EXPERT_ICON_OPTIONS.first().key }) }
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var systemPrompt by remember { mutableStateOf(initial.systemPrompt) }
    var maxSteps by remember { mutableStateOf(initial.maxSteps.toString()) }
    // null = 继承会话助手
    var inheritTools by remember { mutableStateOf(initial.localTools == null) }
    var tools by remember { mutableStateOf(initial.localTools?.toSet() ?: EXPERT_TOOL_LABELS.map { it.first }.toSet()) }
    var skills by remember { mutableStateOf(initial.enabledSkills) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isBlank()) "新建专家" else "编辑专家") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .imePadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("图标", style = MaterialTheme.typography.titleSmall)
                IconPicker(selected = icon, onSelect = { icon = it })

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称（对话里 @ 它来强制派发）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("一句话描述，编排者据此决定派给谁") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("系统提示词（专家自己的角色与要求）") },
                    minLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp),
                )
                OutlinedTextField(
                    value = maxSteps,
                    onValueChange = { input -> maxSteps = input.filter { it.isDigit() }.take(2) },
                    label = { Text("步数上限") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                ToggleRow(
                    title = "继承会话助手的工具",
                    subtitle = if (inheritTools) "会话开了什么工具，专家就能用什么" else "只在下面勾选的工具里选",
                    checked = inheritTools,
                    onCheckedChange = { inheritTools = it },
                )
                if (!inheritTools) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        EXPERT_TOOL_LABELS.forEach { (option, label) ->
                            FilterChip(
                                selected = option in tools,
                                onClick = {
                                    tools = if (option in tools) tools - option else tools + option
                                },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                shape = RoundedCornerShape(50),
                            )
                        }
                    }
                }

                Text("技能（只对这位专家生效，不跟随会话）", style = MaterialTheme.typography.titleSmall)
                if (availableSkills.isEmpty()) {
                    HintText("还没有安装技能，可在「扩展 → 技能」里添加")
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        availableSkills.forEach { skill ->
                            FilterChip(
                                selected = skill in skills,
                                onClick = {
                                    skills = if (skill in skills) skills - skill else skills + skill
                                },
                                label = { Text(skill, style = MaterialTheme.typography.labelSmall) },
                                shape = RoundedCornerShape(50),
                            )
                        }
                    }
                }

                HintText("专家看不到对话历史，只会收到派发的任务说明；模型默认跟随当前会话。")
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    onSave(
                        initial.copy(
                            icon = icon,
                            name = name.trim(),
                            description = description.trim(),
                            systemPrompt = systemPrompt,
                            maxSteps = (maxSteps.toIntOrNull() ?: 24).coerceIn(1, 64),
                            localTools = if (inheritTools) null else tools.toList(),
                            enabledSkills = skills,
                        )
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeamEditorDialog(
    initial: ExpertTeam,
    experts: List<Expert>,
    onDismiss: () -> Unit,
    onSave: (ExpertTeam) -> Unit,
) {
    var icon by remember { mutableStateOf(initial.icon.ifBlank { EXPERT_ICON_OPTIONS.first().key }) }
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var members by remember { mutableStateOf(initial.expertIds.toSet()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isBlank()) "新建专家团" else "编辑专家团") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("图标", style = MaterialTheme.typography.titleSmall)
                IconPicker(selected = icon, onSelect = { icon = it })

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("描述") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("成员（召唤时一次加入勾选的专家）", style = MaterialTheme.typography.titleSmall)
                if (experts.isEmpty()) {
                    HintText("还没有专家可以加入")
                } else {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 220.dp)
                            .fillMaxWidth(),
                    ) {
                        LazyColumn {
                            items(experts, key = { it.id }) { expert ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            members = if (expert.id in members) members - expert.id else members + expert.id
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = expert.id in members,
                                        onCheckedChange = { checked ->
                                            members = if (checked) members + expert.id else members - expert.id
                                        },
                                    )
                                    ExpertIconBadge(icon = expert.icon, modifier = Modifier.size(24.dp))
                                    Text(
                                        text = expert.name.ifBlank { "未命名专家" },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    onSave(
                        initial.copy(
                            icon = icon,
                            name = name.trim(),
                            description = description.trim(),
                            expertIds = experts.map { it.id }.filter { it in members },
                        )
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
