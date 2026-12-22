package com.libcryptsafe

import com.libcryptsafe.db.OutboxPendingDao
import com.libcryptsafe.db.OutboxPendingEntity

/** №63а: UplinkStore поверх Room. DAO берётся ЛЕНИВО — при первом обращении, не в конструкторе:
 *  конструктор NetworkManager может быть на главном потоке, а Room там запрещён.
 *  Методы синхронные: звать только с фона (текст — IO-корутина, restore/ack — колбэки OkHttp). */
class RoomUplinkStore(daoProvider: () -> OutboxPendingDao) : UplinkStore {
    private val dao by lazy(daoProvider)   // lazy по умолчанию потокобезопасен

    override fun insert(e: UplinkEntry) =
        dao.insert(OutboxPendingEntity(e.cid, e.out, e.peer, e.tag, e.createdAt, e.attempts))

    override fun delete(cid: String) { dao.delete(cid) }

    // Всё, что пришло из базы, по определению было в store -> persisted = true.
    override fun loadAll(): List<UplinkEntry> = dao.loadAll().map {
        UplinkEntry(it.cid, it.out, it.peerId, it.tag, it.createdAt, it.attempts, persisted = true)
    }
}
