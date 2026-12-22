package com.libcryptsafe

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.libcryptsafe.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// №63а шаг 4б: адаптер UplinkStore -> Room на настоящем SQLite (в памяти).
class RoomUplinkStoreTest {
    private lateinit var db: AppDatabase

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
    }
    @After fun close() { db.close() }

    // База не открывается в конструкторе: он может быть на главном потоке.
    @Test fun provider_not_called_until_first_use() {
        var calls = 0
        val st = RoomUplinkStore { calls++; db.outboxDao() }
        assertEquals(0, calls)
        st.loadAll(); st.loadAll()
        assertEquals(1, calls)
    }

    @Test fun roundtrip_all_fields() {
        val st = RoomUplinkStore { db.outboxDao() }
        val a = UplinkEntry("c1", "oA", "PEER", "TAG", 100L, attempts = 2)
        val b = UplinkEntry("c2", "oB", null, null, 101L)
        st.insert(a); st.insert(b)
        assertEquals(listOf(a, b).map { it.copy(persisted = true) }, st.loadAll())
        st.delete("c1")
        assertEquals(listOf("c2"), st.loadAll().map { it.cid })
    }

    @Test fun queue_survives_restart_on_real_db() {
        val st = RoomUplinkStore { db.outboxDao() }
        UplinkQueue(st, now = { 100L }).add("A", "oA", "P", "n1", true)
        val q = UplinkQueue(st, now = { 200L })      // «перезапуск»: новая очередь, та же база
        q.restore()
        assertEquals(listOf("oA"), q.pendingOuts())
        q.ack("A")
        assertEquals(0, st.loadAll().size)
    }
}
