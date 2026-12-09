package me.rerere.rikkahub.ui.pages.extensions.toolchains

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.data.localtools.DownloadRoute
import me.rerere.rikkahub.data.localtools.InstallPhase
import me.rerere.rikkahub.data.localtools.InstallProgress
import me.rerere.rikkahub.data.localtools.humanSize
import me.rerere.rikkahub.data.localtools.MobiCodeCatalog
import me.rerere.rikkahub.data.localtools.ToolchainExtension
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.toast.ToastType
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceString

@Composable
fun ToolchainsPage() {
    val vm: ToolchainsVM = koinViewModel()
    val itemList by vm.items.collectAsStateWithLifecycle()
    val progressMap by vm.progress.collectAsStateWithLifecycle()
    val progress = progressMap
    val message by vm.message.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val category by vm.category.collectAsStateWithLifecycle()
    val privilege by vm.privilege.collectAsStateWithLifecycle()
    val selectedVersions by vm.selectedVersions.collectAsStateWithLifecycle()
    val termuxLoading by vm.termuxLoading.collectAsStateWithLifecycle()
    val termuxError by vm.termuxError.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val routeIdState = rememberSharedPreferenceString(DownloadRoute.PREF_KEY, "tuna")
    val currentRoute = routeIdState.value?.takeIf { it != "auto" } ?: "tuna"
    val categories = MobiCodeCatalog.CATEGORIES
    // 精选已移除：商店列表只来自 Termux 在线索引 + 已安装包

    val pagerState = rememberPagerState(
        initialPage = categories.indexOf(category).coerceAtLeast(0),
    ) { categories.size }

    // 每个分类页的列表状态（顶栏点击回到该页顶部）
    val pageListStates = remember(categories.size) { List(categories.size) { androidx.compose.foundation.lazy.LazyListState() } }

    // 分类 tab 与左右滑动 Pager 双向同步。
    // 死循环教训：若两个 effect 无条件互相驱动，点 chip 触发滚动 → 滚动中 currentPage 每帧变化
    // → 回写 category → 又触发滚动 effect 重启动画 → 动画被取消，界面停在两页之间（实测「卡半屏」）。
    // 解法：只在「用户手势滑动」时回写 category（programmaticScroll 标志位区分来源）。
    var programmaticScroll by remember { mutableStateOf(false) }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage to pagerState.isScrollInProgress }.collect { (page, scrolling) ->
            // 程序触发的滚动不回写，避免与 LaunchedEffect(category) 互相拉扯
            if (!programmaticScroll && scrolling) {
                val target = categories.getOrNull(page) ?: return@collect
                if (target != category) vm.setCategory(target)
            }
        }
    }
    LaunchedEffect(category) {
        val index = categories.indexOf(category)
        if (index >= 0 && pagerState.currentPage != index) {
            programmaticScroll = true
            try {
                pagerState.animateScrollToPage(index)
            } finally {
                programmaticScroll = false
            }
        }
    }

    // 输入法收起后清除搜索框焦点；滑动页面/返回时也清除，避免总是弹出输入法
    val imeVisible = WindowInsets.isImeVisible
    var wasImeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (wasImeVisible && !imeVisible) focusManager.clearFocus()
        wasImeVisible = imeVisible
    }
    LaunchedEffect(pagerState.isScrollInProgress) {
        if (pagerState.isScrollInProgress) focusManager.clearFocus()
    }
    // 返回键优先级：有搜索文字→清空退出搜索；焦点在搜索框→清焦点；否则系统默认（关页面）
    BackHandler(enabled = query.isNotBlank() || imeVisible) {
        when {
            query.isNotBlank() -> vm.setQuery("")
            imeVisible -> focusManager.clearFocus()
        }
    }

    LaunchedEffect(message) {
        message?.let {
            toaster.show(message = it, type = ToastType.Info)
            vm.clearMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "扩展商店",
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                // 点击顶栏回到当前分类页顶部
                                focusManager.clearFocus()
                                val idx = pagerState.currentPage
                                val targetState = pageListStates.getOrNull(idx)
                                if (targetState != null) {
                                    scope.launch {
                                        runCatching { targetState.animateScrollToItem(0) }
                                    }
                                }
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            // ===== 固定区：搜索框 =====
            CompactSearchBar(
                value = query,
                onValueChange = vm::setQuery,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp),
            )
            // ===== 固定区：分类按钮（跟随左右滑动联动） =====
            val chipsState = rememberLazyListState()
            // chip 栏实时跟随 Pager。
            // 旧写法要求「!isScrollInProgress」才动，等于手指松开 → 惯性滑完 → 页面停稳
            // 之后才启动弹簧动画，主观感受就是 chip 栏慢半拍。
            // 现在 currentPage 一翻转就跟随：手势滑动中用 scrollToItem 瞬时对齐（连续翻页时
            // 不会被反复取消的动画拖成抖动），停稳后再补一个短动画做微调。
            LaunchedEffect(pagerState.currentPage, pagerState.isScrollInProgress) {
                val page = pagerState.currentPage
                if (pagerState.isScrollInProgress) chipsState.scrollToItem(page)
                else chipsState.animateScrollToItem(page)
            }
            LazyRow(
                state = chipsState,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
            ) {
                itemsIndexed(categories) { index, cat ->
                    // 高亮直接跟 pagerState.currentPage，不走 category（VM StateFlow）回写链路：
                    // 那条链路比 currentPage 晚 2~3 帧，滑动时看起来像高亮追不上页面。
                    FilterChip(
                        selected = pagerState.currentPage == index,
                        onClick = {
                            focusManager.clearFocus()
                            // 只改 category，由 LaunchedEffect(category) 统一驱动 Pager 动画。
                            // 旧写法这里也直接 animateScrollToPage，两处动画同时跑同一 Pager 会互相取消。
                            vm.setCategory(cat)
                            pageListStates.getOrNull(index)?.let { st ->
                                scope.launch { runCatching { st.scrollToItem(0) } }
                            }
                        },
                        label = { Text(cat, style = MaterialTheme.typography.labelMedium) },
                    )
                }
            }
            // ===== 固定区：加载/错误状态 =====
            if (termuxLoading) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        "正在加载在线扩展索引（3000+ 包）…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            termuxError?.let { error ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "在线索引加载失败：$error",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { vm.ensureTermuxIndex(force = true) }) { Text("重试") }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PrivilegeText(privilege = privilege, onRefresh = { vm.refreshPrivilege() }, modifier = Modifier.weight(1f))
                DownloadRouteButton(
                    currentId = currentRoute,
                    onSelect = { id ->
                        DownloadRoute.set(context, id)
                        vm.ensureTermuxIndex(force = true)
                    },
                )
            }
            // ===== 分类页：左右滑动切换（跟手） =====
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) { page ->
                val cat = categories[page]
                val pageItems = remember(itemList, cat, query) { filterForCategory(itemList, cat, query.isNotBlank()) }
                val pageListState = pageListStates.getOrNull(page) ?: rememberLazyListState()
                LaunchedEffect(pageListState.isScrollInProgress) {
                    if (pageListState.isScrollInProgress) focusManager.clearFocus()
                }
                // 下拉刷新只挂在「全部」页：每页都包 PullToRefreshBox 时，
                // 竖直下拉手势与 HorizontalPager 的横向手势在同一区域竞争，
                // 实测会吃掉滑动惯性、让页面停在两页之间（卡半屏）。
                val content: @Composable () -> Unit = {
                    LazyColumn(
                        state = pageListState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item {
                            Text(
                                when {
                                    query.isNotBlank() -> "搜索结果（${pageItems.size}）"
                                    cat == "全部" -> "全部扩展"
                                    else -> cat
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
                            )
                        }
                        if (pageItems.isEmpty()) {
                            item {
                                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        if (query.isBlank()) "暂无扩展" else "没有找到相关扩展",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        items(pageItems, key = { it.ext.id }) { item ->
                            StoreCard(
                                item = item,
                                progress = progressMap[item.ext.id],
                                // 本包没有自己的进度、但队列里还有其他任务在跑时，禁用按钮：
                                // 避免用户连点堆任务（串行队列会依次执行，但界面看起来像没反应）。
                                busy = progressMap[item.ext.id] == null && progressMap.isNotEmpty(),
                                selectedVersion = selectedVersions[item.ext.id] ?: item.ext.availableVersions.first().version,
                                onSelectVersion = { vm.selectVersion(item.ext, it) },
                                onInstall = { vm.install(item.ext) },
                                onUninstall = { vm.uninstall(item.ext) },
                                onCancel = { vm.cancelInstall(item.ext.id) },
                            )
                        }
                    }
                }
                if (cat == "全部") {
                    PullToRefreshBox(
                        isRefreshing = termuxLoading,
                        onRefresh = { vm.ensureTermuxIndex(force = true) },
                        modifier = Modifier.fillMaxSize(),
                    ) { content() }
                } else {
                    content()
                }
            }
        }
    }
}

