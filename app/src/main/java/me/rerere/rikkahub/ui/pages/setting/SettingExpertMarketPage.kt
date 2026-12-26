package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.data.skills.ExpertSkillMarketMeta
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMarket
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

/**
 * 技能市场（skills.cherryin.ai）：搜索、分类浏览、安装、卸载。
 *
 * 安装的技能放在专家专用技能目录，所有专家都可以在编辑页勾选使用。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingExpertMarketPage() {
    val market: SkillMarket = koinInject()
    val skillManager: SkillManager = koinInject()
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<String?>(null) }
    var onlyInstalled by remember { mutableStateOf(false) }
    var categories by remember { mutableStateOf<List<SkillMarket.Category>>(emptyList()) }
    var marketItems by remember { mutableStateOf<List<SkillMarket.Item>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<SkillMarket.Detail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    val installedVersion by skillManager.expertSkillsVersion.collectAsState()
    val installedInfos = remember(installedVersion) { skillManager.listExpertSkillInfos() }
    val installedIds = remember(installedInfos) { installedInfos.mapNotNull { it.marketId }.toSet() }
    val installedNameByMarketId = remember(installedInfos) {
        installedInfos.mapNotNull { info -> info.marketId?.let { it to info.name } }.toMap()
    }

    LaunchedEffect(Unit) {
        categories = runCatching { market.categories() }.getOrDefault(emptyList())
    }

    LaunchedEffect(query, category) {
        // 输入防抖，避免每敲一个字就打一次请求
        if (query.isNotEmpty()) delay(300)
        loading = true
        error = null
        runCatching { market.search(query = query.trim(), category = category) }
            .onSuccess { page ->
                marketItems = page.items
                total = page.total
                nextCursor = page.nextCursor
            }
            .onFailure { error = it.message ?: "加载失败" }
        loading = false
    }

    fun loadMore() {
        val cursor = nextCursor ?: return
        if (loadingMore) return
        loadingMore = true
        scope.launch {
            runCatching { market.search(query = query.trim(), category = category, cursor = cursor) }
                .onSuccess { page ->
                    marketItems = marketItems + page.items
                    nextCursor = page.nextCursor
                }
                .onFailure { message = it.message ?: "加载更多失败" }
            loadingMore = false
        }
    }

    fun openDetail(item: SkillMarket.Item) {
        detailLoading = true
        detail = null
        scope.launch {
            runCatching { market.detail(item.id) }
                .onSuccess { detail = it }
                .onFailure { message = it.message ?: "详情加载失败" }
            detailLoading = false
        }
    }

    fun install(item: SkillMarket.Item) {
        if (busyId != null) return
        busyId = item.id
        scope.launch {
            val result = runCatching {
                val bytes = market.download(item.id)
                skillManager.installExpertSkill(
                    zipBytes = bytes,
                    meta = ExpertSkillMarketMeta(
                        id = item.id,
                        name = item.name.text(),
                        description = item.description.text(),
                        domain = item.domain,
                    ),
                ).getOrThrow()
            }
            message = result.fold(
                onSuccess = { "已安装：${item.name.text()}" },
                onFailure = { "安装失败：${it.message ?: "未知错误"}" },
            )
            busyId = null
        }
    }

    fun uninstall(item: SkillMarket.Item) {
        if (busyId != null) return
        val name = installedNameByMarketId[item.id] ?: return
        busyId = item.id
        scope.launch {
            val ok = skillManager.uninstallExpertSkill(name)
            message = if (ok) "已卸载：${item.name.text()}" else "卸载失败"
            busyId = null
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("技能市场") },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "search") {
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("搜索技能") },
                    leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(HugeIcons.Cancel01, contentDescription = "清空")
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
            }

            item(key = "categories") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item(key = "all") {
                        FilterChip(
                            selected = category == null && !onlyInstalled,
                            onClick = {
                                category = null
                                onlyInstalled = false
                            },
                            label = { Text("全部") },
                            shape = RoundedCornerShape(50),
                        )
                    }
                    item(key = "installed") {
                        FilterChip(
                            selected = onlyInstalled,
                            onClick = { onlyInstalled = !onlyInstalled },
                            label = { Text("已安装 ${installedInfos.size}") },
                            shape = RoundedCornerShape(50),
                        )
                    }
                    items(categories.filter { it.count > 0 }, key = { it.id }) { cat ->
                        FilterChip(
                            selected = category == cat.id,
                            onClick = { category = if (category == cat.id) null else cat.id },
                            label = { Text(cat.id.removePrefix("skillhub:")) },
                            shape = RoundedCornerShape(50),
                        )
                    }
                }
            }

            message?.let { text ->
                item(key = "message") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { message = null }) { Text("知道了") }
                        }
                    }
                }
            }

            if (onlyInstalled) {
                item(key = "installed_header") {
                    Text(
                        text = "已安装 ${installedInfos.size} 个技能",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (installedInfos.isEmpty()) {
                    item(key = "installed_empty") {
                        EmptyCard("还没有安装技能，在技能市场里挑一个吧。")
                    }
                }
                items(installedInfos, key = { it.name }) { info ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = CustomColors.listItemColors.containerColor,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = info.displayName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = info.description,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                enabled = busyId == null,
                                onClick = {
                                    busyId = info.name
                                    scope.launch {
                                        val ok = skillManager.uninstallExpertSkill(info.name)
                                        message = if (ok) "已卸载：${info.displayName}" else "卸载失败"
                                        busyId = null
                                    }
                                },
                            ) { Text("卸载") }
                        }
                    }
                }
            } else {
                item(key = "summary") {
                    Text(
                        text = if (loading) "搜索中…" else "共 $total 个技能",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (error != null) {
                    item(key = "error") {
                        EmptyCard("加载失败：${error}\n检查网络后再试一次。")
                    }
                }
                items(marketItems, key = { it.id }) { item ->
                    val installed = item.id in installedIds
                    SkillCard(
                        item = item,
                        installed = installed,
                        busy = busyId == item.id,
                        onClick = { openDetail(item) },
                    )
                }
                if (nextCursor != null) {
                    item(key = "more") {
                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            if (loadingMore) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            } else {
                                OutlinedButton(onClick = { loadMore() }) { Text("加载更多") }
                            }
                        }
                    }
                }
            }
        }
    }

    val currentDetail = detail
    if (currentDetail != null || detailLoading) {
        ModalBottomSheet(
            onDismissRequest = { detail = null; detailLoading = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 640.dp)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (currentDetail == null) {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    val installed = currentDetail.id in installedIds
                    Text(
                        text = currentDetail.name.text().ifBlank { currentDetail.id },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = buildString {
                            if (currentDetail.author.isNotBlank()) append(currentDetail.author).append(" · ")
                            if (currentDetail.domain.isNotBlank()) append(currentDetail.domain).append(" · ")
                            append("${currentDetail.downloads} 次使用")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (currentDetail.description.text().isNotBlank()) {
                        Text(
                            text = currentDetail.description.text(),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                    ) {
                        Text(
                            text = currentDetail.skillMd.ifBlank { "（没有 SKILL.md 预览）" },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (installed) {
                            OutlinedButton(
                                enabled = busyId == null,
                                onClick = {
                                    busyId = currentDetail.id
                                    scope.launch {
                                        val name = installedNameByMarketId[currentDetail.id]
                                        val ok = name != null && skillManager.uninstallExpertSkill(name)
                                        message = if (ok) "已卸载：${currentDetail.name.text()}" else "卸载失败"
                                        busyId = null
                                        detail = null
                                    }
                                },
                            ) { Text("卸载") }
                            TextButton(onClick = { detail = null }) { Text("关闭") }
                        } else {
                            TextButton(onClick = { detail = null }) { Text("取消") }
                            Button(
                                enabled = busyId == null && currentDetail.hasPackage,
                                onClick = {
                                    busyId = currentDetail.id
                                    scope.launch {
                                        val result = runCatching {
                                            val bytes = market.download(currentDetail.id)
                                            skillManager.installExpertSkill(
                                                zipBytes = bytes,
                                                meta = ExpertSkillMarketMeta(
                                                    id = currentDetail.id,
                                                    name = currentDetail.name.text(),
                                                    description = currentDetail.description.text(),
                                                    domain = currentDetail.domain,
                                                ),
                                            ).getOrThrow()
                                        }
                                        message = result.fold(
                                            onSuccess = { "已安装：${currentDetail.name.text()}" },
                                            onFailure = { "安装失败：${it.message ?: "未知错误"}" },
                                        )
                                        busyId = null
                                        if (result.isSuccess) detail = null
                                    }
                                },
                            ) {
                                Icon(HugeIcons.Download01, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("  安装", modifier = Modifier)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillCard(
    item: SkillMarket.Item,
    installed: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.name.text().ifBlank { item.id },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp))
                } else if (installed) {
                    Text(
                        text = "已安装",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                text = item.description.text(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    if (item.author.isNotBlank()) append(item.author).append(" · ")
                    if (item.domain.isNotBlank()) append(item.domain).append(" · ")
                    append("${item.downloads} 次使用")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun EmptyCard(text: String) {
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
