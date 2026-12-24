package com.libcryptsafe.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "messages")
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val peerId: String,           // с кем диалог: стабильный ID собеседника XXXX-XXXX-XXXX-XXXX
    val text: String,
    val isOwn: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
    val status: String = "SENT",  // SENT, DELIVERED, READ, PENDING
    val nonce: String? = null,    // свои сообщения: nonce для ACK (переживает перезапуск); у входящих/старых — null
    // №45b: получено, пока отправитель НЕ был в контактах («запрос»). Снимается при добавлении в контакты.
    @ColumnInfo(defaultValue = "0") val fromStranger: Boolean = false
) {
    // №71: ключи и текст в toString() не печатаем — объект может попасть в лог или ошибку.
    override fun toString() = "MessageEntity(id=$id, isOwn=$isOwn, status=$status)"
}
