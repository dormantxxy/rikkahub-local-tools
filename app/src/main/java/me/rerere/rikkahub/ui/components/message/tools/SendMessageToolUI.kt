package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Message02
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.EXPERT_RUN_METADATA_KEY
import me.rerere.rikkahub.data.model.ExpertRun
import me.rerere.rikkahub.data.model.ExpertRunStep
import me.rerere.rikkahub.data.model.decodeExpertRunPayload
import me.rerere.rikkahub.data.repository.ExpertRunRepository
import me.rerere.rikkahub.ui.components.ai.ExpertIconBadge
import me.rerere.rikkahub.ui.components.message.ChatMessageReasoningStep
import me.rerere.rikkahub.ui.components.message.ChatMessageToolStep
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.ThinkingStepsSummary
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import org.koin.compose.koinInject
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Instant

private val EXPERT_NAME_REGEX = Regex("name=\"([^\"]*)\"")

/**
 * send_message 工具卡片：标题显示派发到的专家，点开看该专家的运行详情。
 *
 * 详情直接复用主对话聊天的渲染组件（ChainOfThought / ChatMessageReasoningStep / ChatMessageToolStep /
 * MarkdownBlock），流式更新时思考、回复、工具调用的样式与主聊天一致。
 * 专家运行记录主键为「conversationId|toolCallId」，避免 provider 复用 toolCallId 时串记录。
 */
object SendMessageToolUI : ToolUIRenderer {
    override val toolName: String = "send_message"

    override val acceptsRawOutput: Boolean get() = true

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Message02

    @Composable
    override fun title(context: ToolUIContext): String {
        // 与其他普通工具卡片一样纯内存同步出标题，不查 expert_runs 表、不开协程：
        // 优先 output 标签里写死的专家名，再按入参 expert_id 在内存专家列表反查（id 精确 → 名字忽略大小写）。
        val settingsStore: SettingsStore = koinInject()
        val experts = settingsStore.settingsFlow.value.experts
        val expertIdArg = context.arguments.getStringContent("expert_id")?.trim()?.takeIf { it.isNotBlank() }
        val resolved = remember(context.tool.output, expertIdArg, experts) {
            parseExpertName(context.tool.output) ?: expertIdArg?.let { raw ->
                experts.firstOrNull { it.id.toString() == raw }?.name
                    ?: experts.firstOrNull { it.name.isNotBlank() && it.name.equals(raw, ignoreCase = true) }?.name
            }
        }
        val removed = context.content.getStringContent("status") == "removed"
        val base = "派发给" + (resolved?.takeIf { it.isNotBlank() } ?: "专家")
        return when {
            removed -> "$base · 已中止"
            context.loading -> "$base…"
            else -> base
        }
    }

