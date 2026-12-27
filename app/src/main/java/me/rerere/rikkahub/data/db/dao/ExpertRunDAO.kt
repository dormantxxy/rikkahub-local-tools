package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.ExpertRunEntity

@Dao
interface ExpertRunDAO {
    @Query("SELECT * FROM expert_runs WHERE id = :id")
    suspend fun getById(id: String): ExpertRunEntity?

    @Query("SELECT * FROM expert_runs WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    suspend fun listByConversation(conversationId: String): List<ExpertRunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ExpertRunEntity)

    @Query(
        "UPDATE expert_runs SET status = 'interrupted', error = :error, finishedAt = :now " +
            "WHERE status IN ('running', 'awaiting_approval')",
    )
    suspend fun interruptRunning(error: String, now: Long)

    @Query("DELETE FROM expert_runs WHERE conversationId = :conversationId")
    suspend fun deleteByConversation(conversationId: String)
}
