package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R

/** 消息正文编辑弹窗：只改文字，图片/工具等其它 part 原样保留。 */
@Composable
fun ChatMessageEditDialog(
    message: UIMessage,
    onDismiss: () -> Unit,
    onSave: (List<UIMessagePart>) -> Unit,
    onSaveAndResend: ((List<UIMessagePart>) -> Unit)? = null,
) {
    val initialText = remember(message.id) {
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }
    var text by remember(message.id) { mutableStateOf(initialText) }

    fun buildParts(): List<UIMessagePart> {
        if (text == initialText) return message.parts
        val result = mutableListOf<UIMessagePart>()
        var textReplaced = false
        message.parts.forEach { part ->
            if (part is UIMessagePart.Text) {
                if (!textReplaced) {
                    result += UIMessagePart.Text(text)
                    textReplaced = true
                }
            } else {
                result += part
            }
        }
        if (!textReplaced) result.add(0, UIMessagePart.Text(text))
        return result
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_message_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyMedium,
                    minLines = 5,
                    maxLines = 20,
                )
            }
        },
        confirmButton = {
            androidx.compose.foundation.layout.Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = { onSave(buildParts()) }) {
                    Text(stringResource(R.string.save_only))
                }
                if (onSaveAndResend != null && message.role == MessageRole.USER) {
                    Button(onClick = { onSaveAndResend(buildParts()) }) {
                        Text(stringResource(R.string.save_and_resend))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
