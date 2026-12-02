package com.fletcheese.checklist.data.shared

import com.fletcheese.checklist.data.ChecklistItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedListMergeTest {
    private fun item(id: String, label: String, checked: Boolean = false, sort: String = "") =
        ChecklistItem(id = id, label = label, isChecked = checked, sortString = sort)

    @Test
    fun seedMarksEverythingDirtyAtTimeOne() {
        val st = SharedListMerge.seed("L", listOf(item("a", "Milk", sort = "10"), item("b", "Eggs", checked = true)))
        assertEquals("L", st.listId)
        assertTrue(st.seeded)
        val push = SharedListMerge.dirtyItems(st).associateBy { it.id }
        assertEquals(2, push.size)
        assertEquals(1L, push["a"]!!.updatedAt)
        assertEquals("10", push["a"]!!.sort)
        assertTrue(push["b"]!!.checked)
    }

    @Test
    fun recordLocalFindsAddsEditsTicksAndDeletes() {
        var st = SharedListMerge.seed("L", listOf(item("a", "Milk"), item("b", "Eggs"), item("c", "Bread")))
        st = SharedListMerge.ackPushed(st, SharedListMerge.dirtyItems(st))
        assertTrue(SharedListMerge.dirtyItems(st).isEmpty())

        assertNull(SharedListMerge.recordLocal(st, listOf(item("a", "Milk"), item("b", "Eggs"), item("c", "Bread")), 5000))

        val next = SharedListMerge.recordLocal(
            st, listOf(item("a", "Oat milk"), item("b", "Eggs", checked = true), item("d", "Jam")), 5000,
        )!!
        val dirty = SharedListMerge.dirtyItems(next).associateBy { it.id }
        assertEquals(setOf("a", "b", "c", "d"), dirty.keys)
        assertEquals("Oat milk", dirty["a"]!!.text)
        assertTrue(dirty["b"]!!.checked)
        assertTrue(dirty["c"]!!.deleted)
        assertEquals(5000L, dirty["d"]!!.updatedAt)
    }

    @Test
    fun aLocalEditAlwaysStampsPastTheStoredTime() {
        // This device's clock is behind the server's stamp on the item.
        var st = SharedListMerge.applyRemote(
            SharedListState(listId = "L", seeded = true),
            listOf(WireItem("a", "Milk", updatedAt = 9_000)), 1,
        ).state
        st = SharedListMerge.recordLocal(st, listOf(item("a", "Milk", checked = true)), 5_000)!!
        assertEquals(9_001L, st.items["a"]!!.updatedAt)
    }

    @Test
    fun remoteNewerWinsAndIsApplied() {
        var st = SharedListMerge.seed("L", listOf(item("a", "Milk")))
        st = SharedListMerge.ackPushed(st, SharedListMerge.dirtyItems(st))
        val r = SharedListMerge.applyRemote(
            st,
            listOf(WireItem("a", "Milk", checked = true, updatedAt = 2000), WireItem("w", "Bread", updatedAt = 2100)),
            7,
        )
        assertEquals(listOf("a", "w"), r.toApply.map { it.id })
        assertEquals(7L, r.state.seq)
        assertTrue(r.state.items["a"]!!.checked)
        assertFalse(r.state.items["w"]!!.dirty)
    }

    @Test
    fun localNewerDirtyEditIsKeptForThePush() {
        var st = SharedListState(listId = "L", seeded = true, items = mapOf("a" to SyncedItem("Milk", false, updatedAt = 1000)))
        st = SharedListMerge.recordLocal(st, listOf(item("a", "Milk", checked = true)), 3000)!!
        val r = SharedListMerge.applyRemote(st, listOf(WireItem("a", "Milk", checked = false, updatedAt = 2000)), 3)
        assertTrue(r.toApply.isEmpty())
        assertTrue(r.state.items["a"]!!.dirty)
        assertTrue(r.state.items["a"]!!.checked)
    }

    @Test
    fun remoteNewerBeatsAnOlderDirtyEdit() {
        var st = SharedListState(listId = "L", seeded = true, items = mapOf("a" to SyncedItem("Milk", false, updatedAt = 1000)))
        st = SharedListMerge.recordLocal(st, listOf(item("a", "Milk", checked = true)), 3000)!!
        val r = SharedListMerge.applyRemote(st, listOf(WireItem("a", "Milk", deleted = true, updatedAt = 4000)), 3)
        assertEquals(listOf("a"), r.toApply.map { it.id })
        assertTrue(r.state.items["a"]!!.deleted)
        assertFalse(r.state.items["a"]!!.dirty)
    }

    @Test
    fun ownEchoIsNotReapplied() {
        var st = SharedListMerge.seed("L", listOf(item("a", "Milk")))
        val sent = SharedListMerge.dirtyItems(st)
        st = SharedListMerge.ackPushed(st, sent)
        val r = SharedListMerge.applyRemote(st, listOf(WireItem("a", "Milk", updatedAt = 1)), 1)
        assertTrue(r.toApply.isEmpty())
    }

    @Test
    fun ackKeepsAnItemDirtyIfItChangedWhileInFlight() {
        var st = SharedListState(listId = "L", seeded = true, items = mapOf("a" to SyncedItem("Milk", false, updatedAt = 1000)))
        st = SharedListMerge.recordLocal(st, listOf(item("a", "Milk", checked = true)), 2000)!!
        val sent = SharedListMerge.dirtyItems(st)
        st = SharedListMerge.recordLocal(st, listOf(item("a", "Milk", checked = false)), 2500)!!
        st = SharedListMerge.ackPushed(st, sent)
        assertTrue(st.items["a"]!!.dirty)
    }

    @Test
    fun aRemoteDeleteOfAnUnknownItemIsNotApplied() {
        val r = SharedListMerge.applyRemote(SharedListState(listId = "L", seeded = true), listOf(WireItem("x", "Old", deleted = true, updatedAt = 5)), 2)
        assertTrue(r.toApply.isEmpty())
        assertTrue(r.state.items["x"]!!.deleted)
    }
}
