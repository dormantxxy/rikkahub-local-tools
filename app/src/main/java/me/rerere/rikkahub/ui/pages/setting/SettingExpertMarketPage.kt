package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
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
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject

/**
 * 技能市场（腾讯 SkillHub）：保留原 App 左右滑动两页（市场 / 已安装）与顶部圆点指示。
 * 市场页：固定搜索框 + 2×2 筛选（发布来源 / 场景分类 / 排序方式 / API Key），下拉用原地浮层菜单不弹窗。
 * 详情：当前页 BottomSheet 内切「概述 / 文件 / 版本历史」三个 tab，支持查看并安装指定历史版本，全程不跳转。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingExpertMarketPage() {
    val market: SkillMarket = koinInject()
    val skillManager: SkillManager = koinInject()
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })

    var query by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("all") }
    var category by remember { mutableStateOf<String?>(null) }
    var sort by remember { mutableStateOf(SkillMarket.Sort.POPULAR) }
    var apiKeyFilter by remember { mutableStateOf("all") }

    var marketItems by remember { mutableStateOf<List<SkillMarket.Item>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var isRefreshing by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }

    var detailItem by remember { mutableStateOf<SkillMarket.Item?>(null) }
    var detail by remember { mutableStateOf<SkillMarket.Detail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var detailRequest by remember { mutableStateOf(0) }
    var detailJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var searchGen by remember { mutableStateOf(0) }

    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var downloadFraction by remember { mutableStateOf<Float?>(null) }
    var installStage by remember { mutableStateOf<String?>(null) }
    var previewInstalled by remember { mutableStateOf<ExpertSkillInfo?>(null) }

    val installedVersion by skillManager.expertSkillsVersion.collectAsState()
    val installedInfos by produceState(initialValue = emptyList<ExpertSkillInfo>(), installedVersion) {
        value = withContext(Dispatchers.IO) { skillManager.listExpertSkillInfos() }
    }
    val installedIds = remember(installedInfos) { installedInfos.mapNotNull { it.marketId }.filter { it.isNotBlank() }.toSet() }
    val installedNameByMarketId = remember(installedInfos) {
        installedInfos.mapNotNull { info -> info.marketId?.let { it to info.name } }.toMap()
    }

    fun refresh() {
        if (isRefreshing) return
        isRefreshing = true
        refreshTick++
    }

    LaunchedEffect(query, category, source, sort, apiKeyFilter, refreshTick) {
        searchGen++
        val gen = searchGen
        val refreshing = isRefreshing
        if (query.isNotEmpty() && !refreshing) delay(350)
        loading = !refreshing
        error = null
        try {
            val page = market.search(
                query = query.trim(),
                category = category,
                sort = sort,
                source = source,
                apiKey = apiKeyFilter,
                limit = 24,
            )
            if (!isActive) return@LaunchedEffect
            if (gen != searchGen) return@LaunchedEffect
            marketItems = page.items.distinctBy { it.id }
            total = page.total
            nextCursor = page.nextCursor
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!isActive) return@LaunchedEffect
            if (refreshing) message = "刷新失败：${e.message ?: "未知错误"}"
            else error = e.message ?: "加载失败"
        } finally {
            if (isActive) {
                loading = false
                if (refreshing) isRefreshing = false
            }
        }
    }

    fun loadMore() {
        val cursor = nextCursor ?: return
        if (loadingMore) return
        val gen = searchGen
        loadingMore = true
        scope.launch {
            try {
                val page = market.search(
                    query = query.trim(),
                    category = category,
                    cursor = cursor,
                    sort = sort,
                    source = source,
                    apiKey = apiKeyFilter,
                    limit = 24,
                )
                if (gen != searchGen || nextCursor != cursor) return@launch
                marketItems = (marketItems + page.items).distinctBy { it.id }
                nextCursor = page.nextCursor
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                message = "加载更多失败：${e.message ?: "未知错误"}"
            } finally {
                loadingMore = false
            }
        }
    }

    fun openDetail(item: SkillMarket.Item) {
        detailJob?.cancel()
        val req = ++detailRequest
        detailItem = item
        detail = null
        detailLoading = true
        detailJob = scope.launch {
            try {
                val loaded = market.detail(item.id)
                if (req != detailRequest) return@launch
                detail = loaded
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (req == detailRequest) message = "详情加载失败：${e.message ?: "未知错误"}"
            } finally {
                if (req == detailRequest) detailLoading = false
            }
        }
    }

    fun startInstall(item: SkillMarket.Item, version: String?, onDone: (Boolean, String) -> Unit) {
        if (busyId != null) return
        busyId = item.id
        downloadFraction = 0f
        installStage = "下载中…"
        scope.launch {
            val result = runCatching {
                val bytes = market.download(item.id, version = version) { loaded, totalBytes ->
                    withContext(Dispatchers.Main) {
                        downloadFraction = if (totalBytes > 0) (loaded.toFloat() / totalBytes).coerceIn(0f, 1f) else null
                    }
                }
                withContext(Dispatchers.Main) {
                    installStage = "解压安装中…"
                    downloadFraction = null
                }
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
            try {
                result.fold(
                    onSuccess = { name -> message = "已安装：$name" },
                    onFailure = { e -> if (e !is CancellationException) message = "安装失败：${e.message ?: "未知错误"}" },
                )
                onDone(result.isSuccess, result.exceptionOrNull()?.message.orEmpty())
            } finally {
                busyId = null
                installStage = null
                downloadFraction = null
            }
        }
    }

    fun uninstallByName(name: String, displayName: String, onResult: (Boolean) -> Unit = {}) {
        if (busyId != null) return
        busyId = "skill:$name"
        scope.launch {
            try {
                val ok = skillManager.uninstallExpertSkill(name)
                message = if (ok) "已卸载：$displayName" else "卸载失败"
                onResult(ok)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                message = "卸载失败：${e.message ?: "未知错误"}"
            } finally {
                busyId = null
            }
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
                .imePadding(),
        ) {
            message?.let { text ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(text = text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { message = null }) { Text("知道了") }
                    }
                }
            }

            // 顶部两个小圆点，只指示当前页不可点
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(2) { index ->
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 3.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(
                                if (pagerState.currentPage == index) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,
                            ),
                    )
                }
            }

            HorizontalPager(state = pagerState, modifier = Modifier.weight(1f).fillMaxWidth()) { page ->
                if (page == 0) {
                    // 第 1 页：市场（固定搜索框 + 2×2 筛选 + 列表）
                    Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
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
                            shape = RoundedCornerShape(16.dp),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceBright,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceBright,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                            ),
                        )

                        // 2×2 下拉网格：方案 B，点开是 DropdownMenu 原地浮层菜单（不弹窗）
                        val catLabel = category?.let { SkillMarket.categoryLabel(it) } ?: "全部分类"
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterMenuButton(
                                label = when (source) {
                                    "clawhub" -> "ClawHub"
                                    "community" -> "SkillHub"
                                    else -> "所有来源"
                                },
                                active = source != "all",
                                modifier = Modifier.weight(1f),
                            ) { dismiss ->
                                MarketMenuItem("所有来源", source == "all") { source = "all"; dismiss() }
                                MarketMenuItem("ClawHub", source == "clawhub") { source = "clawhub"; dismiss() }
                                MarketMenuItem("SkillHub", source == "community") { source = "community"; dismiss() }
                            }
                            FilterMenuButton(
                                label = catLabel,
                                active = category != null,
                                modifier = Modifier.weight(1f),
                            ) { dismiss ->
                                MarketMenuItem("全部分类", category == null) { category = null; dismiss() }
                                SkillMarket.FIXED_CATEGORIES.forEach { (key, label) ->
                                    MarketMenuItem(label, category == key) { category = key; dismiss() }
                                }
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterMenuButton(
                                label = sort.label,
                                active = sort != SkillMarket.Sort.POPULAR,
                                modifier = Modifier.weight(1f),
                            ) { dismiss ->
                                SkillMarket.Sort.entries.forEach { s ->
                                    MarketMenuItem(s.label, sort == s) { sort = s; dismiss() }
                                }
                            }
                            FilterMenuButton(
                                label = when (apiKeyFilter) {
                                    "required" -> "需要 API Key"
                                    "none" -> "无需 API Key"
                                    else -> "API Key（不限）"
                                },
                                active = apiKeyFilter != "all",
                                modifier = Modifier.weight(1f),
                            ) { dismiss ->
                                MarketMenuItem("API Key（不限）", apiKeyFilter == "all") { apiKeyFilter = "all"; dismiss() }
                                MarketMenuItem("需要 API Key", apiKeyFilter == "required") { apiKeyFilter = "required"; dismiss() }
                                MarketMenuItem("无需 API Key", apiKeyFilter == "none") { apiKeyFilter = "none"; dismiss() }
                            }
                        }

                        Text(
                            text = if (loading) "搜索中…" else "共 $total 个技能",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        PullToRefreshBox(
                            isRefreshing = isRefreshing,
                            onRefresh = { refresh() },
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        ) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(bottom = 24.dp),
                            ) {
                                if (error != null) {
                                    item(key = "state:error") {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            EmptyCard("加载失败：$error\n检查网络后再试一次。")
                                            OutlinedButton(onClick = { refresh() }, modifier = Modifier.fillMaxWidth()) { Text("重试") }
                                        }
                                    }
                                }
                                if (loading && marketItems.isEmpty() && error == null) {
                                    item(key = "state:loading") {
                                        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                                        }
                                    }
                                }
                                if (!loading && marketItems.isEmpty() && error == null) {
                                    item(key = "state:empty") { EmptyCard("没有找到匹配的技能") }
                                }
                                items(marketItems, key = { it.id }) { item ->
                                    MarketCard(
                                        item = item,
                                        installed = item.id in installedIds,
                                        onClick = { openDetail(item) },
                                    )
                                }
                                if (nextCursor != null && error == null) {
                                    item(key = "state:more") {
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
                } else {
                    // 第 2 页：已安装（保留原功能）
                    Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "已安装 ${installedInfos.size} 个技能",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            if (installedInfos.isEmpty()) {
                                item(key = "installed_empty") { EmptyCard("还没有安装技能，右滑回市场逛一逛") }
                            }
                            items(installedInfos, key = { it.name }) { info ->
                                InstalledCard(
                                    info = info,
                                    busy = busyId == "skill:${info.name}",
                                    onClick = { previewInstalled = info },
                                    onUninstall = { uninstallByName(info.name, info.displayName) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 详情 BottomSheet：概述 / 文件 / 版本历史 三 tab 内部切换，不跳转
    detailItem?.let { item ->
        SkillDetailSheet(
            item = item,
            detail = detail,
            loading = detailLoading,
            market = market,
            installedIds = installedIds,
            installedNameByMarketId = installedNameByMarketId,
            installBusy = busyId == item.id,
            busyAny = busyId != null,
            installStage = installStage,
            downloadFraction = downloadFraction,
            onInstall = { version, onDone -> startInstall(item, version, onDone) },
            onUninstall = { marketId ->
                installedNameByMarketId[marketId]?.let { name -> uninstallByName(name, item.name.text()) }
            },
            onDismiss = {
                detailJob?.cancel()
                detailRequest++
                detailItem = null
                detail = null
                detailLoading = false
            },
        )
    }

    // 已安装技能本地预览
    previewInstalled?.let { info ->
        var skillMd by remember(info.name) { mutableStateOf("") }
        LaunchedEffect(info.name) {
            skillMd = withContext(Dispatchers.IO) { skillManager.readExpertSkillMd(info.name) }
        }
        ModalBottomSheet(
            onDismissRequest = { previewInstalled = null },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp).navigationBarsPadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val busy = busyId == "skill:${info.name}"
                Text(text = info.displayName, style = MaterialTheme.typography.titleLarge)
                if (info.domain.isNotBlank()) {
                    BadgeText(SkillMarket.domainLabel(info.domain), MaterialTheme.colorScheme.outline)
                }
                if (info.description.isNotBlank()) {
                    Text(text = info.description, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                ) {
                    Column(
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                    ) {
                        MaterialMarkdown(
                            content = SkillMarket.stripFrontmatter(skillMd).ifBlank { "（没有 SKILL.md 内容）" },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = busyId == null, onClick = { uninstallByName(info.name, info.displayName) { ok -> if (ok) previewInstalled = null } }) {
                        Text(if (busy) "卸载中…" else "卸载")
                    }
                    TextButton(onClick = { previewInstalled = null }) { Text("关闭") }
                }
            }
        }
    }
}

/** 页面内浮层下拉按钮（Material 3 主题色 DropdownMenu，非弹窗） */
@Composable
private fun FilterMenuButton(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("▾", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            content { expanded = false }
        }
    }
}

