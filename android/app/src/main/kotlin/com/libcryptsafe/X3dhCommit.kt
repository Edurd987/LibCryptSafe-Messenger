package com.libcryptsafe

import androidx.room.withTransaction
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.SessionEntity

/** №63в (7б): первое сообщение X3DH — отметка auth_sig, удаление OPK, сессия и сам текст ОДНОЙ транзакцией.
 *  Сбой на любом шаге откатывает всё: OPK цел, отметки нет, повтор от релея расшифруется снова. */
object X3dhCommit {
    /** false — повтор (auth_sig уже видели), ничего не изменено. */
    suspend fun commit(db: AppDatabase, session: SessionEntity, authSigId: String, opkId: Int?,
                       store: (suspend () -> Unit)?): Boolean = db.withTransaction {
        val fresh = authSigId.isEmpty() || db.seenNonceDao().markSeen(session.peerId, "x3dh:" + authSigId)
        if (fresh) {
            opkId?.let { db.prekeyDao().deleteOpkById(it) }   // Forward Secrecy
            db.sessionDao().upsert(session)
            store?.invoke()
        }
        fresh
    }
}
