package com.libcryptsafe

import androidx.room.withTransaction
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.OutboxPendingEntity
import com.libcryptsafe.db.SessionEntity

/** №63г: ОТПРАВИТЕЛЬ первого сообщения X3DH — сессия и готовый конверт ОДНОЙ транзакцией.
 *  Сессия без конверта = сломанный чат: мы шифруем ею всё дальше, а получатель о ней не знает.
 *  Пишем через DAO, не через UplinkQueue: её замок внутри транзакции дал бы взаимную блокировку. */
object X3dhOutCommit {
    suspend fun commit(db: AppDatabase, session: SessionEntity, envelope: () -> OutboxPendingEntity): OutboxPendingEntity = db.withTransaction {
        db.sessionDao().upsert(session)
        envelope().also { db.outboxDao().insert(it) }
    }
}
