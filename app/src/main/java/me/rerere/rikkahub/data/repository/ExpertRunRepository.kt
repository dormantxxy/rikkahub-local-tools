package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    /** 终态落库后的延迟移除用独立作用域，不阻塞调用方（被取消的协程也能完成落库） */
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
    )

    // 启动孤儿清理完成屏障：首个 save 必须等清理做完，避免把活跃 run 误标为中断
    private val orphanCleanupDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    init {
        // 启动孤儿清理：进程死亡后 DB 里残留的 running 记录标记为已中断（绝不恢复执行）
        cleanupScope.launch {
            interruptOrphans()
            orphanCleanupDone.complete(Unit)
        }
    }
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

    /** 运行开始时用：等孤儿清理完成后，内存实时状态 + 立即落库 */
    suspend fun save(run: ExpertRun) {
        orphanCleanupDone.await()
        publishActive(run)
        persist(run)
    }

    /**
     * 结束：立即落最终状态，3 秒后才从活跃表移除（期间详情页沿用内存里的运行记录，不会闪回无记录）。
     * 3 秒等待放在独立作用域里调度，不阻塞调用方——被取消的协程（如移除专家）也能立刻完成落库。
     */
    suspend fun finish(run: ExpertRun) {
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching { dao.upsert(run.toEntity()) }
                .onFailure { Log.w(TAG, "finish expert run ${run.id} failed", it) }
        }
        // 立即发布终态（3 秒缓冲期内详情页显示终态而不是残留的运行中快照），随后移出活跃表
        publishActive(run)
        cleanupScope.launch {
            delay(3000)
            _activeRuns.update { it - run.id }
        }
    }

    /** 启动孤儿清理：DB 里残留的运行中记录一律标记为已中断（进程死亡后 registry 内存态已丢失） */
    suspend fun interruptOrphans() {
        withContext(Dispatchers.IO) {
            runCatching { dao.interruptRunning(ERROR_ORPHAN, System.currentTimeMillis()) }
                .onFailure { Log.w(TAG, "interrupt orphan expert runs failed", it) }
        }
    }

    companion object {
        private const val TAG = "ExpertRunRepository"
        private const val ERROR_ORPHAN = "应用退出导致任务中断"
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
