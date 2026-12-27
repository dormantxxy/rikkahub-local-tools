package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.UserCircle
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.hugeicons.stroke.UserMultiple
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import kotlin.uuid.Uuid

/**
 * 已召唤的专家 / 专家团：输入框上方一行彩色 chip。
 *
 * 专家团只显示团名一个 chip，不把成员一个个列出来；点 × 移除整团。
 */
@Composable
fun ExpertChipsRow(
    summonedExperts: List<Expert>,
    summonedTeams: List<ExpertTeam>,
    onOpenPicker: () -> Unit,
    onRemoveExpert: (Uuid) -> Unit,
    onRemoveTeam: (Uuid) -> Unit,
    /** 恰好召唤一位专家时显示直接聊 / 模型派发切换；null 不显示 */
    directMode: Boolean? = null,
    onToggleDirect: () -> Unit = {},
    /** 会话开了「让模型创建专家」时显示一个可关闭的 chip */
    aiCreatorEnabled: Boolean = false,
    onDisableAiCreator: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (summonedExperts.isEmpty() && summonedTeams.isEmpty() && !aiCreatorEnabled) return
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        items(summonedTeams, key = { "team-${it.id}" }) { team ->
            SummonChip(
                icon = team.icon,
                label = team.name.ifBlank { "专家团" },
                onOpen = onOpenPicker,
                onRemove = { onRemoveTeam(team.id) },
            )
        }
        items(summonedExperts, key = { "expert-${it.id}" }) { expert ->
            SummonChip(
                icon = expert.icon,
                label = expert.name.ifBlank { "未命名专家" },
                onOpen = onOpenPicker,
                onRemove = { onRemoveExpert(expert.id) },
            )
        }
        if (directMode != null) {
            item(key = "direct-mode") {
                // 实色不透明，契合其它 chip 风格
                Surface(
                    onClick = onToggleDirect,
                    shape = RoundedCornerShape(50),
                    color = if (directMode) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (directMode) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (directMode) HugeIcons.UserCircle else HugeIcons.UserMultiple,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = if (directMode) "直接聊" else "模型派发",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
        if (aiCreatorEnabled) {
            item(key = "ai-creator") {
                Surface(
                    onClick = onDisableAiCreator,
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(text = "模型建专家", style = MaterialTheme.typography.labelLarge)
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = "关闭模型建专家",
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SummonChip(
    icon: String,
    label: String,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    FilterChip(
        selected = false,
        onClick = onOpen,
        shape = RoundedCornerShape(50),
        leadingIcon = {
            ExpertIconBadge(icon = icon, modifier = Modifier.size(20.dp))
        },
        label = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingIcon = {
            IconButton(
                onClick = onRemove,
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = "移除 $label",
                    modifier = Modifier.size(14.dp),
                )
            }
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    )
}

/**
 * 输入框工具栏上的「召唤专家」按钮，已召唤时显示数量角标。
 */
@Composable
fun ExpertSummonButton(
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BadgedBox(
        modifier = modifier,
        badge = {
            if (count > 0) {
                Badge { Text(count.toString()) }
            }
        },
    ) {
        IconButton(onClick = onClick) {
            Icon(
                imageVector = HugeIcons.UserCircle,
                contentDescription = "召唤专家",
                modifier = Modifier.size(20.dp),
                tint = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 召唤面板：搜索 + 专家 / 专家团切换，多选后确定写回会话。
 *
 * 每个专家可以直接点模型栏换模型（存到专家自己的配置里，null 表示跟随会话模型）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExpertPickerSheet(
    experts: List<Expert>,
    teams: List<ExpertTeam>,
    providers: List<ProviderSetting>,
    selectedIds: List<Uuid>,
    selectedTeamIds: List<Uuid>,
    expertCreator: Boolean = false,
    onEnableExpertCreator: () -> Unit = {},
    onDismiss: () -> Unit,
    onConfirm: (List<Uuid>, List<Uuid>) -> Unit,
    onUpdateExpertModel: (Uuid, Uuid?) -> Unit = { _, _ -> },
    onEditExpert: (Expert) -> Unit = {},
    onEditTeam: (ExpertTeam) -> Unit = {},
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val navController = me.rerere.rikkahub.ui.context.LocalNavController.current
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(0) }
    // 只保留仍然存在的 id，避免会话里残留已删除的专家
    var checked by remember {
        mutableStateOf(selectedIds.toSet().filter { id -> experts.any { it.id == id } }.toSet())
    }
    var checkedTeams by remember {
        mutableStateOf(selectedTeamIds.toSet().filter { id -> teams.any { it.id == id } }.toSet())
    }
    var modelTargetExpert by remember { mutableStateOf<Expert?>(null) }
    val expertModelState = rememberModelListState(
        modelId = modelTargetExpert?.chatModelId,
        providers = providers,
        type = ModelType.CHAT,
    )

    val filteredExperts = remember(experts, query) {
        if (query.isBlank()) experts else experts.filter {
            it.name.contains(query, ignoreCase = true) || it.description.contains(query, ignoreCase = true)
        }
    }
    val filteredTeams = remember(teams, query) {
        if (query.isBlank()) teams else teams.filter {
            it.name.contains(query, ignoreCase = true) || it.description.contains(query, ignoreCase = true)
        }
    }
    // 索引一次，列表项重组时 O(1) 查模型/成员是否存在
    val expertsById = remember(experts) { experts.associateBy { it.id } }
    val modelsById = remember(providers) { providers.flatMap { it.models }.associateBy { it.id } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "召唤专家",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            TextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("搜索专家、专家团") },
                leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(HugeIcons.Cancel01, contentDescription = "清空搜索")
                        }
                    }
                },
                singleLine = true,
                shape = CircleShape,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceBright,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceBright,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )
            ConnectedChoiceButtons(
                options = listOf(0, 1),
                selected = tab,
                onSelect = { tab = it },
                modifier = Modifier.fillMaxWidth(),
            ) { option, selected ->
                ConnectedChoiceLabel(
                    text = if (option == 0) "专家" else "专家团",
                    selected = selected,
                    icon = if (option == 0) HugeIcons.UserMultiple else HugeIcons.UserGroup,
                )
            }
            if (tab == 0) {
                if (filteredExperts.isEmpty()) {
                    EmptyHint(
                        text = if (experts.isEmpty()) "还没有专家，点这里去创建" else "没有匹配的专家",
                        modifier = Modifier.weight(1f),
                        onClick = if (experts.isEmpty()) {
                            {
                                onDismiss()
                                navController.navigate(me.rerere.rikkahub.Screen.SettingExpert)
                            }
                        } else null,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredExperts, key = { it.id }) { expert ->
                            ExpertCardItem(
                                expert = expert,
                                checked = expert.id in checked,
                                model = expert.chatModelId?.let { modelsById[it] },
                                onToggle = {
                                    checked = if (expert.id in checked) checked - expert.id else checked + expert.id
                                },
                                onPickModel = {
                                    modelTargetExpert = expert
                                    expertModelState.open()
                                },
                                onClearModel = { onUpdateExpertModel(expert.id, null) },
                                onEdit = { onEditExpert(expert) },
                            )
                        }
                    }
                }
            } else {
                if (filteredTeams.isEmpty()) {
                    EmptyHint(
                        text = if (teams.isEmpty()) "还没有专家团，点这里去创建" else "没有匹配的专家团",
                        modifier = Modifier.weight(1f),
                        onClick = if (teams.isEmpty()) {
                            {
                                onDismiss()
                                navController.navigate(me.rerere.rikkahub.Screen.SettingExpert)
                            }
                        } else null,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(filteredTeams, key = { it.id }) { team ->
                            val memberCount = team.expertIds.count { id -> id in expertsById }
                            TeamCardItem(
                                team = team,
                                subtitle = buildString {
                                    if (team.description.isNotBlank()) append(team.description).append(" · ")
                                    append("$memberCount 位专家")
                                    if (team.leadPrompt.isNotBlank()) append(" · 有团队流程")
                                },
                                checked = team.id in checkedTeams,
                                onToggle = {
                                    checkedTeams = if (team.id in checkedTeams) {
                                        checkedTeams - team.id
                                    } else {
                                        checkedTeams + team.id
                                    }
                                },
                                onEdit = { onEditTeam(team) },
                            )
                        }
                    }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "开启后，在对话里说要什么专家或专家团，由模型创建并写入列表；建好不会自动召唤。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onEnableExpertCreator) {
                        Text(if (expertCreator) "模型创建专家 · 已开" else "让模型创建专家")
                    }
                    Text(
                        text = "已选 ${checked.size + checkedTeams.size} 项",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = onDismiss) { Text("取消") }
                    TextButton(onClick = {
                        onConfirm(checked.toList(), checkedTeams.toList())
                    }) { Text("确定") }
                }
            }
        }
    }

    // 换模型：叠在召唤面板上面，选完回到召唤面板
    ModelListSheet(
        state = expertModelState,
        onSelect = { model ->
            modelTargetExpert?.let { onUpdateExpertModel(it.id, model.id) }
            modelTargetExpert = null
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExpertCardItem(
    expert: Expert,
    checked: Boolean,
    model: Model?,
    onToggle: () -> Unit,
    onPickModel: () -> Unit,
    onClearModel: () -> Unit,
    onEdit: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onToggle, onLongClick = onEdit),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = if (checked) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            contentColor = if (checked) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        ),
    ) {
        Column(modifier = Modifier.padding(bottom = 10.dp)) {
            ListItem(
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
                leadingContent = {
                    ExpertIconBadge(icon = expert.icon, modifier = Modifier.size(36.dp))
                },
                trailingContent = if (checked) {
                    {
                        Icon(
                            imageVector = HugeIcons.CheckmarkCircle02,
                            contentDescription = "已选中",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else null,
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )
            ModelField(
                model = model,
                onClick = onPickModel,
                modifier = Modifier.padding(horizontal = 16.dp),
                placeholder = "模型：跟随会话",
                onClear = onClearModel,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamCardItem(
    team: ExpertTeam,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onToggle, onLongClick = onEdit),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = if (checked) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            contentColor = if (checked) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        ),
    ) {
        ListItem(
            headlineContent = {
                Text(
                    text = team.name.ifBlank { "未命名专家团" },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = if (subtitle.isBlank()) null else {
                {
                    Text(
                        text = subtitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            leadingContent = {
                ExpertIconBadge(icon = team.icon, modifier = Modifier.size(36.dp))
            },
            trailingContent = if (checked) {
                {
                    Icon(
                        imageVector = HugeIcons.CheckmarkCircle02,
                        contentDescription = "已选中",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            } else null,
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

@Composable
private fun EmptyHint(text: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(24.dp))
    }
}