/** 按分类过滤商店列表。搜索时只在「全部」页显示完整结果，其余分类页留空避免重复。 */
private fun filterForCategory(
    items: List<ToolchainItem>,
    category: String,
    searching: Boolean = false,
): List<ToolchainItem> = when {
    // 搜索态：全部页给完整结果，其他页不显示（否则同一批结果被分类切碎、数量标签互相矛盾）
    searching -> if (category == "全部") items else emptyList()
    category == "全部" -> items
    category == "已安装" -> items.filter { it.isInstalled }
    else -> items.filter { MobiCodeCatalog.categoryLabel(it.ext.category) == category }
}

/** 紧凑搜索框（正常搜索框高度）。 */
@Composable
private fun CompactSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().height(40.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                HugeIcons.Search01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                decorationBox = { innerTextField ->
                    if (value.isEmpty()) {
                        Text(
                            "搜索",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    innerTextField()

                },
            )
        }
    }
}

@Composable
private fun PrivilegeText(privilege: String, onRefresh: () -> Unit, modifier: Modifier = Modifier) {
    val text = when (privilege) {
        "root" -> "✓ 已获得 root"
        "shizuku" -> "✓ 已获得 Shizuku 授权"
        "shizuku_unauthorized" -> "Shizuku 未授权（请在 Shizuku 管理器中开启）"
        else -> "⚠️ 未检测到 root / Shizuku"
    }
    val color = if (privilege == "root" || privilege == "shizuku") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = color, modifier = Modifier.weight(1f))
        if (privilege != "root" && privilege != "shizuku") {
            TextButton(onClick = onRefresh) { Text("刷新", style = MaterialTheme.typography.labelSmall) }
        }
    }
}

