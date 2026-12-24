package com.libcryptsafe

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.OutboxPendingEntity
import com.libcryptsafe.db.SessionEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

// №63г: отправка первого сообщения X3DH на настоящем SQLite (в памяти).
class X3dhOutCommitTest {
    private lateinit var db: AppDatabase
    private val p = "PEER"
    private fun session() = SessionEntity(p, ByteArray(32), ByteArray(32), 1L)
    private fun env() = OutboxPendingEntity("c1", "out1", p, "nonce1", 100L, 0)

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
    }
    @After fun close() { db.close() }

    @Test fun session_and_envelope_saved_together() = runBlocking<Unit> {
        X3dhOutCommit.commit(db, session()) { env() }
        assertNotNull(db.sessionDao().getSession(p))
        assertEquals(listOf(env()), db.outboxDao().loadAll())
    }

    // Сбой между сессией и конвертом: сессии быть НЕ должно, тогда X3DH просто начнётся заново.
    @Test fun crash_before_envelope_leaves_no_session() = runBlocking<Unit> {
        try {
            X3dhOutCommit.commit(db, session()) { throw IllegalStateException("boom") }
            fail("ожидался сбой")
        } catch (_: IllegalStateException) {}
        assertNull("сессия без конверта = получатель не расшифрует ничего", db.sessionDao().getSession(p))
        assertEquals(0, db.outboxDao().loadAll().size)
    }
}
