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

    private fun qm(s: UplinkStore, max: Int, ttl: Long = 1_000_000L) = UplinkQueue(s, max, ttl) { t++ }

    @Test fun overflow_reports_dropped_not_silent() {
        val s = MemStore(); val q1 = qm(s, max = 3)
        (1..3).forEach { q1.add("c$it", "OUT-$it", "P", "n$it", persist = true) }
        val dropped = q1.add("c4", "OUT-4", "P", "n4", persist = true)
        assertEquals("вытесненное должно вернуться (для FAILED), а не пропасть", listOf("c1"), dropped.map { it.cid })
        assertEquals(3, q1.size())
        assertFalse("вытесненное не должно остаться на диске", "c1" in s.rows)
    }

    @Test fun ttl_expires_old_entries() {
        val s = MemStore(); val q1 = qm(s, max = 10, ttl = 100)
        q1.add("old", "OUT-old", "P", "n0", persist = true)
        t += 500                                   // прошло больше TTL
        q1.add("new", "OUT-new", "P", "n1", persist = true)
        assertEquals(listOf("old"), q1.expire().map { it.cid })
        assertEquals(listOf("OUT-new"), q1.pendingOuts())
        assertFalse("просроченное удаляется с диска", "old" in s.rows)
    }

    @Test fun restore_after_add_keeps_old_first_no_dup() {
        val st = MemStore()
        val prev = UplinkQueue(st, now = { 100L })          // прошлый запуск
        prev.add("A", "oA", null, null, true); prev.add("B", "oB", null, null, true)
        val q = UplinkQueue(st, now = { 200L })             // новый запуск, сокет ещё не открыт
        q.add("C", "oC", null, null, true)                  // текст до onOpen: и в базе, и в памяти
        q.add("M", "oM", null, "t", false)                  // медиа до onOpen: только память
        q.restore()
        assertEquals(listOf("oA", "oB", "oC", "oM"), q.pendingOuts())
        q.restore()                                         // повтор не меняет ничего
        assertEquals(listOf("oA", "oB", "oC", "oM"), q.pendingOuts())
        assertEquals(4, q.size())
    }
}
