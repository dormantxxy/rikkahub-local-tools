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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import kotlin.uuid.Uuid

/**
 * 已召唤专家：输入框上方一行 chip，点 chip 打开选择面板，点 × 移除。
 */
@Composable
fun ExpertChipsRow(
    summoned: List<Expert>,
    onOpenPicker: () -> Unit,
    onRemove: (Uuid) -> Unit,
    modifier: Modifier = Modifier,
) {    if (summoned.isEmpty()) return
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        items(summoned, key = { it.id }) { expert ->
            FilterChip(
                selected = false,
                onClick = onOpenPicker,
                shape = RoundedCornerShape(50),
                leadingIcon = {
                    UIAvatar(
                        name = expert.name,
                        value = expert.avatar,
                        modifier = Modifier.size(18.dp),
                    )
                },
                label = {
                    Text(
                        text = expert.name.ifBlank { expert.id.toString().take(6) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingIcon = {
                    IconButton(
                        onClick = { onRemove(expert.id) },
                        modifier = Modifier.size(18.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
            )
        }
    }
}

/**
 * 召唤专家面板：搜索 + 专家 / 专家团两个页签，多选后确定写回会话。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExpertPickerSheet(
    experts: List<Expert>,
    teams: List<ExpertTeam>,
    selectedIds: List<Uuid>,
    onDismiss: () -> Unit,
    onConfirm: (List<Uuid>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(0) }
    var checked by remember { mutableStateOf(selectedIds.toSet()) }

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
                    EmptyHint(text = "暂无可用专家，去设置里创建", modifier = Modifier.weight(1f))
                } else {
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(filteredExperts, key = { it.id }) { expert ->
                            ExpertItem(
                                expert = expert,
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
                    EmptyHint(text = "暂无专家团，去设置里创建", modifier = Modifier.weight(1f))
                } else {
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(filteredTeams, key = { it.id }) { team ->
                            val memberIds = team.expertIds.filter { id -> experts.any { it.id == id } }
                            val allChecked = memberIds.isNotEmpty() && memberIds.all { it in checked }
                            TeamItem(
                                team = team,
                                memberCount = memberIds.size,
                                checked = allChecked,
                                onToggle = {
                                    checked = if (allChecked) {
                                        checked - memberIds.toSet()
                                    } else {
                                        checked + memberIds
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
                    text = "已选 ${checked.size} 位",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(onClick = { onConfirm(checked.toList()) }) { Text("确定") }
            }
        }
    }
}

@Composable
private fun ExpertItem(
    expert: Expert,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable { onToggle() },
        leadingContent = {
            UIAvatar(name = expert.name, value = expert.avatar, modifier = Modifier.size(36.dp))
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
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
        },
    )
}

@Composable
private fun TeamItem(
    team: ExpertTeam,
    memberCount: Int,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable { onToggle() },
        leadingContent = {
            UIAvatar(name = team.name, value = me.rerere.rikkahub.data.model.Avatar.Dummy, modifier = Modifier.size(36.dp))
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
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
        },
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
    androidx.compose.material3.BadgedBox(
        modifier = modifier,
        badge = {
            if (count > 0) {
                androidx.compose.material3.Badge { Text(count.toString()) }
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

@Composable
private fun EmptyHint(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.height(24.dp))
        Text(text = text, style = MaterialTheme.typography.bodyMedium)
        Spacer(modifier = Modifier.height(24.dp))
    }
}