    override fun hasSummary(context: ToolUIContext): Boolean = taskText(context).isNotBlank()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val task = taskText(context)
        if (task.isNotBlank()) {
            Text(
                text = task,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        ExpertRunDetail(context = context)
    }
}

/** 运行记录主键：会话 id + toolCallId，避免 provider 复用 toolCallId 覆盖别的记录 */
private fun expertRunKey(context: ToolUIContext): String? =
    context.conversationId?.let { "$it\u0000${context.tool.toolCallId}" }

private fun taskText(context: ToolUIContext): String =
    ((context.arguments as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

private fun parseExpertName(output: List<UIMessagePart>): String? {
    val text = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val raw = EXPERT_NAME_REGEX.find(text)?.groupValues?.getOrNull(1) ?: return null
    return raw.replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
        .takeIf { it.isNotBlank() }
}

/** 详情页分块：连续思考/工具步骤合成一个思考块，文字单独一块，与主聊天相同 */
private sealed interface RunBlock {
    data class Thinking(val steps: List<ThinkingStep>) : RunBlock
    data class Text(val text: String) : RunBlock
}

private fun List<ExpertRunStep>.toRunBlocks(): List<RunBlock> {
    val blocks = mutableListOf<RunBlock>()
    val thinking = mutableListOf<ThinkingStep>()
    fun flushThinking() {
        if (thinking.isNotEmpty()) {
            blocks += RunBlock.Thinking(thinking.toList())
            thinking.clear()
        }
    }
    forEachIndexed { index, step ->
        when (step.type) {
            "reasoning" -> if (step.text.isNotBlank()) {
                thinking += ThinkingStep.ReasoningStep(
                    UIMessagePart.Reasoning(
                        reasoning = step.text,
                        createdAt = if (step.startedAt > 0) {
                            Instant.fromEpochMilliseconds(step.startedAt)
                        } else {
                            Clock.System.now()
                        },
                        finishedAt = step.finishedAt?.let { Instant.fromEpochMilliseconds(it) },
                    )
                )
            }

            "tool" -> thinking += ThinkingStep.ToolStep(
                UIMessagePart.Tool(
                    toolCallId = step.toolCallId.ifBlank { "run-tool-$index" },
                    toolName = step.toolName,
                    input = step.input,
                    output = when {
                        step.output.isNotBlank() -> listOf(UIMessagePart.Text(step.output))
                        step.status == "done" || step.status == "error" ->
                            listOf(UIMessagePart.Text("（无输出）"))

                        else -> emptyList()
                    },
                    approvalState = ToolApprovalState.Auto,
                    startedAt = step.startedAt.takeIf { it > 0 }?.let { Instant.fromEpochMilliseconds(it) },
                    finishedAt = step.finishedAt?.let { Instant.fromEpochMilliseconds(it) },
                )
            )

            "text" -> if (step.text.isNotBlank()) {
                flushThinking()
                blocks += RunBlock.Text(step.text)
            }
        }
    }
    flushThinking()
    return blocks
}

@Composable
private fun ExpertRunDetail(context: ToolUIContext) {
    val repo: ExpertRunRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val displaySetting by produceState(
        initialValue = settingsStore.settingsFlow.value.displaySetting,
        settingsStore,
    ) {
        settingsStore.settingsFlow.map { it.displaySetting }.distinctUntilChanged().collect { value = it }
    }
    val key = expertRunKey(context)
    // 只订阅本专家这一条，别的专家每个 chunk 更新不会让本详情重组
    val activeRunsState = repo.activeRuns.collectAsState()
    val live by remember(key) {
        derivedStateOf { key?.let { activeRunsState.value[it] } }
    }
    // 像普通工具卡片一样优先读 Tool 自己携带的详情（Tool.metadata 里的 JSON 字符串），点开直接解码，不查库
    val metadataRaw = context.tool.metadata
        ?.get(EXPERT_RUN_METADATA_KEY)
        ?.let { it as? JsonPrimitive }
        ?.contentOrNull
    val embeddedRun = remember(metadataRaw) { decodeExpertRunPayload(metadataRaw) }

    // 兼容老消息（消息自身没有 metadata 详情且已不在运行）：只在点开详情这一刻查一次旧表
    var legacyRun by remember(key) { mutableStateOf<ExpertRun?>(null) }
    var legacyChecked by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, live == null, embeddedRun == null) {
        if (key != null && live == null && embeddedRun == null && !legacyChecked) {
            legacyRun = repo.getRun(key)
            legacyChecked = true
        }
    }
    val run = live ?: embeddedRun ?: legacyRun
    if (run == null) {
        if (!legacyChecked) {
            // 正在查老记录时只显示小转圈，绝不闪「没有保存专家运行过程」
            Column(
                modifier = Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
            return
        }
        // 旧消息 / 没有运行记录 / 不在会话上下文：只显示任务说明
        Column(
            modifier = Modifier
                .fillMaxHeight(0.85f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("专家派发", style = MaterialTheme.typography.titleMedium)
            val task = taskText(context)
            if (task.isNotBlank()) {
                Text(task, style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(
                    "这条消息没有保存专家运行过程。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }
    // live 不在活跃表里却还是 running，说明上次进程被杀/写库失败：按已中断展示，不要永远转圈
    val interrupted = run.isRunning && live == null
    val loading = run.isRunning && live != null
    val style = displaySetting.chainOfThoughtStyle
    val blocks = remember(run.steps) { run.steps.toRunBlocks() }
    // 运行中每秒刷新当前时刻，让耗时数字实时走
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(loading) {
        while (loading) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxHeight(0.85f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ExpertIconBadge(icon = run.expertIcon, modifier = Modifier.size(40.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = run.expertName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        if (run.modelName.isNotBlank()) append(run.modelName).append(" · ")
                        append(runStatusLabel(if (interrupted) "interrupted" else run.status))
                        val duration = (run.finishedAt ?: nowMs) - run.createdAt
                        if (duration > 0) append(" · ").append(formatRunDuration(duration))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        }
        if (run.error.isNotBlank() || interrupted) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = run.error.ifBlank { "这次专家运行被中断（可能应用被关闭或记录写入失败），过程可能不完整。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        if (blocks.isEmpty()) {
            Text(
                text = if (loading) "专家开始思考…" else "没有记录到过程",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        blocks.forEachIndexed { index, block ->
            when (block) {
                is RunBlock.Thinking -> {
                    val isReasoningOnly = block.steps.all { it is ThinkingStep.ReasoningStep }
                    val isSingleStep = block.steps.size == 1
                    val streamingBlock = loading && index == blocks.lastIndex
                    val collapsedVisibleCount = when (style) {
                        ChainOfThoughtStyle.CARD -> 2
                        ChainOfThoughtStyle.TEXT -> if (isSingleStep) 1 else 0
                    }
                    key("thinking-$index") {
                        ChainOfThought(
                            modifier = if (streamingBlock) Modifier else Modifier.animateContentSize(),
                            steps = block.steps,
                            collapsedVisibleCount = collapsedVisibleCount,
                            collapsedAdaptiveWidth = isReasoningOnly,
                            style = style,
                            collapsedSummary = if (isSingleStep) {
                                null
                            } else {
                                { ThinkingStepsSummary(steps = block.steps, loading = loading) }
                            },
                            cardColors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                    .copy(alpha = displaySetting.bubbleOpacity),
                            ),
                        ) { step ->
                            when (step) {
                                is ThinkingStep.ReasoningStep -> key(step.reasoning.createdAt) {
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = null,
                                        assistant = null,
                                        collapsedAdaptiveWidth = isReasoningOnly,
                                    )
                                }

                                is ThinkingStep.ToolStep -> key(step.tool.toolCallId) {
                                    ChatMessageToolStep(
                                        tool = step.tool,
                                        loading = loading && !step.tool.isExecuted,
                                        assistant = null,
                                    )
                                }

                                else -> Unit
                            }
                        }
                    }
                }

                is RunBlock.Text -> key("text-$index") {
                    MarkdownBlock(
                        content = block.text,
                        streaming = loading && index == blocks.lastIndex,
                    )
                }
            }
        }
    }
}

private fun runStatusLabel(status: String): String = when (status) {
    "running" -> "运行中"
    "completed" -> "已完成"
    "failed" -> "失败"
    "timeout" -> "超时中止"
    "cancelled" -> "已取消"
    "removed_by_user" -> "已被移除 · 任务中止"
    "interrupted" -> "已中断"
    "awaiting_approval" -> "需要审批已中止"
    "step_limit" -> "达到步数上限"
    "paused" -> "已暂停"
    else -> status
}

private fun formatRunDuration(ms: Long): String {
    val seconds = ms / 1000.0
    return when {
        seconds < 60 -> String.format(Locale.ROOT, "%.1f 秒", seconds)
        else -> String.format(
            Locale.ROOT,
            "%d 分 %d 秒",
            (ms / 60000).toInt(),
            ((ms % 60000) / 1000).toInt(),
        )
    }
}