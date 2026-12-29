package me.rerere.rikkahub.data.repository

import kotlin.uuid.Uuid

/**
 * 专家移除台账（会话级，仅内存）：
 *
 * 记录「被用户移除的专家」，用于：
 * 1. 当轮内派发的 live 校验（轮开始时的专家快照已过时，移除必须立即对后续派发生效）；
 * 2. 每步系统提示词注入 `<removed_experts>` 块，让主模型明确知道哪些专家已不可用。
 *
 * 重新召唤该专家时清除对应条目；应用重启后台账丢失——重启后的幻觉调用由
 * AgentLoop 的未注册工具硬阻断文案兜底，无需持久化。
 */
class ExpertRemovalLedger {
    private val lock = Any()

    // conversationId -> (expertId -> expertName)
    private val removed = HashMap<Uuid, LinkedHashMap<Uuid, String>>()

    fun markRemoved(conversationId: Uuid, expertId: Uuid, expertName: String) {
        synchronized(lock) {
            removed.getOrPut(conversationId) { LinkedHashMap() }[expertId] = expertName
        }
    }

    /** 重新召唤该专家：台账清条目，提示词块随之消失 */
    fun clear(conversationId: Uuid, expertId: Uuid) {
        synchronized(lock) {
            removed[conversationId]?.remove(expertId)
        }
    }

    fun clearAll(conversationId: Uuid) {
        synchronized(lock) {
            removed.remove(conversationId)
        }
    }

    fun isRemoved(conversationId: Uuid, expertId: Uuid): Boolean {
        synchronized(lock) {
            return removed[conversationId]?.containsKey(expertId) == true
        }
    }

    /** 该会话被移除的专家列表（id, name），用于提示词注入 */
    fun removedOf(conversationId: Uuid): List<Pair<Uuid, String>> {
        synchronized(lock) {
            return removed[conversationId]?.map { (id, name) -> id to name }?.toList().orEmpty()
        }
    }
}
