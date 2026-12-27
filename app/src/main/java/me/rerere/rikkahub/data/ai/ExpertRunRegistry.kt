package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlin.uuid.Uuid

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
    private val runs = HashMap<Uuid, HashMap<Uuid, HashMap<String, CompletableDeferred<Unit>>>>()

    /** 注册一个活跃运行，返回取消信号；runExpert 结束时 [unregister]（带 signal 身份校验，防 toolCallId 复用误删） */
    fun register(
        conversationId: Uuid,
        expertId: Uuid,
        toolCallId: String,
        signal: CompletableDeferred<Unit>,
    ) {
        synchronized(lock) {
            runs.getOrPut(conversationId) { HashMap() }
                .getOrPut(expertId) { HashMap() }[toolCallId] = signal
        }
    }

    /** 注销（幂等 + 身份校验）：自然完成、失败、被取消后都要调用 */
    fun unregister(conversationId: Uuid, expertId: Uuid, toolCallId: String, signal: CompletableDeferred<Unit>) {
        synchronized(lock) {
            val byExpert = runs[conversationId] ?: return
            val byCall = byExpert[expertId] ?: return
            // 只删属于自己的 signal：toolCallId 被 provider 复用时不会误删新 run 的注册
            if (byCall[toolCallId] === signal) {
                byCall.remove(toolCallId)
                if (byCall.isEmpty()) byExpert.remove(expertId)
                if (byExpert.isEmpty()) runs.remove(conversationId)
            }
        }
    }

    /** 取消指定专家的全部活跃运行；返回触发的数量（幂等：已完成的 signal 不会重复计数） */
    fun cancelExperts(conversationId: Uuid, expertIds: Set<Uuid>): Int {
        val targets = synchronized(lock) {
            runs[conversationId]?.filterKeys { it in expertIds }?.values
                ?.flatMap { it.values.toList() }.orEmpty()
        }
        targets.forEach { it.complete(Unit) }
        return targets.size
    }

    /** 取消该会话的全部活跃运行（删除会话 / 关闭 AI 生成清空召唤时使用） */
    fun cancelConversation(conversationId: Uuid): Int {
        val targets = synchronized(lock) {
            runs.remove(conversationId)?.values?.flatMap { it.values.toList() }.orEmpty()
        }
        targets.forEach { it.complete(Unit) }
        return targets.size
    }
}
