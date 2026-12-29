package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

/**
 * 流式 Markdown：把已经稳定的段落一次性渲染，只让末尾还在增长的部分重新解析。
 *
 * 直接对整段不断增长的文本调用 [MarkdownBlock] 时，每个 token 都会重新解析整篇
 * Markdown，长回复会越来越卡。这里按空行（且不在代码块内）切出稳定前缀，前缀内容
 * 不变时 Compose 会跳过重组，只重解析最后一小段。
 */
@Composable
fun StreamingMarkdownBlock(
    content: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = androidx.compose.material3.LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
) {
    // 短回复不拆，避免刚出现两段时来回切换。
    if (!streaming || content.length < 480) {
        MarkdownBlock(
            content = content,
            modifier = modifier,
            style = style,
            streaming = streaming,
            onClickCitation = onClickCitation,
        )
        return
    }
    val settledEnd = remember(content) { stableMarkdownPrefixLength(content) }
    if (settledEnd <= 0 || settledEnd >= content.length) {
        MarkdownBlock(
            content = content,
            modifier = modifier,
            style = style,
            streaming = streaming,
            onClickCitation = onClickCitation,
        )
        return
    }
    val settled = content.substring(0, settledEnd)
    val tail = content.substring(settledEnd)
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        MarkdownBlock(
            content = settled,
            style = style,
            streaming = false,
            onClickCitation = onClickCitation,
        )
        MarkdownBlock(
            content = tail,
            style = style,
            streaming = true,
            onClickCitation = onClickCitation,
        )
    }
}

/**
 * 最后一个安全的前缀结束位置：空行之后，且不在 ``` / ~~~ 代码块内。
 * 返回 0 表示还不该拆分。
 */
private fun stableMarkdownPrefixLength(text: String): Int {
    var fenceChar = '\u0000'
    var fenceLength = 0
    var boundary = 0
    var lineStart = 0
    var i = 0
    while (i <= text.length) {
        if (i == text.length || text[i] == '\n') {
            val line = text.substring(lineStart, i)
            // CommonMark 栅栏最多缩进 3 个空格；再深的缩进是代码内容，不是栅栏
            val indent = line.takeWhile { it == ' ' }.length
            val trimmed = if (indent <= 3) line.substring(indent) else null
            val fence = trimmed?.takeIf { it.startsWith("```") || it.startsWith("~~~") }
            if (fence != null) {
                val ch = fence[0]
                val len = fence.takeWhile { it == ch }.length
                val rest = fence.substring(len)
                if (fenceChar == '\u0000') {
                    // 开栅栏：反引号栅栏的 info string 里不能带反引号，否则是行内代码
                    if (ch == '~' || '`' !in rest) {
                        fenceChar = ch
                        fenceLength = len
                    }
                } else if (ch == fenceChar && len >= fenceLength && rest.isBlank()) {
                    // 闭栅栏：同字符、不短于开头、后面只有空白
                    fenceChar = '\u0000'
                    fenceLength = 0
                }
            } else if (fenceChar == '\u0000' && line.isBlank() && lineStart > 0) {
                // 空行本身也留在前缀里
                boundary = (i + 1).coerceAtMost(text.length)
            }
            lineStart = i + 1
        }
        i++
    }
    // 末尾至少要给活动区留一点内容，否则 prefix 等于全文时没有意义
    return if (boundary < text.length - 1) boundary else 0
}
