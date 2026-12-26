package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.db.dao.ExpertRunDAO
import me.rerere.rikkahub.data.db.entity.ExpertRunEntity
import me.rerere.rikkahub.data.model.ExpertRun
import me.rerere.rikkahub.data.model.ExpertRunStep

/**
 * 专家运行记录：运行中放内存 StateFlow 给界面实时看，结束落 Room（expert_runs）供历史回看。
 *
 * 只给界面看，不进入发给模型的上下文。
 */
class ExpertRunRepository(private val dao: ExpertRunDAO) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _activeRuns = MutableStateFlow<Map<String, ExpertRun>>(emptyMap())
    val activeRuns: StateFlow<Map<String, ExpertRun>> = _activeRuns

    suspend fun getRun(id: String): ExpertRun? {
        _activeRuns.value[id]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching { dao.getById(id)?.toModel() }.getOrNull()
        }
    }

    /** 运行中更新：内存实时状态 + 落库（调用方按 AgentEvent 粒度调用，不会太频繁） */
    suspend fun save(run: ExpertRun) {
        _activeRuns.update { it + (run.id to run) }
        withContext(Dispatchers.IO) {
            runCatching { dao.upsert(run.toEntity()) }
        }
    }

    /** 结束：先落最终状态再从活跃表移除（界面会回落到数据库读取） */
    suspend fun finish(run: ExpertRun) {
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching { dao.upsert(run.toEntity()) }
        }
        _activeRuns.update { it - run.id }
    }

    private fun ExpertRun.toEntity() = ExpertRunEntity(
        id = id,
        conversationId = conversationId,
        expertId = expertId,
        expertName = expertName,
        expertIcon = expertIcon,
        modelName = modelName,
        status = status,
        stepsJson = json.encodeToString(steps),
        error = error,
        createdAt = createdAt,
        finishedAt = finishedAt,
    )

    private fun ExpertRunEntity.toModel(): ExpertRun = ExpertRun(
        id = id,
        conversationId = conversationId,
        expertId = expertId,
        expertName = expertName,
        expertIcon = expertIcon,
        modelName = modelName,
        status = status,
        steps = runCatching { json.decodeFromString<List<ExpertRunStep>>(stepsJson) }
            .getOrDefault(emptyList()),
        error = error,
        createdAt = createdAt,
        finishedAt = finishedAt,
    )
}
