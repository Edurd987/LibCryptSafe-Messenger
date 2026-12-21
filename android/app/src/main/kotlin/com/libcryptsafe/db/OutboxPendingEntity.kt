package com.libcryptsafe.db

import androidx.room.Entity
import androidx.room.PrimaryKey

// №63а: исходящий кадр, ещё не подтверждённый релеем (relay_rcvd). Переживает перезапуск.
// Медиа сюда не пишется (persist=false, решение 07.09). Схема = MIGRATION_11_12 символ в символ.
@Entity(tableName = "outbox_pending")
data class OutboxPendingEntity(
    @PrimaryKey val cid: String,
    val out: String,
    val peerId: String?,
    val tag: String?,
    val createdAt: Long,
    val attempts: Int
)