@Composable
private fun MarketMenuItem(label: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            )
        },
        leadingIcon = {
            if (selected) Text("✓", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            else Spacer(modifier = Modifier.width(14.dp))
        },
        onClick = onClick,
    )
}

@Composable
private fun SkillDetailSheet(
    item: SkillMarket.Item,
    detail: SkillMarket.Detail?,
    loading: Boolean,
    market: SkillMarket,
    installedIds: Set<String>,
    installedNameByMarketId: Map<String, String>,
    installBusy: Boolean,
    busyAny: Boolean,
    installStage: String?,
    downloadFraction: Float?,
    onInstall: (version: String?, onDone: (Boolean, String) -> Unit) -> Unit,
    onUninstall: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var tab by remember(item.id) { mutableStateOf("overview") }
    val latestVersion = detail?.version ?: item.version
    var selectedVersion by remember(item.id) { mutableStateOf(item.version) }

    // 概述正文：最新版直接用 detail.skillMd；选历史版本时单独拉取
    var overviewMd by remember(item.id) { mutableStateOf(detail?.skillMd.orEmpty()) }
    var overviewLoading by remember(item.id) { mutableStateOf(true) }
    LaunchedEffect(detail?.skillMd, selectedVersion, latestVersion, loading) {
        if (selectedVersion == latestVersion || selectedVersion.isBlank()) {
            overviewMd = detail?.skillMd.orEmpty()
            overviewLoading = loading
        } else {
            overviewLoading = true
            try {
                overviewMd = market.detail(item.id, version = selectedVersion).skillMd
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                overviewMd = ""
            } finally {
                overviewLoading = false
            }
        }
    }

    // 版本列表按需加载一次
    var versions by remember(item.id) { mutableStateOf<List<SkillMarket.VersionInfo>>(emptyList()) }
    var versionsLoaded by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id, tab == "versions") {
        if (tab == "versions" && !versionsLoaded) {
            try {
                versions = market.versions(item.id)
                versionsLoaded = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                versions = emptyList()
            }
        }
    }

    // 文件列表与文件内容
    var filesList by remember(item.id, selectedVersion) { mutableStateOf<List<SkillMarket.FileEntry>>(emptyList()) }
    var filesLoading by remember(item.id, selectedVersion) { mutableStateOf(false) }
    var openFilePath by remember(item.id, selectedVersion) { mutableStateOf<String?>(null) }
    var openFileContent by remember(item.id, selectedVersion) { mutableStateOf("") }
    var fileContentLoading by remember(item.id, selectedVersion) { mutableStateOf(false) }

    var filesLoaded by remember(item.id, selectedVersion) { mutableStateOf(false) }
    LaunchedEffect(item.id, selectedVersion, tab == "files") {
        if (tab == "files" && !filesLoaded) {
            filesLoading = true
            try {
                filesList = market.files(item.id, version = selectedVersion)
                filesLoaded = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                filesList = emptyList()
            } finally {
                filesLoading = false
            }
        }
    }
    LaunchedEffect(item.id, selectedVersion, openFilePath) {
        val p = openFilePath
        if (p != null) {
            fileContentLoading = true
            try {
                openFileContent = market.fileContent(item.id, p, version = selectedVersion)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                openFileContent = "读取失败：${e.message ?: "未知错误"}"
            } finally {
                fileContentLoading = false
            }
        } else {
            openFileContent = ""
            fileContentLoading = false
        }
    }

    val verList = if (versions.isNotEmpty()) versions else emptyList()
    val currentVerForSecurity = verList.firstOrNull { it.version == selectedVersion }?.securityTags
    val securityTags = if (!currentVerForSecurity.isNullOrEmpty()) currentVerForSecurity else (detail?.securityTags ?: emptyList())
    val installed = item.id in installedIds
    val categoryLabel = (detail?.domain ?: item.domain).let { SkillMarket.categoryLabel(it) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 680.dp).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 头部：图标 + 名称 + 元信息
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SkillIcon(iconUrl = detail?.iconUrl ?: item.iconUrl, name = item.name.text())
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name.text().ifBlank { item.id },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sub = buildString {
                        if (item.author.isNotBlank()) append(item.author).append(" · ")
                        append("v${selectedVersion.ifBlank { item.version }}")
                        if (latestVersion.isNotBlank() && selectedVersion == latestVersion) append("（最新）")
                    }
                    Text(text = sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // 徽章行（App 主题色小胶囊）
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (categoryLabel.isNotBlank()) BadgeText(categoryLabel, MaterialTheme.colorScheme.outline)
                BadgeText(detail?.sourceLabel?.ifBlank { item.sourceLabel } ?: item.sourceLabel.ifBlank { "SkillHub" }, MaterialTheme.colorScheme.secondary)
                if (item.requiresApiKey) BadgeText("需配置 API Key", MaterialTheme.colorScheme.tertiary)
                if (item.isPaid) BadgeText("Pay Skill", MaterialTheme.colorScheme.primary)
                if (installed) BadgeText("已安装", MaterialTheme.colorScheme.primary)
            }

            // tab 栏：概述 / 文件 / 版本历史（下划线指示，跟主题色走）
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                listOf("overview" to "概述", "files" to "文件", "versions" to "版本历史").forEach { (key, label) ->
                    val active = tab == key
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        TextButton(onClick = { tab = key }, contentPadding = PaddingValues(0.dp)) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(36.dp)
                                .height(2.dp)
                                .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent),
                        )
                    }
                }
            }

            // 内容区：统一一个滚动容器，三个 tab 切换无嵌套滚动冲突
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 400.dp),
            ) {
                when (tab) {
                    "overview" -> {
                        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                            if ((detail?.description?.text() ?: item.description.text()).isNotBlank()) {
                                Text(
                                    text = detail?.description?.text() ?: item.description.text(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "★ ${detail?.stars ?: item.stars}   ⬇ ${detail?.downloads ?: item.downloads}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                                if (securityTags.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    SecurityTagsRow(securityTags)
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            when {
                                loading || overviewLoading -> Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                                overviewMd.isBlank() -> Text("（暂无概述内容）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                else -> MaterialMarkdown(
                                    content = SkillMarket.stripFrontmatter(overviewMd),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }

                    "files" -> {
                        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                            if (filesLoading) {
                                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                            } else if (filesList.isEmpty()) {
                                Text("（该版本暂无文件列表）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                Text("共 ${filesList.size} 个文件", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(modifier = Modifier.height(4.dp))
                                filesList.forEach { f ->
                                    val isOpen = openFilePath == f.path
                                    Surface(
                                        onClick = { openFilePath = if (isOpen) null else f.path; if (!isOpen) fileContentLoading = true },
                                        color = if (isOpen) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = (if (isOpen) "▾ " else "▸ ") + f.path.substringAfterLast('/'),
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            val dirPart = f.path.substringBeforeLast('/', "")
                                            if (dirPart.isNotBlank()) {
                                                Text(text = dirPart, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1)
                                            }
                                            if (f.size > 0) {
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = if (f.size >= 1024) "${"%.1f".format(f.size / 1024f)}KB" else "${f.size}B",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.outline,
                                                )
                                            }
                                        }
                                    }
                                    if (isOpen) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            shape = RoundedCornerShape(8.dp),
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 4.dp),
                                        ) {
                                            if (fileContentLoading) {
                                                Box(modifier = Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                                                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                                }
                                            } else {
                                                Text(
                                                    text = openFileContent,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    modifier = Modifier.padding(10.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (!versionsLoaded) {
                                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                            } else if (verList.isEmpty()) {
                                Text("（该技能暂无历史版本列表，当前版本 v$selectedVersion）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                verList.forEachIndexed { idx, v ->
                                    val sel = v.version == selectedVersion
                                    Surface(
                                        onClick = {
                                            selectedVersion = v.version
                                            openFilePath = null
                                            tab = "overview"
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (sel) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = "v${v.version}" + (if (idx == 0) "（最新）" else ""),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                Text(
                                                    text = SkillMarket.formatDate(v.createdAt),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.outline,
                                                )
                                            }
                                            if (v.changelog.isNotBlank()) {
                                                Text(text = v.changelog, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                            }
                                            if (v.securityTags.isNotEmpty()) SecurityTagsRow(v.securityTags)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 底部固定按钮：当前选中版本的安装与卸载
            if (installBusy && installStage != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (downloadFraction != null) {
                        CircularProgressIndicator(progress = { downloadFraction.coerceIn(0f, 1f) }, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                    Text(text = installStage ?: "安装中…", style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (installed) {
                    OutlinedButton(enabled = !busyAny, onClick = { onUninstall(item.id) }) { Text("卸载") }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("关闭") }
                Button(
                    enabled = !busyAny && selectedVersion.isNotBlank(),
                    onClick = { onInstall(selectedVersion) { _, _ -> } },
                ) {
                    Icon(HugeIcons.Download01, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(text = "  安装 v${selectedVersion.ifBlank { item.version }}")
                }
            }
        }
    }
}

@Composable
private fun SecurityTagsRow(tags: List<SkillMarket.SecurityTag>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        tags.forEach { t ->
            val color = when (t.status) {
                "benign", "safe" -> MaterialTheme.colorScheme.primary
                "suspicious" -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.error
            }
            BadgeText(t.label, color)
        }
    }
}

@Composable
private fun SkillIcon(iconUrl: String, name: String) {
    val firstChar = (name.ifBlank { "S" }).trim().firstOrNull()?.uppercaseChar()?.toString() ?: "S"
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = firstChar, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
        if (iconUrl.isNotBlank()) {
            AsyncImage(
                model = iconUrl,
                contentDescription = null,
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)),
            )
        }
    }
}

@Composable
private fun MarketCard(item: SkillMarket.Item, installed: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            SkillIcon(iconUrl = item.iconUrl, name = item.name.text())
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = item.name.text().ifBlank { item.id },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.domain.isNotBlank()) BadgeText(SkillMarket.categoryLabel(item.domain), MaterialTheme.colorScheme.outline)
                    if (item.requiresApiKey) BadgeText("需配置 API Key", MaterialTheme.colorScheme.tertiary)
                    if (item.isPaid) BadgeText("Pay Skill", MaterialTheme.colorScheme.primary)
                    if (installed) BadgeText("已安装", MaterialTheme.colorScheme.primary)
                }
                if (item.description.text().isNotBlank()) {
                    Text(
                        text = item.description.text(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "★ ${item.stars}  ·  ${item.downloads} 下载  ·  ${item.sourceLabel.ifBlank { "SkillHub" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}

@Composable
private fun BadgeText(text: String, color: Color) {
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.12f)) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun InstalledCard(info: ExpertSkillInfo, busy: Boolean, onClick: () -> Unit, onUninstall: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = CustomColors.listItemColors.containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = info.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (info.description.isNotBlank()) {
                Text(
                    text = info.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (info.domain.isNotBlank()) {
                    Text(text = SkillMarket.domainLabel(info.domain), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(enabled = !busy, onClick = onUninstall, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Text(if (busy) "卸载中…" else "卸载")
                }
            }
        }
    }
}

@Composable
private fun EmptyCard(text: String) {
    Surface(shape = RoundedCornerShape(16.dp), color = CustomColors.listItemColors.containerColor, modifier = Modifier.fillMaxWidth()) {
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
    }
}
