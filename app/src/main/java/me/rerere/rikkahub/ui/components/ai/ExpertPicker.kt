package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.UserCircle
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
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
    modifier: Modifier = Modifier,
) {
    if (summonedExperts.isEmpty() && summonedTeams.isEmpty()) return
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
 * 召唤面板：搜索 + 专家 / 专家团两个页签，多选后确定写回会话。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExpertPickerSheet(
    experts: List<Expert>,
    teams: List<ExpertTeam>,
    selectedIds: List<Uuid>,
    selectedTeamIds: List<Uuid>,
    onDismiss: () -> Unit,
    onConfirm: (List<Uuid>, List<Uuid>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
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

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.8f)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "召唤专家",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 4.dp),
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("搜索专家、专家团") },
                singleLine = true,
            )
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("专家") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("专家团") })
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
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(filteredExperts, key = { it.id }) { expert ->
                            PickerItem(
                                icon = expert.icon,
                                title = expert.name.ifBlank { "未命名专家" },
                                subtitle = expert.description,
                                checked = expert.id in checked,
                                onToggle = {
                                    checked = if (expert.id in checked) checked - expert.id else checked + expert.id
                                },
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
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(filteredTeams, key = { it.id }) { team ->
                            val memberCount = team.expertIds.count { id -> experts.any { it.id == id } }
                            PickerItem(
                                icon = team.icon,
                                title = team.name.ifBlank { "未命名专家团" },
                                subtitle = buildString {
                                    if (team.description.isNotBlank()) append(team.description).append(" · ")
                                    append("$memberCount 位专家")
                                },
                                checked = team.id in checkedTeams,
                                onToggle = {
                                    checkedTeams = if (team.id in checkedTeams) {
                                        checkedTeams - team.id
                                    } else {
                                        checkedTeams + team.id
                                    }
                                },
                            )
                        }
                    }
                }
            }
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "已选 ${checked.size + checkedTeams.size} 项",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(onClick = { onConfirm(checked.toList(), checkedTeams.toList()) }) { Text("确定") }
            }
        }
    }
}

@Composable
private fun PickerItem(
    icon: String,
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable { onToggle() },
        leadingContent = {
            ExpertIconBadge(icon = icon, modifier = Modifier.size(36.dp))
        },
        headlineContent = {
            Text(
                text = title,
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
        trailingContent = {
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
        },
    )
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
