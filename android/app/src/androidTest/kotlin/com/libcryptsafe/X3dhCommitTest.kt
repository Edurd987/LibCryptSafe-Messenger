package com.libcryptsafe

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.SessionEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

// №63в (7б): фиксация первого сообщения X3DH на настоящем SQLite (в памяти).
class X3dhCommitTest {
    private lateinit var db: AppDatabase
    private val p = "PEER"
    private fun session() = SessionEntity(p, ByteArray(32), ByteArray(32), 1L)

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
    }
    @After fun close() { db.close() }

    // Сбой при записи текста: ни отметки, ни сессии, и повтор от релея проходит.
    @Test fun crash_in_store_rolls_back_everything() = runBlocking<Unit> {
        try {
            X3dhCommit.commit(db, session(), "sig1", null) { throw IllegalStateException("boom") }
            fail("ожидался сбой")
        } catch (_: IllegalStateException) {}
        assertFalse("отметка осталась = повтор отклонят, текст потерян", db.seenNonceDao().isSeen(p, "x3dh:sig1"))
        assertNull(db.sessionDao().getSession(p))
        var stored = 0
        assertTrue(X3dhCommit.commit(db, session(), "sig1", null) { stored++ })
        assertEquals(1, stored)
        assertNotNull(db.sessionDao().getSession(p))
    }

    @Test fun replay_is_rejected_and_not_stored() = runBlocking<Unit> {
        var stored = 0
        assertTrue(X3dhCommit.commit(db, session(), "sig1", null) { stored++ })
        assertFalse(X3dhCommit.commit(db, session(), "sig1", null) { stored++ })
        assertEquals(1, stored)
    }
}
