package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.components.nav.BackButton
import org.koin.androidx.compose.koinViewModel
import kotlin.uuid.Uuid

/**
 * 专家管理：被对话召唤的子代理，以及由专家组成的专家团。
 */
@Composable
fun SettingExpertPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val experts = settings.experts
    val teams = settings.expertTeams

    var menuOpen by remember { mutableStateOf(false) }
    var editingExpert by remember { mutableStateOf<Expert?>(null) }
    var creatingExpert by remember { mutableStateOf(false) }
    var editingTeam by remember { mutableStateOf<ExpertTeam?>(null) }
    var creatingTeam by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            androidx.compose.material3.TopAppBar(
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
                                creatingExpert = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("新建专家团") },
                            onClick = {
                                menuOpen = false
                                creatingTeam = true
                            },
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { creatingExpert = true }) {
                Icon(HugeIcons.Add01, contentDescription = "新建专家")
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item { SectionTitle("专家") }
            if (experts.isEmpty()) {
                item {
                    Text(
                        text = "还没有专家。创建后可在对话里召唤，由编排者把子任务派发给它。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    )
                }
            }
            items(experts, key = { it.id }) { expert ->
                ExpertCard(
                    expert = expert,
                    onEdit = { editingExpert = expert },
                    onDelete = {
                        vm.updateSettings { s ->
                            s.copy(
                                experts = s.experts.filterNot { it.id == expert.id },
                                // 同时把专家团里的引用清掉，避免团里留下失效成员
                                expertTeams = s.expertTeams.map { team ->
                                    team.copy(expertIds = team.expertIds.filterNot { it == expert.id })
                                },
                            )
                        }
                    },
                )
            }

            item { SectionTitle("专家团") }
            if (teams.isEmpty()) {
                item {
                    Text(
                        text = "把常用专家编成团，召唤时一次加入全部成员。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    )
                }
            }
            items(teams, key = { it.id }) { team ->
                TeamCard(
                    team = team,
                    memberCount = team.expertIds.count { id -> experts.any { it.id == id } },
                    onEdit = { editingTeam = team },
                    onDelete = {
                        vm.updateSettings { s -> s.copy(expertTeams = s.expertTeams.filterNot { it.id == team.id }) }
                    },
                )
            }
        }
    }

    if (creatingExpert || editingExpert != null) {
        ExpertEditorDialog(
            initial = editingExpert ?: Expert(),
            onDismiss = {
                creatingExpert = false
                editingExpert = null
            },
            onSave = { expert ->
                vm.updateSettings { s ->
                    val exists = s.experts.any { it.id == expert.id }
                    s.copy(experts = if (exists) s.experts.map { if (it.id == expert.id) expert else it } else s.experts + expert)
                }
                creatingExpert = false
                editingExpert = null
            },
        )
    }

    if (creatingTeam || editingTeam != null) {
        TeamEditorDialog(
            initial = editingTeam ?: ExpertTeam(),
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
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp),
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
                UIAvatar(
                    name = expert.name,
                    value = expert.avatar,
                    modifier = Modifier.size(36.dp),
                )
            },
            headlineContent = {
                Text(
                    text = expert.name.ifBlank { "未命名专家" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = if (expert.description.isBlank()) null else {
                {
                    Text(
                        text = expert.description,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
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

@Composable
private fun ExpertEditorDialog(
    initial: Expert,
    onDismiss: () -> Unit,
    onSave: (Expert) -> Unit,
) {
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var systemPrompt by remember { mutableStateOf(initial.systemPrompt) }
    var maxSteps by remember { mutableStateOf(initial.maxSteps.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isBlank()) "新建专家" else "编辑专家") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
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
                    label = { Text("一句话描述（编排者据此分派）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("系统提示词") },
                    minLines = 5,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp),
                )
                OutlinedTextField(
                    value = maxSteps,
                    onValueChange = { input -> maxSteps = input.filter { it.isDigit() }.take(2) },
                    label = { Text("步数上限") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "模型、工具、技能默认继承当前会话；专家看不到对话历史，只会收到派发的任务说明。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            description = description.trim(),
                            systemPrompt = systemPrompt,
                            maxSteps = (maxSteps.toIntOrNull() ?: 24).coerceIn(1, 64),
                        )
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun TeamEditorDialog(
    initial: ExpertTeam,
    experts: List<Expert>,
    onDismiss: () -> Unit,
    onSave: (ExpertTeam) -> Unit,
) {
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
                Text("成员", style = MaterialTheme.typography.titleSmall)
                if (experts.isEmpty()) {
                    Text(
                        text = "还没有专家可以加入",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 260.dp)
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
                                    Text(
                                        text = expert.name.ifBlank { "未命名专家" },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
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

private val Uuid.short: String
    get() = toString().take(6)
