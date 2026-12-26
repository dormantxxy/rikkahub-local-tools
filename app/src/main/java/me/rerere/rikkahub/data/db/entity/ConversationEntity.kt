package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("lorebook_ids", defaultValue = "[]")
    val lorebookIds: String = "[]",
    @ColumnInfo("expert_ids", defaultValue = "[]")
    val expertIds: String = "[]",
    @ColumnInfo("expert_team_ids", defaultValue = "[]")
    val expertTeamIds: String = "[]",
    // 只召唤了一位专家时：true 表示直接由该专家回复（单专家模式），false 表示交给主模型用 send_message 派发
    @ColumnInfo("expert_direct", defaultValue = "0")
    val expertDirect: Boolean = false,
    // 点了「AI 生成」后为 true：给模型暴露专家/专家团创建工具
    @ColumnInfo("expert_creator", defaultValue = "0")
    val expertCreator: Boolean = false,
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("folder_id", defaultValue = "")
    val folderId: String = "",
    @ColumnInfo("config", defaultValue = "")
    val config: String = "",
    // 最后一条消息的摘要，保存会话时从消息里算出来，会话列表直接读它，不用加载消息
    @ColumnInfo("preview", defaultValue = "")
    val preview: String = "",
)
