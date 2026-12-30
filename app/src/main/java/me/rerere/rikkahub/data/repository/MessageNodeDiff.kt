package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.model.MessageNode
import kotlin.uuid.Uuid

/**
 * 增量写入时对节点要做的操作，分四类，互不重叠：
 *
 * - [rewrite]：新增节点，或 messages 变了 → 整行 REPLACE（要重新序列化大字段）
 * - [reindex]：messages 没变，只是 node_index 变了 → 只 UPDATE node_index
 * - [reselect]：messages 和 node_index 都没变，只是 selectIndex 变了（切分支）→ 只 UPDATE select_index
 * - [removed]：上次落库有、这次没有了 → DELETE
 */
internal data class MessageNodeDiff(
    val rewrite: List<IndexedNode>,
    val reindex: List<ReindexedNode>,
    val reselect: List<ReselectedNode>,
    val removed: List<Uuid>,
)

internal data class IndexedNode(
    val node: MessageNode,
    val nodeIndex: Int,
)

internal data class ReindexedNode(
    val id: Uuid,
    val nodeIndex: Int,
    val selectIndex: Int,
    val selectIndexChanged: Boolean,
)

internal data class ReselectedNode(
    val id: Uuid,
    val selectIndex: Int,
)

/**
 * 对比上次落库的节点列表 [previous] 和这次要写的 [current]，算出最小的写入集合。
 *
 * 只比 [MessageNode.messages] 与 [MessageNode.selectIndex]：`isFavorite` 是加载时从收藏表
 * 查出来的运行时标记，不参与落库，不能因为它变化就重写整行。
 *
 * `messages != node.messages` 在列表是同一个引用时由 AbstractList.equals 直接返回，
 * 不会产生遍历开销；内容真的变了才会逐个元素比较，并据此决定重写。
 */
internal fun diffMessageNodes(
    previous: List<MessageNode>,
    current: List<MessageNode>,
): MessageNodeDiff {
    val previousIndexById = HashMap<Uuid, Int>(previous.size * 2)
    val previousById = HashMap<Uuid, MessageNode>(previous.size * 2)
    previous.forEachIndexed { index, node ->
        previousIndexById[node.id] = index
        previousById[node.id] = node
    }

    val currentIds = HashSet<Uuid>(current.size * 2)
    val rewrite = ArrayList<IndexedNode>()
    val reindex = ArrayList<ReindexedNode>()
    val reselect = ArrayList<ReselectedNode>()

    current.forEachIndexed { index, node ->
        currentIds.add(node.id)
        val old = previousById[node.id]
        if (old == null) {
            rewrite.add(IndexedNode(node, index))
            return@forEachIndexed
        }
        val messagesChanged = old.messages != node.messages
        val indexChanged = previousIndexById[node.id] != index
        when {
            messagesChanged -> rewrite.add(IndexedNode(node, index))
            indexChanged -> reindex.add(
                ReindexedNode(
                    id = node.id,
                    nodeIndex = index,
                    selectIndex = node.selectIndex,
                    selectIndexChanged = old.selectIndex != node.selectIndex,
                )
            )
            old.selectIndex != node.selectIndex -> reselect.add(ReselectedNode(node.id, node.selectIndex))
        }
    }

    val removed = previous.asSequence()
        .map { it.id }
        .filterNot { it in currentIds }
        .toList()

    return MessageNodeDiff(rewrite, reindex, reselect, removed)
}

/**
 * 数据库里的节点集合是否与内存中的上次落库状态一致。
 *
 * [dbIndexes] 是从数据库读出来的 `id -> node_index`。条数或位置对不上，说明内存和数据库
 * 已经不同步（例如上次落库被中断，或者有损坏节点在加载时被跳过），这时按增量写会留下
 * 错位数据，必须退回全量重写。
 */
internal fun isNodeStateConsistent(
    previous: List<MessageNode>,
    dbIndexes: Map<Uuid, Int>,
): Boolean {
    if (dbIndexes.size != previous.size) return false
    return previous.withIndex().all { (index, node) -> dbIndexes[node.id] == index }
}
