package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

    /** 只更新内存里的实时状态（流式每个 chunk 调用，很轻，不写库） */
    fun publishActive(run: ExpertRun) {
        _activeRuns.update { it + (run.id to run) }
    }

    /** 只落库（调用方节流，比如每 800ms 或关键节点才写） */
    suspend fun persist(run: ExpertRun) {
        withContext(Dispatchers.IO) {
            runCatching { dao.upsert(run.toEntity()) }
                .onFailure { Log.w(TAG, "persist expert run ${run.id} failed", it) }
        }
    }

    /** 运行开始时用：内存实时状态 + 立即落库 */
    suspend fun save(run: ExpertRun) {
        publishActive(run)
        persist(run)
    }

    /** 结束：先落最终状态，等界面稳 3 秒再从活跃表移除（期间详情页沿用内存里的运行记录，不会闪回无记录） */
    suspend fun finish(run: ExpertRun) {
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching { dao.upsert(run.toEntity()) }
                .onFailure { Log.w(TAG, "finish expert run ${run.id} failed", it) }
        }
        withContext(NonCancellable) {
            delay(3000)
        }
        _activeRuns.update { it - run.id }
    }

    companion object {
        private const val TAG = "ExpertRunRepository"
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
            .onFailure { Log.w(TAG, "decode steps of expert run $id failed", it) }
            .getOrDefault(emptyList()),
        error = error,
        createdAt = createdAt,
        finishedAt = finishedAt,
    )
}
