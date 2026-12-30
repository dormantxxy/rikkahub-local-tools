package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    // 使用与 messages 相同的 JSON 编码，保守保留所有分支中出现的 URL。
    @Query("SELECT EXISTS(SELECT 1 FROM message_node WHERE instr(messages, :encodedFileUrl) > 0)")
    suspend fun hasFileReference(encodedFileUrl: String): Boolean

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    /** 只取 id 与 node_index：增量写入判断存在性与位置用，不读 messages 大字段 */
    @Query("SELECT id, node_index AS nodeIndex FROM message_node WHERE conversation_id = :conversationId")
    suspend fun getNodeIndexes(conversationId: String): List<MessageNodeIndexRow>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    @Query("DELETE FROM message_node WHERE id IN (:nodeIds)")
    suspend fun deleteByIds(nodeIds: List<String>)

    @Query("UPDATE message_node SET node_index = :nodeIndex, select_index = :selectIndex WHERE id = :id")
    suspend fun updateNodePosition(id: String, nodeIndex: Int, selectIndex: Int)

    @Query("UPDATE message_node SET node_index = :nodeIndex WHERE id = :id")
    suspend fun updateNodeIndex(id: String, nodeIndex: Int)

    @Query("UPDATE message_node SET select_index = :selectIndex WHERE id = :id")
    suspend fun updateSelectIndex(id: String, selectIndex: Int)

    // 消息节点数（重新生成的分支不另算）
    @Query("SELECT COUNT(*) FROM message_node")
    suspend fun countAll(): Int
}

data class MessageNodeIndexRow(
    val id: String,
    val nodeIndex: Int,
)