@Composable
private fun StoreCard(
    item: ToolchainItem,
    progress: InstallProgress?,
    busy: Boolean,
    selectedVersion: String,
    onSelectVersion: (String) -> Unit,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
    onCancel: () -> Unit,
) {
    val ext: ToolchainExtension = item.ext
    var versionMenuExpanded by remember { mutableStateOf(false) }
    val iconColor = categoryColor(ext.category)
    // 自己进行中 = busy；其他包的安装/卸载不影响本卡片按钮
    val selfBusy = progress != null || busy

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .background(iconColor.copy(alpha = 0.15f), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    ext.name.take(1).uppercase(),
                    color = iconColor,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        ext.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    when {
                        item.hasUpdate -> Text(
                            "可更新",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        item.isInstalled && item.installed?.hasCommands == false -> Text(
                            "库/插件",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        item.isInstalled -> Text(
                            "已安装",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    "v$selectedVersion · ${ext.publisher} · ${humanSize(ext.downloadSize)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (ext.description.isNotBlank()) {
                    Text(
                        ext.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (ext.id == "mobicode.tool.git") {
                    Text(
                        "⚠ 此扩展的 HTTP 操作不可用，建议安装 Termux Git",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (ext.depends.isNotEmpty()) {
                    Text(
                        "依赖 ${ext.depends.size} 个包：" + ext.depends.take(4).joinToString("、") +
                            if (ext.depends.size > 4) " 等，安装时自动安装" else "，安装时自动安装",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress.percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(progress.text, style = MaterialTheme.typography.labelSmall)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 版本选择：始终可点击选择（Termux 包也显示当前版本）
                    // 版本号最多显示 20 字符，避免超长版本把右侧卸载按钮顶走
                    Box(modifier = Modifier.weight(1f, fill = false)) {
                        TextButton(onClick = { versionMenuExpanded = true }, enabled = !selfBusy) {
                            val versionText = if (selectedVersion.length > 20) selectedVersion.take(20) + "…" else selectedVersion
                            Text(
                                "版本：v$versionText ▾",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DropdownMenu(
                            expanded = versionMenuExpanded,
                            onDismissRequest = { versionMenuExpanded = false },
                        ) {
                            ext.availableVersions.forEach { v ->
                                DropdownMenuItem(
                                    text = { Text("v${v.version}  (${humanSize(v.downloadSize)})", style = MaterialTheme.typography.bodySmall) },
                                    onClick = {
                                        onSelectVersion(v.version)
                                        versionMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (progress != null && progress.isUninstall) {
                            OutlinedButton(onClick = {}, enabled = false) {
                                Text(if (progress.queuePosition != null) "队列第 ${progress.queuePosition} 位…" else "卸载中…")
                            }
                        } else if (progress != null) {
                            OutlinedButton(onClick = onCancel) {
                                Text(if (progress.queuePosition != null) "队列第 ${progress.queuePosition} 位 · 取消" else "取消安装")
                            }
                        } else if (item.isInstalled) {
                            OutlinedButton(onClick = onUninstall, enabled = !busy) { Text("卸载") }
                            if (item.hasUpdate) {
                                FilledTonalButton(onClick = onInstall, enabled = !busy) { Text("更新") }
                            }
                        } else {
                            FilledTonalButton(onClick = onInstall, enabled = !busy) { Text("安装") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadRouteButton(
    currentId: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var latency by remember { mutableStateOf<Map<String, Long?>?>(null) }
    var measuring by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun startMeasure() {
        if (measuring) return
        measuring = true
        latency = null
        scope.launch {
            latency = DownloadRoute.measureLatency()
            measuring = false
        }
    }

    Box {
        TextButton(onClick = { expanded = true }) {
            Text(
                "路线：" + DownloadRoute.label(currentId) + " ▾",
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(if (measuring) "测速中…" else "测速") },
                enabled = !measuring,
                onClick = { startMeasure() },
            )
            val measured = latency
            val ordered = if (measured == null) DownloadRoute.OPTIONS else {
                DownloadRoute.OPTIONS.sortedWith(
                    compareBy({ measured[it.first] ?: Long.MAX_VALUE }, { it.second })
                )
            }
            val fastest = measured?.entries?.filter { it.value != null }?.minByOrNull { it.value!! }?.key
            ordered.forEach { (id, label) ->
                val ms = measured?.get(id)
                val suffix = when {
                    measured == null -> null
                    ms == null -> "✗ 超时"
                    else -> "$ms ms"
                }
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(if (id == currentId) "✓ $label" else label)
                            if (suffix != null) {
                                Text(
                                    if (id == fastest) "$suffix（最快）" else suffix,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (id == fastest) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    onClick = {
                        onSelect(id)
                        expanded = false
                    },
                )
            }
        }
    }
}

private fun categoryColor(category: String): Color = when (category) {
    "LANGUAGE" -> Color(0xFF4CAF50)
    "TOOLCHAIN" -> Color(0xFF2196F3)
    "AI" -> Color(0xFF673AB7)
    "SOURCE_CONTROL" -> Color(0xFF00897B)
    "ENVIRONMENT" -> Color(0xFF009688)
    "EDITOR" -> Color(0xFF9C27B0)
    "NETWORK" -> Color(0xFF00BCD4)
    "DATABASE" -> Color(0xFFFF9800)
    "MEDIA" -> Color(0xFFE91E63)
    "GAME" -> Color(0xFFF44336)
    "LIBRARY" -> Color(0xFF795548)
    else -> Color(0xFF607D8B)
}
