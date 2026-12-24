package com.libcryptsafe

import androidx.room.withTransaction
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.MessageEntity

/** №63в: входящий текст — на диск ОДНОЙ транзакцией (отметка seenNonce + сообщение), без Activity.
 *  Только после возврата можно слать relay_ack и ✓✓. Текст хранится как есть, вторично как JSON не разбирается. */
class InboundStore(private val db: AppDatabase, private val isContact: (String) -> Boolean) {
    /** msgId > 0 — сохранено; -1 — повтор или лимит незнакомца. ack — можно ли слать ✓✓. */
    data class Result(val msgId: Long, val ack: Boolean)

    suspend fun storeChat(peerId: String, nonce: String, text: String): Result = db.withTransaction {
        val fresh = db.seenNonceDao().markSeen(peerId, nonce)
        val contact = isContact(peerId)
        val stored = if (contact) 0 else db.messageDao().countFromStranger(peerId)
        val verdict = StrangerPolicy.chat(contact, fresh, stored)
        val id = if (verdict.store) db.messageDao().insert(
            MessageEntity(peerId = peerId, text = text, isOwn = false, fromStranger = !contact, status = "NONE")) else -1L
        Result(id, verdict.ack)
    }
}
