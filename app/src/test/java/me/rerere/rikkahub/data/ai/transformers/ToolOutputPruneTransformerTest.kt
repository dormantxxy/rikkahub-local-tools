package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOutputPruneTransformerTest {

    private fun tool(
        id: String,
        output: String,
        input: String = "{\"command\":\"ls -la /data/user/0/me.rerere.rikkahub\"}",
        name: String = "run_shell",
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = input,
        output = listOf(UIMessagePart.Text(output)),
    )

    private fun assistantWithTools(vararg tools: UIMessagePart.Tool) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = tools.toList(),
    )

    private fun user(text: String) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun bigOutput(index: Int) = "{\"exit_code\":0,\"stdout\":\"" + "x".repeat(2000) + "\"}" + index

    private fun List<UIMessage>.toolOutputs(): List<String> = flatMap { message ->
        message.parts.filterIsInstance<UIMessagePart.Tool>().map { tool ->
            tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        }
    }

    @Test
    fun `small history is left untouched`() {
        val messages = buildList {
            add(user("start"))
            repeat(10) { add(assistantWithTools(tool("c$it", bigOutput(it)))) }
            add(user("continue"))
        }

        val result = ToolOutputPruneTransformer.prune(messages)

        assertEquals(messages, result)
    }

    @Test
    fun `current turn tool outputs are never pruned`() {
        val messages = buildList {
            add(user("start"))
            repeat(30) { add(assistantWithTools(tool("old$it", bigOutput(it)))) }
            add(user("continue"))
            repeat(5) { add(assistantWithTools(tool("new$it", bigOutput(it)))) }
        }

        val result = ToolOutputPruneTransformer.prune(messages)
        val outputs = result.toolOutputs()
        val newOutputs = outputs.takeLast(5)

        assertTrue(newOutputs.all { it.contains("\"exit_code\":0") && it.length > 2000 })
        // 旧的被裁掉一部分，剩下的仍然保留原文
        assertTrue(outputs.dropLast(5).any { it.startsWith("[Tool output omitted to save context:") })
        assertTrue(outputs.dropLast(5).any { it.contains("\"exit_code\":0") && it.length > 2000 })
    }

    @Test
    fun `pruned outputs keep a one-line note with tool name, size and exit code`() {
        val messages = buildList {
            add(user("start"))
            repeat(30) { add(assistantWithTools(tool("old$it", bigOutput(it)))) }
            add(user("continue"))
        }

        val result = ToolOutputPruneTransformer.prune(messages)
        val note = result.toolOutputs().first { it.startsWith("[Tool output omitted") }

        assertFalse(note.contains("\n"))
        assertTrue(note.contains("run_shell"))
        assertTrue(note.contains("exit=0"))
        assertTrue(note.contains("KB"))
        assertTrue(note.contains("ls -la /data/user/0/me.rerere.rikkahub"))
    }

    @Test
    fun `tool call and result stay paired and inputs are kept`() {
        val messages = buildList {
            add(user("start"))
            repeat(30) { add(assistantWithTools(tool("old$it", bigOutput(it)))) }
            add(user("continue"))
        }

        val result = ToolOutputPruneTransformer.prune(messages)
        val tools = result.flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }

        assertEquals(30, tools.size)
        assertEquals((0 until 30).map { "old$it" }, tools.map { it.toolCallId })
        assertTrue(tools.all { it.isExecuted })
        assertTrue(tools.all { it.input.contains("ls -la") })
    }

    @Test
    fun `images inside old tool outputs are replaced too`() {
        val imageTool = UIMessagePart.Tool(
            toolCallId = "img",
            toolName = "screenshot",
            input = "{}",
            output = listOf(UIMessagePart.Image(url = "file:///tmp/a.png")),
        )
        val messages = buildList {
            add(user("start"))
            add(assistantWithTools(imageTool))
            repeat(30) { add(assistantWithTools(tool("old$it", bigOutput(it)))) }
            add(user("continue"))
        }

        val result = ToolOutputPruneTransformer.prune(messages)
        val imageOutput = result.toolOutputs().first()
        assertTrue(imageOutput.startsWith("[Tool output omitted"))
        assertTrue(imageOutput.contains("1 image(s)"))
    }

    @Test
    fun `hysteresis keeps the cut point stable between steps`() {
        fun messagesWith(toolCount: Int) = buildList {
            add(user("start"))
            repeat(toolCount) { add(assistantWithTools(tool("t$it", bigOutput(it)))) }
            add(user("continue"))
        }

        val atThreshold = ToolOutputPruneTransformer.prune(messagesWith(ToolOutputPruneTransformer.PRUNE_THRESHOLD))
        assertEquals(messagesWith(ToolOutputPruneTransformer.PRUNE_THRESHOLD), atThreshold)

        // 刚超过阈值：裁一次，保留数落回 [PRUNE_KEEP, PRUNE_THRESHOLD)
        val justOver = ToolOutputPruneTransformer.prune(messagesWith(ToolOutputPruneTransformer.PRUNE_THRESHOLD + 1))
        val prunedAfter = justOver.toolOutputs().count { it.startsWith("[Tool output omitted") }
        assertTrue(prunedAfter > 0)
        val retained = ToolOutputPruneTransformer.PRUNE_THRESHOLD + 1 - prunedAfter
        assertTrue(retained in ToolOutputPruneTransformer.PRUNE_KEEP until ToolOutputPruneTransformer.PRUNE_THRESHOLD)

        // 再多几条工具调用，截断点不动（缓存前缀稳定）
        val later = ToolOutputPruneTransformer.prune(messagesWith(ToolOutputPruneTransformer.PRUNE_THRESHOLD + 6))
        val prunedLater = later.toolOutputs().count { it.startsWith("[Tool output omitted") }
        assertEquals(prunedAfter, prunedLater)

        // 越过下一级台阶再裁一次
        val nextStep = ToolOutputPruneTransformer.prune(
            messagesWith(ToolOutputPruneTransformer.PRUNE_THRESHOLD * 2)
        )
        val prunedNext = nextStep.toolOutputs().count { it.startsWith("[Tool output omitted") }
        assertTrue(prunedNext > prunedLater)
    }

    @Test
    fun `small outputs are not pruned`() {
        val messages = buildList {
            add(user("start"))
            repeat(30) { add(assistantWithTools(tool("t$it", "ok"))) }
            add(user("continue"))
        }

        val result = ToolOutputPruneTransformer.prune(messages)

        assertEquals(messages, result)
    }

    @Test
    fun `synthetic user messages do not start a new turn`() {
        val messages = buildList {
            add(user("start"))
            repeat(30) { add(assistantWithTools(tool("old$it", bigOutput(it)))) }
            add(user("continue"))
            // 合成提醒消息不算用户新的一轮，不能把后面的裁剪范围缩掉
            add(user("<time_reminder>x</time_reminder>").copy(isSynthetic = true))
        }

        val result = ToolOutputPruneTransformer.prune(messages)

        assertTrue(result.toolOutputs().any { it.startsWith("[Tool output omitted") })
    }

    @Test
    fun `current turn tools are not pruned even after synthetic reminders`() {
        val messages = buildList {
            add(user("start"))
            add(assistantWithTools(tool("cur0", bigOutput(0))))
            add(user("<time_reminder>x</time_reminder>").copy(isSynthetic = true))
        }

        // 这一轮只开始了一个真实用户消息，没有更早的轮次可裁
        assertEquals(messages, ToolOutputPruneTransformer.prune(messages))
    }
}
