package com.libcryptsafe

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.libcryptsafe.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

// №63в: приём текста на настоящем SQLite (в памяти).
class InboundStoreTest {
    private lateinit var db: AppDatabase
    private val p = "PEER"

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
    }
    @After fun close() { db.close() }

    private fun texts(): List<String> = db.query("SELECT text FROM messages ORDER BY id", null).use { c ->
        val out = ArrayList<String>(); while (c.moveToNext()) out.add(c.getString(0)); out
    }

    @Test fun duplicate_stored_once_but_acked() = runBlocking<Unit> {
        val st = InboundStore(db) { true }
        val a = st.storeChat(p, "n1", "hi")
        val b = st.storeChat(p, "n1", "hi")
        assertTrue(a.msgId > 0); assertTrue(a.ack)
        assertEquals(-1L, b.msgId); assertTrue(b.ack)
        assertEquals(listOf("hi"), texts())
    }

    // Сбой между отметкой и записью: повтор от релея обязан сохраниться.
    @Test fun crash_between_mark_and_insert_is_retryable() = runBlocking<Unit> {
        var boom = true
        val st = InboundStore(db) { if (boom) throw IllegalStateException("boom"); true }
        try { st.storeChat(p, "n1", "hi"); fail("ожидался сбой") } catch (_: IllegalStateException) {}
        boom = false
        assertTrue("повтор отброшен = потеря", st.storeChat(p, "n1", "hi").msgId > 0)
        assertEquals(listOf("hi"), texts())
    }

    @Test fun json_like_text_from_stranger_is_flagged() = runBlocking<Unit> {
        val r = InboundStore(db) { false }.storeChat(p, "n1", "{\"a\":1}")
        assertTrue(r.msgId > 0); assertFalse(r.ack)
        assertEquals(1, db.messageDao().countFromStranger(p))
    }

    @Test fun json_like_text_is_kept_verbatim() = runBlocking<Unit> {
        InboundStore(db) { true }.storeChat(p, "n1", "{\"v\":1}")
        assertEquals(listOf("{\"v\":1}"), texts())
    }

    // Лимит хранения для незнакомца (№45b): сверх него не сохраняем и ✓✓ не шлём.
    @Test fun stranger_limit_is_enforced() = runBlocking<Unit> {
        val st = InboundStore(db) { false }
        val r = (1..100).map { st.storeChat(p, "n$it", "m$it") }
        assertEquals(20, r.count { it.msgId > 0 })
        assertEquals(20, texts().size)
        assertTrue(r.none { it.ack })
    }
}
