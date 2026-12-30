package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MessageNodeDiffTest {
    private fun node(
        messages: List<UIMessage>,
        selectIndex: Int = 0,
        id: Uuid = Uuid.random(),
        isFavorite: Boolean = false,
    ) = MessageNode(id = id, messages = messages, selectIndex = selectIndex, isFavorite = isFavorite)

    @Test
    fun `nothing changed produces no writes`() {
        val nodes = listOf(
            node(listOf(UIMessage.user("a"))),
            node(listOf(UIMessage.assistant("b"))),
        )

        val diff = diffMessageNodes(nodes, nodes.toList())

        assertTrue(diff.rewrite.isEmpty())
        assertTrue(diff.reindex.isEmpty())
        assertTrue(diff.reselect.isEmpty())
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `favorite flag alone does not trigger a rewrite`() {
        val first = node(listOf(UIMessage.user("a")))
        val previous = listOf(first)
        val current = listOf(first.copy(isFavorite = true))

        val diff = diffMessageNodes(previous, current)

        assertTrue(diff.rewrite.isEmpty())
        assertTrue(diff.reindex.isEmpty())
        assertTrue(diff.reselect.isEmpty())
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `appended node is rewritten`() {
        val previous = listOf(node(listOf(UIMessage.user("a"))))
        val added = node(listOf(UIMessage.assistant("b")))
        val current = previous + added

        val diff = diffMessageNodes(previous, current)

        assertEquals(listOf(added.id to 1), diff.rewrite.map { it.node.id to it.nodeIndex })
        assertTrue(diff.reindex.isEmpty())
        assertTrue(diff.reselect.isEmpty())
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `changed message content is rewritten in place`() {
        val id = Uuid.random()
        val previous = listOf(node(listOf(UIMessage.assistant("partial")), id = id))
        val current = listOf(node(listOf(UIMessage.assistant("full")), id = id))

        val diff = diffMessageNodes(previous, current)

        assertEquals(listOf(id to 0), diff.rewrite.map { it.node.id to it.nodeIndex })
        assertTrue(diff.reindex.isEmpty())
        assertTrue(diff.reselect.isEmpty())
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `switching branch only updates select index`() {
        val id = Uuid.random()
        val branches = listOf(UIMessage.assistant("first"), UIMessage.assistant("second"))
        val previous = listOf(node(branches, selectIndex = 0, id = id))
        val current = listOf(node(branches, selectIndex = 1, id = id))

        val diff = diffMessageNodes(previous, current)

        assertTrue(diff.rewrite.isEmpty())
        assertTrue(diff.reindex.isEmpty())
        assertEquals(listOf(id to 1), diff.reselect.map { it.id to it.selectIndex })
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `node inserted in the middle only reindexes the following nodes`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(listOf(UIMessage.assistant("b")))
        val inserted = node(listOf(UIMessage.user("inserted")))
        val previous = listOf(a, b)
        val current = listOf(a, inserted, b)

        val diff = diffMessageNodes(previous, current)

        assertEquals(listOf(inserted.id to 1), diff.rewrite.map { it.node.id to it.nodeIndex })
        assertEquals(listOf(b.id to 2), diff.reindex.map { it.id to it.nodeIndex })
        assertTrue(diff.reselect.isEmpty())
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `removed node is deleted and later nodes reindexed`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(listOf(UIMessage.assistant("b")))
        val c = node(listOf(UIMessage.user("c")))
        val previous = listOf(a, b, c)
        val current = listOf(a, c)

        val diff = diffMessageNodes(previous, current)

        assertTrue(diff.rewrite.isEmpty())
        assertEquals(listOf(c.id to 1), diff.reindex.map { it.id to it.nodeIndex })
        assertTrue(diff.reselect.isEmpty())
        assertEquals(listOf(b.id), diff.removed)
    }

    @Test
    fun `truncating the conversation deletes the dropped tail`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(listOf(UIMessage.assistant("b")))
        val c = node(listOf(UIMessage.user("c")))
        val previous = listOf(a, b, c)
        val current = listOf(a, b)

        val diff = diffMessageNodes(previous, current)

        assertTrue(diff.rewrite.isEmpty())
        assertTrue(diff.reindex.isEmpty())
        assertTrue(diff.reselect.isEmpty())
        assertEquals(listOf(c.id), diff.removed)
    }

    @Test
    fun `inserting a checkpoint in the middle reindexes the rest and rewrites the checkpoint`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(listOf(UIMessage.assistant("b")))
        val checkpoint = node(listOf(UIMessage.user("summary").copy(isContextCheckpoint = true)))
        val previous = listOf(a, b)
        val current = listOf(a, checkpoint, b)

        val diff = diffMessageNodes(previous, current)

        assertEquals(listOf(checkpoint.id to 1), diff.rewrite.map { it.node.id to it.nodeIndex })
        assertEquals(listOf(b.id to 2), diff.reindex.map { it.id to it.nodeIndex })
        assertTrue(diff.reselect.isEmpty())
    }

    @Test
    fun `changed content is rewritten instead of reindexed`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(listOf(UIMessage.assistant("b")))
        val previous = listOf(a, b)
        val current = listOf(
            a.copy(messages = listOf(UIMessage.user("a changed"))),
            b,
        )

        val diff = diffMessageNodes(previous, current)

        assertEquals(listOf(a.id to 0), diff.rewrite.map { it.node.id to it.nodeIndex })
        assertTrue(diff.reindex.isEmpty())
        assertTrue(diff.reselect.isEmpty())
    }

    @Test
    fun `moved and reselected node only reindexes`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(
            listOf(UIMessage.assistant("b1"), UIMessage.assistant("b2")),
            selectIndex = 0,
        )
        val previous = listOf(a, b)
        val current = listOf(
            node(listOf(UIMessage.user("new"))),
            a,
            b.copy(selectIndex = 1),
        )

        val diff = diffMessageNodes(previous, current)

        // 新节点整行重写；a 和 b 都移位，只更新 node_index；b 的 selectIndex 变化由整行重写覆盖
        assertEquals(listOf(0), diff.rewrite.map { it.nodeIndex })
        assertEquals(listOf(a.id to 1, b.id to 2), diff.reindex.map { it.id to it.nodeIndex })
        assertTrue(diff.reselect.isEmpty())
    }

    @Test
    fun `duplicate node ids do not crash and keep the id in the removal set out`() {
        // 正常情况不会出现重复 id，但历史数据可能有；至少不能崩溃，且不会把同 id 的节点误删
        val shared = Uuid.random()
        val first = node(listOf(UIMessage.user("first")), id = shared)
        val second = node(listOf(UIMessage.user("second")), id = shared)
        val previous = listOf(first, second)

        val diff = diffMessageNodes(previous, listOf(second))

        assertTrue(diff.removed.isEmpty())
        assertFalse(diff.rewrite.any { it.node.id != shared })
    }

    @Test
    fun `consistent state requires matching size and positions`() {
        val a = node(listOf(UIMessage.user("a")))
        val b = node(listOf(UIMessage.assistant("b")))
        val nodes = listOf(a, b)

        assertTrue(isNodeStateConsistent(nodes, mapOf(a.id to 0, b.id to 1)))
        assertFalse(isNodeStateConsistent(nodes, mapOf(a.id to 0)))
        assertFalse(isNodeStateConsistent(nodes, mapOf(a.id to 1, b.id to 0)))
        assertFalse(isNodeStateConsistent(nodes, mapOf(a.id to 0, b.id to 1, Uuid.random() to 2)))
        assertFalse(isNodeStateConsistent(nodes, emptyMap()))
    }
}
