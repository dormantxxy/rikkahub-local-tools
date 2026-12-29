package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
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

    /** 统一详情状态条目：loaded 表示已确认查过或已有数据；active 表示当前进程内仍在运行 */
    data class ExpertRunEntry(val run: ExpertRun?, val loaded: Boolean, val active: Boolean)

    private val _entries = MutableStateFlow<Map<String, ExpertRunEntry>>(emptyMap())
    private val entryLock = Any()
    private val entryCache = LinkedHashMap<String, ExpertRunEntry>(16, 0.75f, true)
    private val deletedConversations = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val entriesScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inFlightLock = Any()
    private val inFlight = HashMap<String, Deferred<ExpertRun?>>()

    /** 订阅单条专家详情流（纯内存流推送；首次订阅且内存无数据时才触发一次单航班后台读库） */
    fun observeEntry(id: String?): Flow<ExpertRunEntry> {
        if (id == null) return kotlinx.coroutines.flow.flowOf(ExpertRunEntry(null, loaded = true, active = false))
        return _entries.map { it[id] ?: ExpertRunEntry(null, loaded = false, active = false) }
            .distinctUntilChanged()
            .onStart { launchEnsureLoaded(id) }
    }

    fun peekEntry(id: String?): ExpertRunEntry =
        id?.let { _entries.value[it] } ?: ExpertRunEntry(null, loaded = id == null, active = false)

    private fun entryWeight(run: ExpertRun?): Int =
        run?.steps?.sumOf { it.text.length + it.input.length + it.output.length } ?: 0

    private fun publishEntry(id: String, entry: ExpertRunEntry) {
        updateEntry(id) { entry }
    }

    private fun updateEntry(id: String, merge: (ExpertRunEntry?) -> ExpertRunEntry) {
        synchronized(entryLock) {
            val entry = merge(entryCache[id])
            val convId = entry.run?.conversationId
            if (convId != null && convId in deletedConversations) return
            entryCache.remove(id)
            entryCache[id] = entry
            while (true) {
                val terminals = entryCache.filterValues { !it.active }
                val overCount = terminals.size > MAX_TERMINAL_ENTRIES
                val overWeight = terminals.values.sumOf { entryWeight(it.run) } > MAX_TERMINAL_WEIGHT
                if (!overCount && !overWeight) break
                val eldest = terminals.keys.firstOrNull() ?: break
                entryCache.remove(eldest)
            }
            _entries.value = HashMap(entryCache)
        }
    }

    /** 删除会话后清理内存详情缓存，并记录墓碑防止迟到的 finish 复活条目或回写库 */
    fun onConversationDeleted(conversationId: String) {
        deletedConversations.add(conversationId)
        synchronized(entryLock) {
            entryCache.entries.removeAll { it.value.run?.conversationId == conversationId }
            _entries.value = HashMap(entryCache)
        }
        _activeRuns.update { map -> map.filterValues { it.conversationId != conversationId } }
    }

    private fun launchEnsureLoaded(id: String) {
        val existing = _entries.value[id]
        if (existing != null && (existing.loaded || existing.run != null)) return
        synchronized(inFlightLock) {
            val current = _entries.value[id]
            if (current != null && (current.loaded || current.run != null)) return
            if (inFlight.containsKey(id)) return
            val deferred = entriesScope.async { loadFromDbOnce(id) }
            inFlight[id] = deferred
            deferred.invokeOnCompletion {
                synchronized(inFlightLock) {
                    if (inFlight[id] === deferred) inFlight.remove(id)
                }
            }
        }
    }

    private suspend fun loadFromDbOnce(id: String): ExpertRun? {
        orphanCleanupDone.await()
        _entries.value[id]?.let { if (it.run != null || it.loaded) return it.run }
        val entity = withContext(Dispatchers.IO) {
            try {
                dao.getById(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "load expert run $id failed", e)
                null
            }
        }
        val loaded = if (entity == null) null else withContext(Dispatchers.Default) {
            val model = entity.toModel()
            if (model.isRunning && _activeRuns.value[id] == null) {
                val finishTime = model.finishedAt ?: System.currentTimeMillis()
                model.copy(
                    finishedAt = finishTime,
                    steps = model.steps.map { st ->
                        if (st.finishedAt != null) st else st.copy(finishedAt = maxOf(finishTime, st.startedAt))
                    },
                )
            } else model
        }
        val convId = loaded?.conversationId
        val isDeleted = convId != null && convId in deletedConversations
        var result: ExpertRun? = null
        updateEntry(id) { current ->
            val finalRun = if (current?.active == true || current?.run != null) current.run else (if (isDeleted) null else loaded)
            result = finalRun
            ExpertRunEntry(finalRun, loaded = true, active = current?.active == true)
        }
        return result
    }

    suspend fun getRun(id: String): ExpertRun? {
        _activeRuns.value[id]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching { dao.getById(id)?.toModel() }.getOrNull()
        }
    }

    /** 只更新内存里的实时状态（流式每个 chunk 调用，很轻，不写库） */
    fun publishActive(run: ExpertRun) {
        if (run.conversationId in deletedConversations) return
        _activeRuns.update { it + (run.id to run) }
        publishEntry(run.id, ExpertRunEntry(run, loaded = true, active = run.isRunning))
    }

    /** 运行中过程落库：只 UPDATE stepsJson（条件 status=running）；0 行时 insertIgnore 只建不覆盖，绝不写回终态 */
    suspend fun persistProgress(run: ExpertRun) {
        val entity = withContext(Dispatchers.Default) { run.toEntity() }
        if (entity.conversationId in deletedConversations) return
        withContext(Dispatchers.IO) {
            try {
                val updated = dao.updateStepsWhileRunning(entity.id, entity.stepsJson)
                if (updated == 0) dao.insertIgnore(entity)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "persistProgress expert run ${run.id} failed", e)
            }
        }
    }

    /** 只落库（调用方节流，比如每 800ms 或关键节点才写） */
    suspend fun persist(run: ExpertRun) {
        if (run.conversationId in deletedConversations) return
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
        if (run.conversationId !in deletedConversations) {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching { dao.upsert(run.toEntity()) }
                    .onFailure { Log.w(TAG, "finish expert run ${run.id} failed", it) }
            }
        }
        if (run.conversationId !in deletedConversations) {
            publishEntry(run.id, ExpertRunEntry(run, loaded = true, active = false))
            _activeRuns.update { it + (run.id to run) }
        }
        cleanupScope.launch {
            delay(3000)
            _activeRuns.update { current ->
                val cur = current[run.id]
                if (cur != null && !cur.isRunning && cur.finishedAt == run.finishedAt) current - run.id else current
            }
        }
    }

    /** 启动孤儿清理：DB 里残留的运行中记录一律标记为已中断（进程死亡后 registry 内存态已丢失） */
    suspend fun interruptOrphans() {
        withContext(Dispatchers.IO) {
            runCatching { dao.interruptRunning(ERROR_ORPHAN, System.currentTimeMillis()) }
                .onFailure { Log.w(TAG, "interrupt orphan expert runs failed", it) }
        }
    }

    /**
     * 给非运行中的记录补齐步骤 finishedAt。
     *
     * 孤儿清理（[ExpertRunDAO.interruptRunning]）只改行级 status/finishedAt，stepsJson 原样不动，
     * 最后一条思考步骤的 finishedAt 仍是 null：详情页按 `finishedAt == null` 判定仍在运行
     * （ChatMessageReasoning 的 loading），计时会一直加下去。读库时按记录自身的 finishedAt 补齐，
     * 纯展示层归一化、不回写库；steps 解析失败时为空表，直接原样返回。
     */
    private fun List<ExpertRunStep>.fillTerminalFinishedAt(recordFinishedAt: Long?): List<ExpertRunStep> {
        if (none { it.finishedAt == null }) return this
        val fallback = recordFinishedAt ?: System.currentTimeMillis()
        return map { step ->
            // maxOf：老记录里 startedAt 可能晚于记录完成时间，避免算出负耗时
            if (step.finishedAt != null) step else step.copy(finishedAt = maxOf(fallback, step.startedAt))
        }
    }

    companion object {
        private const val TAG = "ExpertRunRepository"
        private const val ERROR_ORPHAN = "应用退出导致任务中断"
        private const val STATUS_RUNNING = "running"
        private const val MAX_TERMINAL_ENTRIES = 24
        private const val MAX_TERMINAL_WEIGHT = 4_000_000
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
            .getOrDefault(emptyList())
            // 非运行中的记录步骤必须都有 finishedAt，否则详情页思考条会无限计时
            .let { steps -> if (status == STATUS_RUNNING) steps else steps.fillTerminalFinishedAt(finishedAt) },
        error = error,
        createdAt = createdAt,
        finishedAt = finishedAt,
    )
}
