package com.libcryptsafe

import com.libcryptsafe.db.ChannelEntity
import com.libcryptsafe.db.MediaEntity
import com.libcryptsafe.db.MessageEntity
import com.libcryptsafe.db.PrekeyEntity
import com.libcryptsafe.db.SessionEntity
import com.libcryptsafe.util.PendingX3dh
import org.junit.Assert.assertEquals
import org.junit.Test

/** №71: объект с ключом или текстом, попавший в лог или ошибку, не должен их раскрыть. */
class SecretToStringTest {
    private val key = ByteArray(32) { 77 }
    private val text = "SECRET-TEXT"

    @Test fun secrets_are_not_printed() {
        val all: Map<String, Any> = linkedMapOf(
            "SessionEntity.kEnc" to SessionEntity("P", key, ByteArray(32), 1L),
            "SessionEntity.kAuth" to SessionEntity("P", ByteArray(32), key, 1L),
            "PrekeyEntity.privateKey" to PrekeyEntity(1, "OPK", 5, key, ByteArray(3), null, 1L),
            "ChannelEntity.privKey" to ChannelEntity("C", "t", true, key, 1L),
            "MediaEntity.storageKey" to MediaEntity(1L, "P", key, ByteArray(3), 1L),
            "MessageEntity.text" to MessageEntity(peerId = "P", text = text, isOwn = true, timestamp = 1L),
            "PendingX3dh.Item.text" to PendingX3dh.Item(text, "tag"),
            "DecryptedMessage.content" to SessionManager.DecryptedMessage(key, "P"),
            "Channel.privKey" to Channel("C", "t", true, key)
        )
        // Печатаем только ИМЕНА: сам тест не должен показывать то, что проверяет.
        val leaking = all.filterValues { v -> v.toString().let { "77" in it || text in it } }.keys.toList()
        assertEquals("печатают секрет", emptyList<String>(), leaking)
    }
}
