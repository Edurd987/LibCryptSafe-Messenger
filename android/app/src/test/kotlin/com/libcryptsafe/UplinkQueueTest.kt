package com.libcryptsafe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UplinkQueueTest {
    /** Хранилище в памяти: переживает «перезапуск», потому что живёт вне UplinkQueue. */
    private class MemStore : UplinkStore {
        val rows = LinkedHashMap<String, UplinkEntry>()
        override fun insert(e: UplinkEntry) { rows[e.cid] = e }
        override fun delete(cid: String) { rows.remove(cid) }
        override fun loadAll() = rows.values.sortedBy { it.createdAt }
    }
    private var t = 1000L
    private fun q(s: UplinkStore) = UplinkQueue(s) { t++ }

    @Test fun text_survives_restart() {
        val s = MemStore()
        q(s).add("c1", "OUT-1", "AAAA-BBBB", "nonce1", persist = true)
        val q2 = q(s).also { it.restore() }             // «перезапуск»: новый экземпляр, то же хранилище
        assertEquals("сообщение должно пережить перезапуск", listOf("OUT-1"), q2.pendingOuts())
    }

    @Test fun order_preserved_after_restart() {
        val s = MemStore(); val q1 = q(s)
        (1..5).forEach { q1.add("c$it", "OUT-$it", "P", "n$it", persist = true) }
        val q2 = q(s).also { it.restore() }
        assertEquals((1..5).map { "OUT-$it" }, q2.pendingOuts())
    }

    @Test fun ack_removes_from_store() {
        val s = MemStore(); val q1 = q(s)
        q1.add("c1", "OUT-1", "P", "n1", persist = true)
        q1.ack("c1")
        assertTrue("после relay_rcvd записи в хранилище быть не должно", s.rows.isEmpty())
    }

    @Test fun media_not_persisted() {
        val s = MemStore(); val q1 = q(s)
        q1.add("m1", "FRAME", "P", "media:t1", persist = false)
        assertTrue("медиа-кадр не должен попасть на диск", s.rows.isEmpty())
        assertEquals("но в памяти он есть — для переотправки", listOf("FRAME"), q1.pendingOuts())
    }

    @Test fun media_tag_more_frames() {
        val q1 = q(MemStore())
        q1.add("m1", "F1", "P", "media:t1", persist = false)
        q1.add("m2", "F2", "P", "media:t1", persist = false)
        assertTrue("остался второй кадр той же передачи", q1.ack("m1").second)
        assertFalse("кадров больше нет", q1.ack("m2").second)
    }
}
