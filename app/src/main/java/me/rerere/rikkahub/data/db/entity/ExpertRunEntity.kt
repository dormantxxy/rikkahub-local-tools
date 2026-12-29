package me.rerere.rikkahub.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 专家运行记录（思考/工具调用过程），主键为 send_message 的 toolCallId；不参与发给模型的上下文 */
@Entity(
    tableName = "expert_runs",
    indices = [Index(value = ["conversationId"])],
)
data class ExpertRunEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val expertId: String,
    val expertName: String,
    val expertIcon: String,
    val modelName: String,
    val status: String,
    val stepsJson: String,
    val error: String,
    val createdAt: Long,
    val finishedAt: Long?,
)
