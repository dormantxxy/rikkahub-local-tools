package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import java.util.UUID

/**
 * 活跃专家运行的取消信号注册表（进程级，仅内存）。
 *
 * 关键设计：取消信号只在 runExpert 内部生效——runExpert 监听 [CompletableDeferred]，
 * 触发后取消自己的收集、写回「已被移除，任务中止」终态并**正常返回字符串**，
 * 绝不向 AgentLoop 的并行子协程外传取消（否则父循环收不到 Finished 事件会永久挂起）。
 *
 * 只提供句柄，不存运行状态（展示与落库由 ExpertRunRepository 负责）。
 */
class ExpertRunRegistry {
    private val lock = Any()

    // conversationId -> expertId -> (toolCallId -> signal)
    private val runs = HashMap<UUID, HashMap<UUID, HashMap<String, CompletableDeferred<Unit>>>>()

    /** 注册一个活跃运行，返回取消信号；runExpert 在 finally 中 [unregister] */
    fun register(conversationId: UUID, expertId: UUID, toolCallId: String): CompletableDeferred<Unit> {
        val signal = CompletableDeferred<Unit>()
        synchronized(lock) {
            runs.getOrPut(conversationId)
                .getOrPut(expertId) { HashMap() }[toolCallId] = signal
        }
        return signal
    }

    /** 注销（幂等）：自然完成、失败、被取消后都要调用 */
    fun unregister(conversationId: UUID, expertId: UUID, toolCallId: String) {
        synchronized(lock) {
            val byExpert = runs[conversationId] ?: return
            val byCall = byExpert[expertId] ?: return
            byCall.remove(toolCallId)
            if (byCall.isEmpty()) byExpert.remove(expertId)
            if (byExpert.isEmpty()) runs.remove(conversationId)
        }
    }

    /** 取消指定专家的全部活跃运行；返回触发的数量（幂等：已完成的 signal 不会重复计数） */
    fun cancelExperts(conversationId: UUID, expertIds: Set<UUID>): Int {
        val targets = synchronized(lock) {
            runs[conversationId]?.filterKeys { it in expertIds }?.values
                ?.flatMap { it.values.toList() }.orEmpty()
        }
        targets.forEach { it.complete(Unit) }
        return targets.size
    }

    /** 取消该会话的全部活跃运行（删除会话 / 关闭 AI 生成清空召唤时使用） */
    fun cancelConversation(conversationId: UUID): Int {
        val targets = synchronized(lock) {
            runs.remove(conversationId)?.values?.flatMap { it.values.toList() }.orEmpty()
        }
        targets.forEach { it.complete(Unit) }
        return targets.size
    }
}
