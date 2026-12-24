package com.libcryptsafe

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.MessageEntity
import com.libcryptsafe.db.OutboxPendingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

// №63г: какие сообщения считаются зависшими. Лишнее в списке = повторная отправка, пропуск = потеря.
class UnsentOwnTest {
    private lateinit var db: AppDatabase
    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
    }
    @After fun close() { db.close() }

    private suspend fun put(nonce: String?, ts: Long, own: Boolean = true, status: String = "PENDING") =
        db.messageDao().insert(MessageEntity(peerId = "P", text = "t", isOwn = own, timestamp = ts, status = status, nonce = nonce))

    @Test fun only_own_pending_missing_from_outbox() = runBlocking<Unit> {
        put("late", 300); put("early", 200)
        put("queued", 210)
        db.outboxDao().insert(OutboxPendingEntity("c1", "o", "P", "queued", 210, 0))
        db.outboxDao().insert(OutboxPendingEntity("c2", "o", "P", null, 211, 0))   // null в очереди не должен обнулить NOT IN
        put("sent", 220, status = "SENT"); put("delivered", 230, status = "DELIVERED")
        put("incoming", 240, own = false); put(null, 250); put("old", 99)
        assertEquals(listOf("early", "late"), db.messageDao().unsentOwn(100).map { it.nonce })
    }
}
