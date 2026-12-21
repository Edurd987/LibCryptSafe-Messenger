package com.libcryptsafe.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

// Синхронно: только НЕ с главного потока (Room сам бросит исключение — это маяк).
@Dao
interface OutboxPendingDao {
    // IGNORE, не REPLACE: REPLACE пересоздаёт строку и ломает порядок отправки.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(e: OutboxPendingEntity)

    @Query("DELETE FROM outbox_pending WHERE cid = :cid")
    fun delete(cid: String): Int

    // Порядок отправки: по времени, при равенстве — по порядку вставки.
    @Query("SELECT * FROM outbox_pending ORDER BY createdAt, rowid")
    fun loadAll(): List<OutboxPendingEntity>
}
