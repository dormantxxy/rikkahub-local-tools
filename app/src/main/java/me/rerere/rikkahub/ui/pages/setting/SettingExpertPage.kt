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
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.hugeicons.stroke.ShoppingBag01
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.hugeicons.stroke.UserMultiple
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.BuiltinExperts
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.data.model.resetBuiltinExperts
import me.rerere.rikkahub.data.model.seedBuiltinExperts
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMarket
import me.rerere.rikkahub.ui.components.ai.EXPERT_ICON_OPTIONS
import me.rerere.rikkahub.ui.components.ai.ExpertIconBadge
import me.rerere.rikkahub.ui.components.ai.ModelField
import me.rerere.rikkahub.ui.components.ai.ModelListSheet
import me.rerere.rikkahub.ui.components.ai.ReasoningButton
import me.rerere.rikkahub.ui.components.ai.rememberModelListState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.components.RikkaConfirmDialog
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

private const val DEFAULT_ICON_KEY = "users"

/**
 * 专家管理：专家和专家团用同一套胶囊切换按钮切换。
 */
@Composable
fun SettingExpertPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val skillManager: SkillManager = koinInject()
    val experts = settings.experts
    val teams = settings.expertTeams
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val installedVersion by skillManager.expertSkillsVersion.collectAsState()
    val expertSkillInfos = remember(installedVersion) { skillManager.listExpertSkillInfos() }
    val navController = me.rerere.rikkahub.ui.context.LocalNavController.current

    val builtinExpertIds = remember { BuiltinExperts.experts.map { it.id }.toSet() }
    val builtinTeamIds = remember { BuiltinExperts.teams.map { it.id }.toSet() }

    var tab by remember { mutableStateOf(0) }
    var showAddSheet by remember { mutableStateOf(false) }
    var editingExpert by remember { mutableStateOf<Expert?>(null) }
    var creatingExpert by remember { mutableStateOf(false) }
    var editingTeam by remember { mutableStateOf<ExpertTeam?>(null) }
    var creatingTeam by remember { mutableStateOf(false) }
    var deletingExpert by remember { mutableStateOf<Expert?>(null) }
    var deletingTeam by remember { mutableStateOf<ExpertTeam?>(null) }
    var confirmReset by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("专家") },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = { navController.navigate(me.rerere.rikkahub.Screen.SettingExpertMarket) }) {
                        Icon(HugeIcons.ShoppingBag01, contentDescription = "技能市场")
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddSheet = true }) {
                Icon(HugeIcons.Add01, contentDescription = "新建")
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "tabs") {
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
            }

            if (tab == 0) {
                if (experts.isEmpty()) {
                    item(key = "empty_experts") {
                        EmptyHint("还没有专家。创建后在对话输入框工具栏点专家图标召唤，由主模型把子任务派发给它。")
                    }
                }
                items(experts, key = { it.id }) { expert ->
                    ExpertRow(
                        expert = expert,
                        modelName = expert.chatModelId?.let { settings.providers.findModelById(it)?.displayName },
                        onEdit = { editingExpert = expert },
                        onDelete = { deletingExpert = expert },
                    )
                }
            } else {
                if (teams.isEmpty()) {
                    item(key = "empty_teams") {
                        EmptyHint("把常用专家编成团，召唤时一次加入全部成员，对话里只显示团名。")
                    }
                }
                items(teams, key = { it.id }) { team ->
                    TeamRow(
                        team = team,
                        memberCount = team.expertIds.count { id -> experts.any { it.id == id } },
                        onEdit = { editingTeam = team },
                        onDelete = { deletingTeam = team },
                    )
                }
            }
        }
    }

    if (showAddSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAddSheet = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "新建",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                )
                CardGroup {
                    item(
                        onClick = {
                            showAddSheet = false
                            tab = 0
                            creatingExpert = true
                        },
                        headlineContent = { Text("新建专家") },
                        supportingContent = { Text("可被对话召唤的子代理") },
                        leadingContent = { CardGroupIcon(HugeIcons.UserMultiple) },
                    )
                    item(
                        onClick = {
                            showAddSheet = false
                            tab = 1
                            creatingTeam = true
                        },
                        headlineContent = { Text("新建专家团") },
                        supportingContent = { Text("一组专家的集合，召唤时一次加入") },
                        leadingContent = { CardGroupIcon(HugeIcons.UserGroup) },
                    )
                    item(
                        onClick = {
                            showAddSheet = false
                            confirmReset = true
                        },
                        headlineContent = { Text("恢复内置专家") },
                        supportingContent = { Text("补回并重置内置专家和专家团（自建的不受影响）") },
                        leadingContent = { CardGroupIcon(HugeIcons.Refresh) },
                    )
                    item(
                        onClick = {
                            showAddSheet = false
                            navController.navigate(me.rerere.rikkahub.Screen.SettingExpertMarket)
                        },
                        headlineContent = { Text("技能市场") },
                        supportingContent = { Text("搜索并安装专家技能，所有专家都能勾选") },
                        leadingContent = { CardGroupIcon(HugeIcons.ShoppingBag01) },
                    )
                }
            }
        }
    }

    if (creatingExpert || editingExpert != null) {
        ExpertEditorDialog(
            initial = editingExpert ?: Expert(icon = DEFAULT_ICON_KEY),
            isNew = editingExpert == null,
            canEditIcon = editingExpert?.let { it.id !in builtinExpertIds } ?: true,
            canEditIdentity = editingExpert?.let { it.id !in builtinExpertIds } ?: true,
            expertSkills = expertSkillInfos,
            providers = settings.providers,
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
            initial = editingTeam ?: ExpertTeam(icon = DEFAULT_ICON_KEY),
            isNew = editingTeam == null,
            canEditIcon = editingTeam?.let { it.id !in builtinTeamIds } ?: true,
            canEditIdentity = editingTeam?.let { it.id !in builtinTeamIds } ?: true,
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

    RikkaConfirmDialog(
        show = deletingExpert != null,
        title = "删除专家",
        confirmText = "删除",
        dismissText = "取消",
        onConfirm = {
            deletingExpert?.let { expert ->
                vm.updateSettings { s ->
                    s.copy(
                        experts = s.experts.filterNot { it.id == expert.id },
                        expertTeams = s.expertTeams.map { team ->
                            team.copy(expertIds = team.expertIds.filterNot { it == expert.id })
                        },
                    )
                }
            }
            deletingExpert = null
        },
        onDismiss = { deletingExpert = null },
    ) {
        Text("确定删除「${deletingExpert?.name?.ifBlank { "未命名专家" }.orEmpty()}」？专家团里的引用也会一并移除。")
    }

    RikkaConfirmDialog(
        show = deletingTeam != null,
        title = "删除专家团",
        confirmText = "删除",
        dismissText = "取消",
        onConfirm = {
            deletingTeam?.let { team ->
                vm.updateSettings { s -> s.copy(expertTeams = s.expertTeams.filterNot { it.id == team.id }) }
            }
            deletingTeam = null
        },
        onDismiss = { deletingTeam = null },
    ) {
        Text("确定删除「${deletingTeam?.name?.ifBlank { "未命名专家团" }.orEmpty()}」？只会解散这个团，成员专家仍保留。")
    }

    RikkaConfirmDialog(
        show = confirmReset,
        title = "恢复内置专家",
        confirmText = "恢复",
        dismissText = "取消",
        onConfirm = {
            confirmReset = false
            vm.updateSettings { it.seedBuiltinExperts().resetBuiltinExperts() }
        },
        onDismiss = { confirmReset = false },
    ) {
        Text("内置专家和专家团的提示词、成员、图标会还原成默认；你自己新建的专家、团，以及你加进内置团的自建成员都保留。")
    }
}

@Composable
private fun EmptyHint(text: String) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
private fun ExpertRow(
    expert: Expert,
    modelName: String?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        onClick = onEdit,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExpertIconBadge(icon = expert.icon, modifier = Modifier.size(40.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = expert.name.ifBlank { "未命名专家" },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        if (expert.description.isNotBlank()) append(expert.description).append(" · ")
                        append(modelName ?: "跟随会话模型")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ItemActionMenu(
                actions = listOf(
                    ItemAction(
                        text = "编辑",
                        icon = HugeIcons.Edit03,
                        onClick = onEdit,
                    ),
                    ItemAction(
                        text = "删除",
                        icon = HugeIcons.Delete01,
                        destructive = true,
                        onClick = onDelete,
                    ),
                ),
            )
        }
    }
}

@Composable
private fun TeamRow(
    team: ExpertTeam,
    memberCount: Int,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        onClick = onEdit,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExpertIconBadge(icon = team.icon, modifier = Modifier.size(40.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = team.name.ifBlank { "未命名专家团" },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        if (team.description.isNotBlank()) append(team.description).append(" · ")
                        append("$memberCount 位专家")
                        if (team.leadPrompt.isNotBlank()) append(" · 已设流程")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ItemActionMenu(
                actions = listOf(
                    ItemAction(
                        text = "编辑",
                        icon = HugeIcons.Edit03,
                        onClick = onEdit,
                    ),
                    ItemAction(
                        text = "删除",
                        icon = HugeIcons.Delete01,
                        destructive = true,
                        onClick = onDelete,
                    ),
                ),
            )
        }
    }
}

/** 点击头像弹出的图标选择框 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IconPickerDialog(
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择图标") },
        text = {
            FlowRow(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EXPERT_ICON_OPTIONS.forEach { option ->
                    val isSelected = option.key == selected
                    Box(
                        modifier = Modifier
                            .size(44.dp)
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
                            .clickable {
                                onSelect(option.key)
                                onDismiss()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        ExpertIconBadge(icon = option.key, modifier = Modifier.size(32.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExpertEditorDialog(
    initial: Expert,
    isNew: Boolean,
    canEditIcon: Boolean,
    canEditIdentity: Boolean = true,
    expertSkills: List<me.rerere.rikkahub.data.skills.ExpertSkillInfo>,
    providers: List<ProviderSetting>,
    onDismiss: () -> Unit,
    onSave: (Expert) -> Unit,
) {
    var icon by remember { mutableStateOf(initial.icon.ifBlank { DEFAULT_ICON_KEY }) }
    var showIconPicker by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var systemPrompt by remember { mutableStateOf(initial.systemPrompt) }
    var chatModelId by remember { mutableStateOf(initial.chatModelId) }
    var reasoningLevel by remember { mutableStateOf(initial.reasoningLevel) }
    // null = 继承会话助手
    var inheritTools by remember { mutableStateOf(initial.localTools == null) }
    var tools by remember { mutableStateOf(initial.localTools?.toSet() ?: EXPERT_TOOL_LABELS.map { it.first }.toSet()) }
    var skills by remember { mutableStateOf(initial.enabledSkills.orEmpty()) }
    var previewSkill by remember { mutableStateOf<me.rerere.rikkahub.data.skills.ExpertSkillInfo?>(null) }
    val modelState = rememberModelListState(
        modelId = chatModelId,
        providers = providers,
        type = ModelType.CHAT,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新建专家" else "编辑专家") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .imePadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    ExpertIconBadge(
                        icon = icon,
                        modifier = Modifier
                            .size(56.dp)
                            .then(if (canEditIcon) Modifier.clickable { showIconPicker = true } else Modifier),
                    )
                }
                if (canEditIcon) {
                    Text(
                        text = "点击头像更换图标",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!canEditIdentity) {
                    Text(
                        text = "内置专家：名称、描述和提示词不可修改",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    enabled = canEditIdentity,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("一句话描述，编排者据此决定派给谁") },
                    minLines = 2,
                    enabled = canEditIdentity,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("系统提示词（专家自己的角色与要求）") },
                    minLines = 4,
                    enabled = canEditIdentity,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp),
                )
                Text("模型", style = MaterialTheme.typography.titleSmall)
                ModelField(
                    model = chatModelId?.let { providers.findModelById(it) },
                    onClick = { modelState.open() },
                    placeholder = "跟随会话模型",
                    onClear = { chatModelId = null },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "深度思考",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    ReasoningButton(
                        reasoningLevel = reasoningLevel,
                        onUpdateReasoningLevel = { reasoningLevel = it },
                    )
                }
                ToggleRow(
                    title = "继承会话助手的工具",
                    subtitle = if (inheritTools) "会话开了什么工具，专家就能用什么" else "只在下面勾选的工具里选",
                    checked = inheritTools,
                    onCheckedChange = { inheritTools = it },
                )
                if (!inheritTools) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        EXPERT_TOOL_LABELS.forEach { (option, label) ->
                            FilterChipItem(
                                selected = option in tools,
                                label = label,
                                onClick = {
                                    tools = if (option in tools) tools - option else tools + option
                                },
                            )
                        }
                    }
                }

                Text(
                    text = "技能（已选 ${expertSkills.count { it.name in skills }} / 共 ${expertSkills.size}）",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (expertSkills.isEmpty()) {
                    Text(
                        text = "还没有安装技能。技能在「设置 → 专家」页右上角的技能市场里安装，装好后所有专家都能在这里勾选。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    expertSkills.forEach { info ->
                        ExpertSkillRow(
                            info = info,
                            checked = info.name in skills,
                            onToggle = {
                                skills = if (info.name in skills) skills - info.name else skills + info.name
                            },
                            onShowDetail = { previewSkill = info },
                        )
                    }
                }

                Text(
                    text = "专家看不到对话历史，只会收到派发的任务说明。",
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
                            icon = icon,
                            name = name.trim(),
                            description = description.trim(),
                            systemPrompt = systemPrompt,
                            chatModelId = chatModelId,
                            reasoningLevel = reasoningLevel,
                            localTools = if (inheritTools) null else tools.toList(),
                            // 只保留当前仍安装的技能，卸载过的不会被悄悄写回
                            enabledSkills = skills.filter { name -> expertSkills.any { it.name == name } }.toSet(),
                        )
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )

    previewSkill?.let { info ->
        SkillPreviewDialog(
            info = info,
            onDismiss = { previewSkill = null },
        )
    }

    if (showIconPicker) {
        IconPickerDialog(
            selected = icon,
            onSelect = { icon = it },
            onDismiss = { showIconPicker = false },
        )
    }

    ModelListSheet(
        state = modelState,
        onSelect = { chatModelId = it.id },
    )
}

@Composable
private fun FilterChipItem(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    androidx.compose.material3.FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        shape = RoundedCornerShape(50),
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
internal fun TeamEditorDialog(
    initial: ExpertTeam,
    isNew: Boolean,
    canEditIcon: Boolean,
    canEditIdentity: Boolean = true,
    experts: List<Expert>,
    onDismiss: () -> Unit,
    onSave: (ExpertTeam) -> Unit,
) {
    var icon by remember { mutableStateOf(initial.icon.ifBlank { DEFAULT_ICON_KEY }) }
    var showIconPicker by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var leadPrompt by remember { mutableStateOf(initial.leadPrompt) }
    var members by remember { mutableStateOf(initial.expertIds.toSet()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新建专家团" else "编辑专家团") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .imePadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    ExpertIconBadge(
                        icon = icon,
                        modifier = Modifier
                            .size(56.dp)
                            .then(if (canEditIcon) Modifier.clickable { showIconPicker = true } else Modifier),
                    )
                }
                if (canEditIcon) {
                    Text(
                        text = "点击头像更换图标",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!canEditIdentity) {
                    Text(
                        text = "内置专家团：名称、描述和主理人提示词不可修改",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    enabled = canEditIdentity,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("描述") },
                    enabled = canEditIdentity,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = leadPrompt,
                    onValueChange = { leadPrompt = it },
                    label = { Text("主理人提示词 / 团队流程（可选）") },
                    placeholder = {
                        Text("例：先做工作流路由，再按 产品→设计→实现→测试 派发；每阶段检查产出，不合格退回重做")
                    },
                    minLines = 4,
                    enabled = canEditIdentity,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp),
                )
                Text("成员（召唤时一次加入勾选的专家）", style = MaterialTheme.typography.titleSmall)
                if (experts.isEmpty()) {
                    Text(
                        text = "还没有专家可以加入",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    experts.forEach { expert ->
                        val selected = expert.id in members
                        Surface(
                            onClick = {
                                members = if (selected) members - expert.id else members + expert.id
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                ExpertIconBadge(icon = expert.icon, modifier = Modifier.size(28.dp))
                                Text(
                                    text = expert.name.ifBlank { "未命名专家" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = HugeIcons.CheckmarkCircle02,
                                        contentDescription = "已选中",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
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
                            leadPrompt = leadPrompt.trim(),
                        )
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )

    if (showIconPicker) {
        IconPickerDialog(
            selected = icon,
            onSelect = { icon = it },
            onDismiss = { showIconPicker = false },
        )
    }
}

/** 编辑专家时的技能行：一行一个，显示中文名/描述/分类，点整行勾选，点「详情」看 SKILL.md */
@Composable
private fun ExpertSkillRow(
    info: me.rerere.rikkahub.data.skills.ExpertSkillInfo,
    checked: Boolean,
    onToggle: () -> Unit,
    onShowDetail: () -> Unit,
) {
    Surface(
        onClick = onToggle,
        shape = RoundedCornerShape(16.dp),
        color = if (checked) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        contentColor = if (checked) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = info.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (info.description.isNotBlank()) {
                    Text(
                        text = info.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (info.domain.isNotBlank()) {
                    Text(
                        text = SkillMarket.domainLabel(info.domain),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            if (checked) {
                Icon(
                    imageVector = HugeIcons.CheckmarkCircle02,
                    contentDescription = "已选中",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            TextButton(onClick = onShowDetail) { Text("详情") }
        }
    }
}

/** 技能详情：中文名、描述、分类和 SKILL.md 原文（本地读，不联网） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillPreviewDialog(
    info: me.rerere.rikkahub.data.skills.ExpertSkillInfo,
    onDismiss: () -> Unit,
) {
    val skillManager: SkillManager = koinInject()
    var skillMd by remember(info.name) { mutableStateOf("") }
    LaunchedEffect(info.name) {
        skillMd = withContext(Dispatchers.IO) { skillManager.readExpertSkillMd(info.name) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(info.displayName) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (info.description.isNotBlank()) {
                    Text(
                        text = info.description,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (info.domain.isNotBlank()) {
                    Text(
                        text = "分类：${SkillMarket.domainLabel(info.domain)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = skillMd.ifBlank { "（没有 SKILL.md 内容）" },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}
