package com.libcryptsafe

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.OutboxPendingDao
import com.libcryptsafe.db.OutboxPendingEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// №63а: настоящий DAO на настоящем SQLite (в памяти). Без SQLCipher — проверяем логику запросов.
class OutboxPendingDaoTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: OutboxPendingDao

    private fun e(cid: String, t: Long, out: String = "o-$cid", peer: String? = "P", tag: String? = null) =
        OutboxPendingEntity(cid, out, peer, tag, t, 0)

    @Before fun open() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
        dao = db.outboxDao()
    }
    @After fun close() { db.close() }

    @Test fun fields_roundtrip_including_nulls() {
        val a = e("c1", 100, peer = "PEER-A", tag = "TAG-1")
        val b = e("c2", 101, peer = null, tag = null)
        dao.insert(a); dao.insert(b)
        assertEquals(listOf(a, b), dao.loadAll())
    }

    @Test fun duplicate_cid_ignored_keeps_first_and_position() {
        dao.insert(e("c1", 100, out = "first"))
        dao.insert(e("c2", 100))
        dao.insert(e("c1", 100, out = "second"))
        val all = dao.loadAll()
        assertEquals(listOf("c1", "c2"), all.map { it.cid })
        assertEquals("first", all[0].out)
    }

    @Test fun same_createdAt_keeps_insert_order() {
        dao.insert(e("c3", 100)); dao.insert(e("c1", 100)); dao.insert(e("c2", 100))
        assertEquals(listOf("c3", "c1", "c2"), dao.loadAll().map { it.cid })
    }

    @Test fun older_createdAt_first() {
        dao.insert(e("x", 200)); dao.insert(e("y", 100))
        assertEquals(listOf("y", "x"), dao.loadAll().map { it.cid })
    }

    @Test fun delete_reports_count() {
        dao.insert(e("c1", 100))
        assertEquals(1, dao.delete("c1"))
        assertEquals(0, dao.delete("c1"))
        assertEquals(0, dao.loadAll().size)
    }
}
