package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.data.skills.ExpertSkillInfo
import me.rerere.rikkahub.data.skills.ExpertSkillMarketMeta
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMarket
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject

/**
 * 技能市场（skills.cherryin.ai）：左边逛市场，右边看已安装。
 *
 * 支持按名称/作者/标签搜索、分类、只看支持移动端、只看企业版、排序（最热/最新/名称），
 * 详情里看 SKILL.md 预览与安装进度。安装的技能放在专家专用技能目录，所有专家都能在编辑页勾选。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingExpertMarketPage() {
    val market: SkillMarket = koinInject()
    val skillManager: SkillManager = koinInject()
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<String?>(null) }
    var mobileOnly by remember { mutableStateOf(false) }
    var enterpriseOnly by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(SkillMarket.Sort.POPULAR) }
    var categories by remember { mutableStateOf<List<SkillMarket.Category>>(emptyList()) }

    var marketItems by remember { mutableStateOf<List<SkillMarket.Item>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<SkillMarket.Detail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    // 详情请求序号：关上弹窗后迟到的响应作废，不会把弹窗又顶出来
    var detailRequest by remember { mutableStateOf(0) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    // 安装进度：0..1（下载阶段；未知总长时为 null 用不定进度）
    var downloadFraction by remember { mutableStateOf<Float?>(null) }
    var installStage by remember { mutableStateOf<String?>(null) }

    val installedVersion by skillManager.expertSkillsVersion.collectAsState()
    val installedInfos = remember(installedVersion) { skillManager.listExpertSkillInfos() }
    val installedIds = remember(installedInfos) { installedInfos.mapNotNull { it.marketId }.toSet() }
    val installedNameByMarketId = remember(installedInfos) {
        installedInfos.mapNotNull { info -> info.marketId?.let { it to info.name } }.toMap()
    }

    LaunchedEffect(Unit) {
        categories = runCatching { market.categories() }.getOrDefault(emptyList())
    }

    LaunchedEffect(query, category, mobileOnly, enterpriseOnly, sort) {
        // 输入防抖，避免每敲一个字就打一次请求
        if (query.isNotEmpty()) delay(300)
        loading = true
        error = null
        try {
            val page = market.search(
                query = query.trim(),
                category = category,
                sort = sort,
                mobileOnly = mobileOnly,
                enterpriseOnly = enterpriseOnly,
            )
            marketItems = page.items
            total = page.total
            nextCursor = page.nextCursor
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 搜索词/筛选变了会取消上一次请求，这不是错误，交给新协程继续
            throw e
        } catch (e: Throwable) {
            error = e.message ?: "加载失败"
        } finally {
            // 被取消时不要改 loading，新协程会接管
            if (isActive) loading = false
        }
    }

    fun loadMore() {
        val cursor = nextCursor ?: return
        if (loadingMore) return
        loadingMore = true
        scope.launch {
            try {
                val page = market.search(
                    query = query.trim(),
                    category = category,
                    cursor = cursor,
                    sort = sort,
                    mobileOnly = mobileOnly,
                    enterpriseOnly = enterpriseOnly,
                )
                // 等待期间搜索/筛选变了：这一页属于旧条件，丢掉，不把旧结果拼进新列表
                if (nextCursor != cursor) return@launch
                // 按 id 去重：重复 key 会让列表崩
                marketItems = (marketItems + page.items).distinctBy { it.id }
                nextCursor = page.nextCursor
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                message = "加载更多失败：${e.message ?: "未知错误"}"
            } finally {
                loadingMore = false
            }
        }
    }

    fun openDetail(item: SkillMarket.Item) {
        val request = ++detailRequest
        detailLoading = true
        detail = null
        scope.launch {
            val result = runCatching { market.detail(item.id) }
            if (request != detailRequest) return@launch
            result
                .onSuccess { detail = it }
                .onFailure { message = it.message ?: "详情加载失败" }
            detailLoading = false
        }
    }

    fun startInstall(item: SkillMarket.Item, skill: SkillMarket.Detail) {
        if (busyId != null) return
        busyId = item.id
        downloadFraction = 0f
        installStage = "下载中"
        scope.launch {
            val result = runCatching {
                val bytes = market.download(item.id) { loaded, totalBytes ->
                    withContext(Dispatchers.Main) {
                        downloadFraction = if (totalBytes > 0) {
                            (loaded.toFloat() / totalBytes).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                        if (totalBytes > 0) {
                            installStage = "下载中 ${(loaded * 100L / totalBytes).coerceIn(0L, 100L)}%"
                        }
                    }
                }
                withContext(Dispatchers.Main) { installStage = "解压安装中…" }
                skillManager.installExpertSkill(
                    zipBytes = bytes,
                    meta = ExpertSkillMarketMeta(
                        id = item.id,
                        name = item.name.text(),
                        description = skill.description.text(),
                        domain = skill.domain,
                    ),
                ).getOrThrow()
            }
            message = result.fold(
                onSuccess = { "已安装：${item.name.text()}" },
                onFailure = { "安装失败：${it.message ?: "未知错误"}" },
            )
            busyId = null
            installStage = null
            downloadFraction = null
            if (result.isSuccess) {
                detailRequest++
                detail = null
            }
        }
    }

    fun uninstallByName(name: String, displayName: String) {
        if (busyId != null) return
        busyId = "skill:$name"
        scope.launch {
            val ok = skillManager.uninstallExpertSkill(name)
            message = if (ok) "已卸载：$displayName" else "卸载失败"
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 12.dp)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("搜索名称 / 作者 / 标签") },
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

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "all") {
                    FilterChip(
                        selected = category == null,
                        onClick = { category = null },
                        label = { Text("全部") },
                        shape = RoundedCornerShape(50),
                    )
                }
                items(categories.filter { it.count > 0 }, key = { it.id }) { cat ->
                    FilterChip(
                        selected = category == cat.id,
                        onClick = { category = if (category == cat.id) null else cat.id },
                        label = { Text(SkillMarket.categoryLabel(cat.id)) },
                        shape = RoundedCornerShape(50),
                    )
                }
            }

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "mobile") {
                    FilterChip(
                        selected = mobileOnly,
                        onClick = { mobileOnly = !mobileOnly },
                        label = { Text("支持移动端") },
                        shape = RoundedCornerShape(50),
                    )
                }
                item(key = "enterprise") {
                    FilterChip(
                        selected = enterpriseOnly,
                        onClick = { enterpriseOnly = !enterpriseOnly },
                        label = { Text("企业版") },
                        shape = RoundedCornerShape(50),
                    )
                }
                items(listOf(SkillMarket.Sort.POPULAR, SkillMarket.Sort.NEWEST, SkillMarket.Sort.NAME), key = { it.api }) { s ->
                    FilterChip(
                        selected = sort == s,
                        onClick = { sort = s },
                        label = { Text(s.label) },
                        shape = RoundedCornerShape(50),
                    )
                }
            }

            message?.let { text ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { message = null }) { Text("知道了") }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 左列：市场列表
                Column(modifier = Modifier.weight(0.58f).fillMaxHeight()) {
                    Text(
                        text = if (loading) "搜索中…" else "共 $total 个技能",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 24.dp),
                    ) {
                        if (error != null) {
                            item(key = "error") {
                                EmptyCard("加载失败：${error}\n检查网络后再试一次。")
                            }
                        }
                        items(marketItems, key = { it.id }) { item ->
                            MarketCard(
                                item = item,
                                installed = item.id in installedIds,
                                busy = busyId == item.id,
                                progress = downloadFraction,
                                stage = installStage,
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

                // 右列：已安装
                Column(modifier = Modifier.weight(0.42f).fillMaxHeight()) {
                    Text(
                        text = "已安装 ${installedInfos.size}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 24.dp),
                    ) {
                        if (installedInfos.isEmpty()) {
                            item(key = "installed_empty") { EmptyCard("还没有安装技能") }
                        }
                        items(installedInfos, key = { it.name }) { info ->
                            InstalledCard(
                                info = info,
                                busy = busyId == "skill:${info.name}",
                                onUninstall = { uninstallByName(info.name, info.displayName) },
                            )
                        }
                    }
                }
            }
        }
    }

    val currentDetail = detail
    if (currentDetail != null || detailLoading) {
        ModalBottomSheet(
            onDismissRequest = {
                detailRequest++
                detail = null
                detailLoading = false
            },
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
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (currentDetail == null) {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    val installed = currentDetail.id in installedIds
                    val busy = busyId == currentDetail.id
                    Text(
                        text = currentDetail.name.text().ifBlank { currentDetail.id },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    BadgeRow(
                        curated = currentDetail.isCurated,
                        mobile = currentDetail.supportsMobile,
                        enterprise = currentDetail.isEnterprise,
                        domain = SkillMarket.domainLabel(currentDetail.domain),
                    )
                    Text(
                        text = buildString {
                            if (currentDetail.author.isNotBlank()) append(currentDetail.author).append(" · ")
                            append("${currentDetail.downloads} 次使用")
                            if (currentDetail.version.isNotBlank()) append(" · v${currentDetail.version}")
                            if (currentDetail.packageSize > 0) {
                                append(" · ${"%.1f".format(currentDetail.packageSize / 1024f / 1024f)}MB")
                            }
                            if (currentDetail.releaseDate.isNotBlank()) append(" · ${currentDetail.releaseDate}")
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
                    if (currentDetail.tags.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            currentDetail.tags.forEach { tag ->
                                Text(
                                    text = "#$tag",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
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
                                .heightIn(max = 240.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                        )
                    }
                    if (busy && installStage != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = installStage ?: "安装中…",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            ProgressBar(fraction = downloadFraction)
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (installed) {
                                OutlinedButton(
                                    enabled = busyId == null,
                                    onClick = {
                                        // 详情只有市场 id，落库用的是技能目录名，从已安装列表里反查
                                        installedNameByMarketId[currentDetail.id]?.let { name ->
                                            uninstallByName(name, currentDetail.name.text())
                                        }
                                    },
                                ) { Text("卸载") }
                                TextButton(onClick = { detail = null }) { Text("关闭") }
                            } else {
                                TextButton(onClick = { detail = null }) { Text("取消") }
                                Button(
                                    enabled = busyId == null && currentDetail.hasPackage,
                                    onClick = {
                                        val item = marketItems.firstOrNull { it.id == currentDetail.id }
                                            ?: SkillMarket.Item(
                                                id = currentDetail.id,
                                                name = currentDetail.name,
                                                description = currentDetail.description,
                                                domain = currentDetail.domain,
                                            )
                                        startInstall(item, currentDetail)
                                    },
                                ) {
                                    Icon(HugeIcons.Download01, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("  安装")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BadgeRow(
    curated: Boolean,
    mobile: Boolean,
    enterprise: Boolean,
    domain: String,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (curated) BadgeText("精选", MaterialTheme.colorScheme.tertiary)
        if (mobile) BadgeText("支持移动端", MaterialTheme.colorScheme.primary)
        if (enterprise) BadgeText("企业版", MaterialTheme.colorScheme.secondary)
        if (domain.isNotBlank()) BadgeText(domain, MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun BadgeText(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.12f),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ProgressBar(fraction: Float?, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        val f = fraction
        if (f != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(f.coerceIn(0f, 1f))
                    .height(6.dp)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

@Composable
private fun MarketCard(
    item: SkillMarket.Item,
    installed: Boolean,
    busy: Boolean,
    progress: Float?,
    stage: String?,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = item.name.text().ifBlank { item.id },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.description.text(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.isCurated || item.supportsMobile || item.isEnterprise) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (item.isCurated) MiniBadge("精选", MaterialTheme.colorScheme.tertiary)
                    if (item.supportsMobile) MiniBadge("移动端", MaterialTheme.colorScheme.primary)
                    if (item.isEnterprise) MiniBadge("企业版", MaterialTheme.colorScheme.secondary)
                }
            }
            Text(
                text = buildString {
                    if (item.domain.isNotBlank()) append(SkillMarket.domainLabel(item.domain)).append(" · ")
                    append("${item.downloads} 次")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
            if (busy && stage != null) {
                Text(
                    text = stage ?: "安装中…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                ProgressBar(fraction = progress)
            } else if (installed) {
                Text(
                    text = "已安装",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun MiniBadge(text: String, color: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun InstalledCard(
    info: ExpertSkillInfo,
    busy: Boolean,
    onUninstall: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CustomColors.listItemColors.containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = info.displayName,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (info.description.isNotBlank()) {
                Text(
                    text = info.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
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
            TextButton(
                enabled = !busy,
                onClick = onUninstall,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) { Text(if (busy) "卸载中…" else "卸载") }
        }
    }
}

@Composable
private fun EmptyCard(text: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CustomColors.listItemColors.containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(12.dp),
        )
    }
}
