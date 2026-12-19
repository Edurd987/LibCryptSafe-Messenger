package com.libcryptsafe

/**
 * №63а: очередь «телефон -> релей» (UPLINK-ACK). Запись живёт до relay_rcvd.
 * Чистый класс без Android: хранилище подключается через UplinkStore (Room в проде, память в тестах).
 * v1: текстовые записи пишутся в store ДО памяти и поднимаются restore() после перезапуска.
 */
data class UplinkEntry(
    val cid: String, val out: String, val peer: String?, val tag: String?,
    val createdAt: Long, val attempts: Int = 0,
    val persisted: Boolean = false,   // только в памяти: была ли запись в store (в БД не хранится)
)

interface UplinkStore {
    fun insert(e: UplinkEntry)
    fun delete(cid: String)
    fun loadAll(): List<UplinkEntry>   // в порядке createdAt
}

class UplinkQueue(
    private val store: UplinkStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mem = LinkedHashMap<String, UplinkEntry>()

    /** persist=false — медиа-кадры: только память (решение 07.09: медиа не оставляет следов на диске). */
    @Synchronized fun add(cid: String, out: String, peer: String?, tag: String?, persist: Boolean) {
        val e = UplinkEntry(cid, out, peer, tag, now(), persisted = persist)
        if (persist) store.insert(e)   // сначала диск: смерть процесса между шагами не теряет запись
        mem[cid] = e
    }

    /** relay_rcvd: снять запись. Возвращает её и признак «остались кадры с тем же tag». */
    @Synchronized fun ack(cid: String): Pair<UplinkEntry?, Boolean> {
        val r = mem.remove(cid)
        if (r?.persisted == true) store.delete(cid)
        val more = r?.tag != null && mem.values.any { it.tag == r.tag }
        return r to more
    }

    /** onOpen: что переотправить, в исходном порядке. */
    @Synchronized fun pendingOuts(): List<String> = mem.values.map { it.out }

    /** Запуск приложения: поднять очередь из хранилища. */
    @Synchronized fun restore() {
        store.loadAll().forEach { e -> if (e.cid !in mem) mem[e.cid] = e.copy(persisted = true) }
    }

    @Synchronized fun size() = mem.size
}
