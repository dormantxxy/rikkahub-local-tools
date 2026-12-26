package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Tools
import me.rerere.hugeicons.stroke.UserMultiple
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ExpertRun
import me.rerere.rikkahub.data.model.ExpertRunStep
import me.rerere.rikkahub.data.repository.ExpertRunRepository
import me.rerere.rikkahub.ui.components.ai.ExpertIconBadge
import org.koin.compose.koinInject

/**
 * send_message 工具卡片：标题显示派发到的专家，点开看该专家的运行详情（思考 / 回复 / 工具调用）。
 *
 * 输出不是 JSON（是 <expert_result> 文本），所以 acceptsRawOutput = true 让点击走本渲染器的 Preview。
 */
object SendMessageToolUI : ToolUIRenderer {
    override val toolName: String = "send_message"

    override val acceptsRawOutput: Boolean get() = true

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.UserMultiple

    @Composable
    override fun title(context: ToolUIContext): String {
        val repo: ExpertRunRepository = koinInject()
        val active by repo.activeRuns.collectAsState()
        val name = active[context.tool.toolCallId]?.expertName ?: parseExpertName(context.tool.output)
        return if (!name.isNullOrBlank()) "专家：$name" else "派发给专家"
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
        ExpertRunDetail(toolCallId = context.tool.toolCallId, context = context)
    }
}

private fun taskText(context: ToolUIContext): String =
    ((context.arguments as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

private fun parseExpertName(output: List<UIMessagePart>): String? {
    val text = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val raw = Regex("name=\"([^\"]*)\"").find(text)?.groupValues?.getOrNull(1) ?: return null
    return raw.replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
        .takeIf { it.isNotBlank() }
}

@Composable
private fun ExpertRunDetail(toolCallId: String, context: ToolUIContext) {
    val repo: ExpertRunRepository = koinInject()
    val active by repo.activeRuns.collectAsState()
    val live = active[toolCallId]
    var stored by remember(toolCallId) { mutableStateOf<ExpertRun?>(null) }
    LaunchedEffect(toolCallId, live) {
        stored = live ?: repo.getRun(toolCallId)
    }
    val run = live ?: stored
    if (run == null) {
        // 旧消息 / 没有运行记录：只显示任务说明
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
                        append(runStatusLabel(run.status))
                        val duration = (run.finishedAt ?: System.currentTimeMillis()) - run.createdAt
                        if (duration > 0) append(" · ").append(formatRunDuration(duration))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (run.isRunning) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        }
        if (run.error.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = run.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        if (run.steps.isEmpty()) {
            Text(
                text = if (run.isRunning) "专家开始思考…" else "没有记录到过程",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        run.steps.forEachIndexed { index, step ->
            key(index) {
                ExpertRunStepCard(step)
            }
        }
    }
}

@Composable
private fun ExpertRunStepCard(step: ExpertRunStep) {
    when (step.type) {
        "reasoning" -> ExpandableRunText(
            icon = HugeIcons.Book02,
            title = "思考",
            text = step.text,
            mono = false,
            running = step.finishedAt == null && step.text.isNotBlank(),
        )

        "text" -> ExpandableRunText(
            icon = HugeIcons.Message02,
            title = "回复",
            text = step.text,
            mono = false,
            running = false,
        )

        "tool" -> ToolRunStepCard(step)

        else -> Unit
    }
}

@Composable
private fun ExpandableRunText(
    icon: ImageVector,
    title: String,
    text: String,
    mono: Boolean,
    running: Boolean,
) {
    if (text.isBlank()) return
    var expanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (running) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (text.length > 160) {
                    Text(
                        text = if (expanded) "收起" else "展开",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                text = text,
                style = if (mono) {
                    MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                maxLines = if (expanded) Int.MAX_VALUE else 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ToolRunStepCard(step: ExpertRunStep) {
    var expanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (step.status) {
                    "running" -> CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    "error" -> Icon(
                        imageVector = HugeIcons.AlertCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )

                    else -> Icon(
                        imageVector = HugeIcons.Tools,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = step.toolName.ifBlank { "工具调用" },
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when (step.status) {
                        "running" -> "运行中"
                        "done" -> "完成"
                        "error" -> "出错"
                        else -> "等待"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                if (step.input.isNotBlank()) {
                    RunFieldLabel("参数")
                    RunMonoText(step.input)
                }
                if (step.output.isNotBlank()) {
                    RunFieldLabel("结果")
                    RunMonoText(step.output)
                }
            } else if (step.input.isNotBlank()) {
                Text(
                    text = step.input.replace("\n", " "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RunFieldLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RunMonoText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun runStatusLabel(status: String): String = when (status) {
    "running" -> "运行中"
    "completed" -> "已完成"
    "failed" -> "失败"
    "timeout" -> "超时中止"
    "cancelled" -> "已取消"
    "awaiting_approval" -> "需要审批已中止"
    "step_limit" -> "达到步数上限"
    "paused" -> "已暂停"
    else -> status
}

private fun formatRunDuration(ms: Long): String {
    val seconds = ms / 1000.0
    return when {
        seconds < 60 -> "%.1f 秒".format(seconds)
        else -> "%d 分 %d 秒".format((ms / 60000).toInt(), ((ms % 60000) / 1000).toInt())
    }
}
