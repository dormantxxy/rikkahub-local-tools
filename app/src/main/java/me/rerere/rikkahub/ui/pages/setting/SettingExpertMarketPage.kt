package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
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

/** 详情弹窗固定行高（写死保证从打开第一帧到切换任何 tab / 安装完成高度都不跳动） */
private val SHEET_HEADER_H = 46.dp
private val SHEET_STATS_H = 24.dp
private val SHEET_DESC_H = 36.dp
private val SHEET_BADGE_H = 26.dp
private val SHEET_TAB_H = 40.dp
private val SHEET_CONTENT_H = 340.dp
private val SHEET_PROGRESS_H = 26.dp
private val SHEET_FOOTER_H = 58.dp

/**
 * 技能市场（腾讯 SkillHub）：保留左右滑动两页（市场 / 安装）与小圆点。
 * 顶栏固定 TopAppBar 不随滚动折叠；列表滑到底自动加载；详情与已安装预览复用同一个固定高度弹窗组件。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingExpertMarketPage() {
    val market: SkillMarket = koinInject()
    val skillManager: SkillManager = koinInject()
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
    val listState = rememberLazyListState()

    var query by remember { mutableStateOf("") }
    var installedQuery by remember { mutableStateOf("") }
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
    var searchGen by remember { mutableStateOf(0) }

    var detailItem by remember { mutableStateOf<SkillMarket.Item?>(null) }
    var detail by remember { mutableStateOf<SkillMarket.Detail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var detailRequest by remember { mutableStateOf(0) }
    var detailJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var downloadFraction by remember { mutableStateOf<Float?>(null) }
    var installStage by remember { mutableStateOf<String?>(null) }
    var previewInstalled by remember { mutableStateOf<ExpertSkillInfo?>(null) }

    val installedVersion by skillManager.expertSkillsVersion.collectAsState()
    val installedInfos by produceState(initialValue = emptyList<ExpertSkillInfo>(), installedVersion) {
        value = withContext(Dispatchers.IO) { skillManager.listExpertSkillInfos() }
    }
    var localIconModels by remember { mutableStateOf<Map<String, Any?>>(emptyMap()) }
    LaunchedEffect(installedInfos) {
        val map = withContext(Dispatchers.IO) {
            val result = mutableMapOf<String, Any?>()
            val candidates = listOf("icon.png", "icon.webp", "icon.jpg", "icon.jpeg", "logo.png")
            for (info in installedInfos) {
                val dir = skillManager.getExpertSkillsDir().resolve(info.name)
                val localFile = candidates.firstNotNullOfOrNull { name ->
                    dir.resolve(name).takeIf { it.isFile }?.let { it as java.io.File }
                }
                result[info.name] = localFile ?: (info.iconUrl.takeIf { it.isNotBlank() })
            }
            result
        }
        localIconModels = map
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
            if (!isActive || gen != searchGen) return@LaunchedEffect
            marketItems = page.items.distinctBy { it.id }
            total = page.total
            nextCursor = page.nextCursor
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!isActive || gen != searchGen) return@LaunchedEffect
            if (refreshing) message = "刷新失败：${e.message ?: "未知错误"}"
            else error = e.message ?: "加载失败"
        } finally {
            if (isActive && gen == searchGen) {
                loading = false
                if (refreshing) isRefreshing = false
            }
        }
    }

    fun loadMore() {
        val cursor = nextCursor ?: return
        if (loadingMore || loading) return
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
                if (gen == searchGen) message = "加载失败：${e.message ?: "未知错误"}"
            } finally {
                loadingMore = false
            }
        }
    }

    // 滑到底部自动加载下一页（无加载更多按钮）
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            val nearEnd = info.totalItemsCount > 0 && lastVisible >= info.totalItemsCount - 3
            Triple(nearEnd, nextCursor, loadingMore || loading)
        }.distinctUntilChanged().collect { (nearEnd, cursor, busy) ->
            if (nearEnd && cursor != null && !busy) loadMore()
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

    fun startInstall(item: SkillMarket.Item, version: String?) {
        if (busyId != null) return
        busyId = item.id
        downloadFraction = 0f
        installStage = "下载中…"
        scope.launch {
            try {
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
                        version = version.orEmpty(),
                        iconUrl = item.iconUrl,
                    ),
                ).getOrThrow()
                // 安装成功静默：不弹顶部横幅，按钮原地变为「卸载」
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                message = "安装失败：${e.message ?: "未知错误"}"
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
                if (!ok) message = "卸载失败"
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
            TopAppBar(
                title = { Text("技能市场") },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.fillMaxSize(),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).imePadding(),
        ) {
            message?.let { text ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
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
                                state = listState,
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
                                if (loadingMore) {
                                    item(key = "state:loadingMore") {
                                        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(modifier = Modifier.size(22.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val filteredInstalled = remember(installedInfos, installedQuery) {
                        val q = installedQuery.trim()
                        if (q.isEmpty()) installedInfos else installedInfos.filter {
                            it.displayName.contains(q, ignoreCase = true) ||
                                it.name.contains(q, ignoreCase = true) ||
                                it.description.contains(q, ignoreCase = true) ||
                                it.domain.contains(q, ignoreCase = true)
                        }
                    }
                    Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextField(
                            value = installedQuery,
                            onValueChange = { installedQuery = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("搜索已安装技能") },
                            leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null) },
                            trailingIcon = {
                                if (installedQuery.isNotEmpty()) {
                                    IconButton(onClick = { installedQuery = "" }) {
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
                        Text(
                            text = "已安装 ${filteredInstalled.size} 个技能",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            if (filteredInstalled.isEmpty()) {
                                item(key = "installed_empty") { EmptyCard(if (installedInfos.isEmpty()) "还没有安装技能，右滑回市场逛一逛" else "没有匹配的技能") }
                            }
                            items(filteredInstalled, key = { it.name }) { info ->
                                InstalledCard(
                                    iconModel = localIconModels[info.name] ?: info.iconUrl.ifBlank { null },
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

    // 市场详情弹窗（复用统一固定高度弹窗组件）
    detailItem?.let { item ->
        val isInstalled = item.id in installedIds
        val metaAuthor = detail?.author ?: item.author
        SkillDetailSheet(
            title = item.name.text().ifBlank { item.id },
            subtitle = metaAuthor,
            iconUrl = detail?.iconUrl ?: item.iconUrl,
            description = (detail?.description?.text()?.takeIf { it.isNotBlank() }) ?: item.description.text(),
            stars = detail?.stars ?: item.stars,
            downloads = detail?.downloads ?: item.downloads,
            securityTags = detail?.securityTags ?: emptyList(),
            loadScore = { market.evaluation(item.id) },
            badges = buildList {
                add((detail?.domain ?: item.domain).let { SkillMarket.categoryLabel(it) } to MaterialTheme.colorScheme.outline)
                add((item.sourceLabel.ifBlank { "SkillHub" }) to MaterialTheme.colorScheme.secondary)
                if (item.requiresApiKey) add("需配置 API Key" to MaterialTheme.colorScheme.tertiary)
                if (item.isPaid) add("Pay Skill" to MaterialTheme.colorScheme.primary)
            },
            initialVersion = detail?.version ?: item.version,
            initialReady = detail != null,
            initialOverview = detail?.skillMd.orEmpty(),
            overviewLoading = detailLoading,
            isInstalled = isInstalled,
            installBusy = busyId == item.id,
            installStage = installStage,
            downloadFraction = downloadFraction,
            loadOverview = { ver -> market.detail(item.id, version = ver.ifBlank { null }).skillMd },
            loadVersions = { runCatching { market.versions(item.id) }.getOrDefault(emptyList()) },
            loadFiles = { ver -> market.files(item.id, version = ver.ifBlank { null }) },
            loadFileContent = { path, ver -> market.fileContent(item.id, path, version = ver.ifBlank { null }) },
            onPrimaryAction = { ver ->
                if (isInstalled) {
                    val localName = installedNameByMarketId[item.id]
                    if (!localName.isNullOrBlank()) uninstallByName(localName, item.name.text())
                } else {
                    startInstall(item, ver)
                }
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

    // 已安装技能弹窗：复用同一个弹窗组件，只显示卸载、固定展开大小
    previewInstalled?.let { info ->
        var localVersion by remember(info.name) { mutableStateOf("") }
        var localIcon by remember(info.name) { mutableStateOf("") }
        LaunchedEffect(info.name) {
            val meta: ExpertSkillMarketMeta? = withContext(Dispatchers.IO) { skillManager.readExpertSkillMarketMeta(info.name) }
            val md = withContext(Dispatchers.IO) { skillManager.readExpertSkillMd(info.name) }
            localVersion = meta?.version?.takeIf { it.isNotBlank() }
                ?: extractFrontmatterVersion(md).ifBlank { "本地" }
            val mid = info.marketId
            if (!mid.isNullOrBlank()) {
                localIcon = runCatching { market.detail(mid).iconUrl }.getOrDefault("")
            }
        }
        val mid = info.marketId
        SkillDetailSheet(
            title = info.displayName,
            subtitle = info.name,
            iconUrl = localIcon,
            description = info.description,
            stars = null,
            downloads = null,
            securityTags = emptyList(),
            loadScore = { mid?.let { market.evaluation(it) } },
            badges = buildList {
                if (info.domain.isNotBlank()) add(SkillMarket.domainLabel(info.domain) to MaterialTheme.colorScheme.outline)
                add("已安装" to MaterialTheme.colorScheme.primary)
            },
            initialVersion = localVersion.ifBlank { "本地" },
            initialReady = true,
            initialOverview = null, // 由 loadOverview 从本地 SKILL.md 读取
            overviewLoading = false,
            isInstalled = true,
            installBusy = busyId == "skill:${info.name}",
            installStage = if (busyId == "skill:${info.name}") "卸载中…" else null,
            downloadFraction = null,
            loadOverview = { ver ->
                if (ver == localVersion || ver == "本地" || mid.isNullOrBlank()) {
                    withContext(Dispatchers.IO) { skillManager.readExpertSkillMd(info.name) }
                } else {
                    runCatching { market.detail(mid, version = ver).skillMd }.getOrDefault("")
                }
            },
            loadVersions = { if (!mid.isNullOrBlank()) runCatching { market.versions(mid) }.getOrDefault(emptyList()) else emptyList() },
            loadFiles = { _ ->
                withContext(Dispatchers.IO) { listLocalSkillFiles(skillManager, info.name) }
            },
            loadFileContent = { path, _ ->
                withContext(Dispatchers.IO) { readLocalSkillText(skillManager, info.name, path) }
            },
            onPrimaryAction = { _ ->
                uninstallByName(info.name, info.displayName) { ok -> if (ok) previewInstalled = null }
            },
            onDismiss = { previewInstalled = null },
        )
    }
}

private fun extractFrontmatterVersion(md: String): String {
    val head = md.take(2000)
    val m = Regex("(?m)^version:\\s*['\"]?([^'\"\\r\\n]+)").find(head) ?: return ""
    return m.groupValues[1].trim()
}

private fun listLocalSkillFiles(skillManager: SkillManager, name: String): List<SkillMarket.FileEntry> {
    return runCatching {
        val root = skillManager.getExpertSkillsDir().resolve(name).canonicalFile
        if (!root.isDirectory) return@runCatching emptyList()
        val prefix = root.path + File.separator
        root.walkTopDown().filter { f ->
            f.isFile && f.canonicalFile.path.startsWith(prefix) &&
                f.name != ".market.json" && !f.name.startsWith(".") && f.name != "DS_Store"
        }.map { f ->
            SkillMarket.FileEntry(path = f.canonicalFile.relativeTo(root).path.replace(File.separatorChar, '/'), size = f.length())
        }.sortedBy { it.path }.toList()
    }.getOrDefault(emptyList())
}

private fun readLocalSkillText(skillManager: SkillManager, name: String, path: String): String {
    if (path == ".market.json") return "元数据文件不展示"
    val bytes = skillManager.readExpertSkillFileBytes(name, path) ?: return "（无法读取该文件）"
    if (bytes.size > 512 * 1024) return "（文件较大，请在本地编辑器查看）"
    if (bytes.any { it == 0.toByte() }) return "（二进制文件不支持文本预览）"
    return String(bytes, StandardCharsets.UTF_8)
}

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
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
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

/**
 * 市场详情与已安装详情共用的弹窗：子区域高度全部写死，任意切换 tab / 加载 / 安装完成都不变高。
 * 底部只有一个主按钮：未安装显示「安装 vX」，已安装显示「卸载」，无「关闭」按钮（下滑或点遮罩关闭）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillDetailSheet(
    title: String,
    subtitle: String,
    iconUrl: String,
    description: String,
    stars: Int?,
    downloads: Int?,
    securityTags: List<SkillMarket.SecurityTag>,
    loadScore: suspend () -> SkillMarket.EvaluationResult?,
    badges: List<Pair<String, Color>>,
    initialVersion: String,
    initialReady: Boolean,
    initialOverview: String?,
    overviewLoading: Boolean,
    isInstalled: Boolean,
    installBusy: Boolean,
    installStage: String?,
    downloadFraction: Float?,
    loadOverview: suspend (version: String) -> String,
    loadVersions: suspend () -> List<SkillMarket.VersionInfo>,
    loadFiles: suspend (version: String) -> List<SkillMarket.FileEntry>,
    loadFileContent: suspend (path: String, version: String) -> String,
    onPrimaryAction: (version: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var tab by remember { mutableStateOf("overview") }
    var scoreData by remember { mutableStateOf<SkillMarket.EvaluationResult?>(null) }
    var scoreLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        scoreData = runCatching { loadScore() }.getOrNull()
        scoreLoaded = true
    }
    var selectedVersion by remember(initialVersion) { mutableStateOf(initialVersion) }
    var overviewMd by remember { mutableStateOf(initialOverview.orEmpty()) }
    var ovLoading by remember { mutableStateOf(!initialReady || overviewLoading) }

    // 概述统一加载逻辑（合并一个 Effect，避免多个 Effect 互相覆盖）：
    // 最新版有预载文本则直接用；选历史版本或本地模式则调用 loadOverview 拉取。
    LaunchedEffect(selectedVersion, initialOverview, initialVersion, initialReady) {
        if (initialOverview != null && (selectedVersion == initialVersion || selectedVersion.isBlank())) {
            overviewMd = initialOverview
            ovLoading = !initialReady
            return@LaunchedEffect
        }
        if (!initialReady && selectedVersion == initialVersion) {
            ovLoading = true
            return@LaunchedEffect
        }
        ovLoading = true
        try {
            overviewMd = loadOverview(selectedVersion)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            overviewMd = ""
        } finally {
            ovLoading = false
        }
    }

    var versions by remember { mutableStateOf<List<SkillMarket.VersionInfo>>(emptyList()) }
    LaunchedEffect(Unit) {
        versions = runCatching { loadVersions() }.getOrDefault(emptyList())
    }

    var filesList by remember(selectedVersion) { mutableStateOf<List<SkillMarket.FileEntry>>(emptyList()) }
    var filesLoading by remember(selectedVersion) { mutableStateOf(false) }
    LaunchedEffect(selectedVersion, tab) {
        if (tab == "files") {
            filesLoading = true
            try {
                filesList = loadFiles(selectedVersion)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                filesList = emptyList()
            } finally {
                filesLoading = false
            }
        }
    }

    var openFilePath by remember(selectedVersion) { mutableStateOf<String?>(null) }
    var openFileContent by remember(selectedVersion) { mutableStateOf("") }
    var fileContentLoading by remember(selectedVersion) { mutableStateOf(false) }
    LaunchedEffect(openFilePath, selectedVersion) {
        val p = openFilePath
        if (p != null) {
            fileContentLoading = true
            try {
                openFileContent = loadFileContent(p, selectedVersion)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                openFileContent = "读取失败：${e.message ?: "未知错误"}"
            } finally {
                fileContentLoading = false
            }
        }
    }

    val latestVer = versions.firstOrNull()?.version ?: initialVersion
    val activeSecTags = versions.firstOrNull { it.version == selectedVersion }?.securityTags?.takeIf { it.isNotEmpty() } ?: securityTags

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 1. 头部固定高度 46dp
            Row(
                modifier = Modifier.fillMaxWidth().height(SHEET_HEADER_H),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SkillIcon(model = iconUrl, name = title)
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val sub = buildString {
                        if (subtitle.isNotBlank()) append(subtitle).append(" · ")
                        append("v$selectedVersion")
                        if (selectedVersion == latestVer && latestVer != "本地") append("（最新）")
                    }
                    Text(text = sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            // 2. 徽章行固定高度 26dp（单行横滑不换行，防止换行撑高）
            Row(
                modifier = Modifier.fillMaxWidth().height(SHEET_BADGE_H).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                badges.filter { it.first.isNotBlank() }.forEach { (text, color) -> BadgeText(text, color) }
            }

            // 头部统计行（固定 24dp）：星数、下载数、评分、安全标签都在上面，不进概述正文
            Row(
                modifier = Modifier.fillMaxWidth().height(SHEET_STATS_H).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (stars != null || downloads != null) {
                    Text(
                        text = "★ ${stars ?: 0}  ·  ⬇ ${downloads ?: 0}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                scoreData?.let { sc ->
                    BadgeText("评分 %.1f/5 · %s".format(sc.totalScore, sc.ratingLabel), MaterialTheme.colorScheme.primary)
                }
                activeSecTags.forEach { t -> SecurityTagLabel(t) }
            }

            // 卡片同款简介描述固定显示在头部（所有 tab 共享，高度固定 36dp 不跳动）
            Box(modifier = Modifier.fillMaxWidth().height(SHEET_DESC_H)) {
                Text(
                    text = description.ifBlank { "（暂无简介）" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 3. Tab 栏固定高度 40dp：weight(1f) 均分宽度，4 个 tab 并排显示不被挤出屏幕
            Row(modifier = Modifier.fillMaxWidth().height(SHEET_TAB_H), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("overview" to "概述", "files" to "文件", "score" to "评分", "versions" to "版本历史").forEach { (key, label) ->
                    val active = tab == key
                    Column(
                        modifier = Modifier.weight(1f).height(SHEET_TAB_H).clickable { tab = key },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Box(
                            modifier = Modifier.width(22.dp).height(2.dp)
                                .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent),
                        )
                    }
                }
            }

            // 4. 内容区固定高度 340dp：三个 tab 共用这一个高度，绝不跳动
            Box(modifier = Modifier.fillMaxWidth().height(SHEET_CONTENT_H)) {
                when (tab) {
                    "overview" -> {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            Spacer(modifier = Modifier.height(6.dp))
                            if (ovLoading) {
                                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(26.dp))
                                }
                            } else if (overviewMd.isBlank()) {
                                Text("（暂无概述内容）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                MaterialMarkdown(
                                    content = SkillMarket.stripFrontmatter(overviewMd),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }

                    "files" -> {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            if (filesLoading) {
                                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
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
                                        onClick = { openFilePath = if (isOpen) null else f.path },
                                        color = if (isOpen) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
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
                                                Spacer(modifier = Modifier.width(6.dp))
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
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
                                                    modifier = Modifier.padding(8.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "score" -> {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val sc = scoreData
                            when {
                                !scoreLoaded -> Box(modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                                sc == null -> Text("该技能暂未进行评测", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                else -> {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            text = "%.1f".format(sc.totalScore),
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        Text(text = "/ 5", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                                        BadgeText("综合评级：${sc.ratingLabel}", MaterialTheme.colorScheme.primary)
                                    }
                                    if (sc.summary.isNotBlank()) {
                                        Text(text = sc.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    sc.dimensions.forEach { dim ->
                                        Column(modifier = Modifier.fillMaxWidth()) {
                                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                                Text(text = dim.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                                Text(text = "%.1f".format(dim.score), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                                            }
                                            Spacer(modifier = Modifier.height(3.dp))
                                            Box(
                                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                            ) {
                                                Box(
                                                    modifier = Modifier.fillMaxWidth((dim.score / 5f).coerceIn(0f, 1f)).height(6.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.primary),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (versions.isEmpty()) {
                                Text(
                                    text = "当前版本 v$selectedVersion（无更多历史版本记录）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                versions.forEachIndexed { idx, v ->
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
                                                Text(text = SkillMarket.formatDate(v.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                                            }
                                            if (v.changelog.isNotBlank()) {
                                                Text(text = v.changelog, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                            }
                                            if (v.securityTags.isNotEmpty()) {
                                                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    v.securityTags.forEach { t -> SecurityTagLabel(t) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. 安装进度区固定高度 26dp（未安装也占位，防高度跳变）
            Box(modifier = Modifier.fillMaxWidth().height(SHEET_PROGRESS_H), contentAlignment = Alignment.CenterStart) {
                if (installBusy && installStage != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (downloadFraction != null) {
                            CircularProgressIndicator(progress = { downloadFraction.coerceIn(0f, 1f) }, modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                        Text(text = installStage ?: "", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            // 6. 底部按钮区：只有一个按钮（未安装=安装 vX；已安装=卸载），无关闭按钮
            Box(modifier = Modifier.fillMaxWidth().height(SHEET_FOOTER_H).navigationBarsPadding()) {
                if (isInstalled) {
                    OutlinedButton(
                        onClick = { onPrimaryAction(selectedVersion) },
                        enabled = !installBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (installBusy) "卸载中…" else "卸载") }
                } else {
                    Button(
                        onClick = { onPrimaryAction(selectedVersion) },
                        enabled = !installBusy && selectedVersion.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(HugeIcons.Download01, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(text = "  安装 v$selectedVersion")
                    }
                }
            }
        }
    }
}

@Composable
private fun SecurityTagLabel(t: SkillMarket.SecurityTag) {
    val color = when (t.status) {
        "benign", "safe" -> MaterialTheme.colorScheme.primary
        "suspicious" -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    BadgeText(t.label, color)
}

@Composable
private fun SkillIcon(model: Any?, name: String) {
    val firstChar = (name.ifBlank { "S" }).trim().firstOrNull()?.uppercaseChar()?.toString() ?: "S"
    Box(
        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = firstChar, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
        val hasModel = when (model) {
            is String -> model.isNotBlank()
            else -> model != null
        }
        if (hasModel) {
            AsyncImage(model = model, contentDescription = null, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)))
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
            SkillIcon(model = item.iconUrl, name = item.name.text())
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(text = item.name.text().ifBlank { item.id }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (item.domain.isNotBlank()) BadgeText(SkillMarket.categoryLabel(item.domain), MaterialTheme.colorScheme.outline)
                    if (item.requiresApiKey) BadgeText("需配置 API Key", MaterialTheme.colorScheme.tertiary)
                    if (item.isPaid) BadgeText("Pay Skill", MaterialTheme.colorScheme.primary)
                    if (installed) BadgeText("已安装", MaterialTheme.colorScheme.primary)
                }
                if (item.description.text().isNotBlank()) {
                    Text(text = item.description.text(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
        Text(text = text, style = MaterialTheme.typography.labelSmall, color = color, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

@Composable
private fun InstalledCard(iconModel: Any?, info: ExpertSkillInfo, busy: Boolean, onClick: () -> Unit, onUninstall: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = CustomColors.listItemColors.containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            SkillIcon(model = iconModel, name = info.displayName)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = info.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (info.description.isNotBlank()) {
                    Text(text = info.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (info.domain.isNotBlank()) {
                        Text(text = SkillMarket.domainLabel(info.domain), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, modifier = Modifier.weight(1f), maxLines = 1)
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    TextButton(enabled = !busy, onClick = onUninstall, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                        Text(if (busy) "卸载中…" else "卸载")
                    }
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
