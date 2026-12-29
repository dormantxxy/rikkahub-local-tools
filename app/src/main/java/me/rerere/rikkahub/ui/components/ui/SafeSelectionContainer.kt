package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * 不保存选区的 SelectionContainer。
 *
 * Compose Foundation 1.12.x 的默认 SelectionContainer 用 rememberSaveable 保存选区，
 * 反向选区（从右往左拖选）恢复后 handlesCrossed 标志错误，绘制时会用 start > end
 * 调用 TextLayoutResult.getPathForRange 导致崩溃：
 *   Start(42) or End(2) is out of range [0..50), or start > end!
 *
 * 这里用普通 remember 持有 SelectionState，切后台/旋转屏幕后选区直接丢弃，不恢复乱序选区。
 */
@Composable
fun SafeSelectionContainer(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    SelectionContainer(
        state = remember { SelectionState() },
        modifier = modifier,
        content = content,
    )
}
