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
    private val max: Int = 500,                    // было UNACKED_MAX в NetworkManager
    private val ttlMs: Long = 72L * 3600_000,      // 72 ч: переживает отключение сети на выходные
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mem = LinkedHashMap<String, UplinkEntry>()

    /** persist=false — медиа-кадры: только память (решение 07.09: медиа не оставляет следов на диске). */
    @Synchronized fun add(cid: String, out: String, peer: String?, tag: String?, persist: Boolean): List<UplinkEntry> {
        // переполнение: вытесняем самое старое, но НЕ молча — возвращаем вызывающему для FAILED
        val dropped = ArrayList<UplinkEntry>()
        while (mem.size >= max && cid !in mem) {
            val d = mem.remove(mem.keys.first())!!
            if (d.persisted) store.delete(d.cid)
            dropped += d
        }
        val e = UplinkEntry(cid, out, peer, tag, now(), persisted = persist)
        if (persist) store.insert(e)   // сначала диск: смерть процесса между шагами не теряет запись
        mem[cid] = e
        return dropped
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

    /** Поднять очередь из хранилища (зовётся из onOpen — фоновый поток).
     *  Чего нет в памяти — записи прошлого запуска, они СТАРШЕ всего в памяти: ставим вперёд.
     *  Что уже в памяти (текст, отправленный до onOpen) — не дублируем, порядок памяти сохраняем.
     *  Повторный вызов ничего не меняет. */
    @Synchronized fun restore() {
        val old = store.loadAll().filter { it.cid !in mem }.map { it.copy(persisted = true) }
        if (old.isEmpty()) return
        val cur = LinkedHashMap(mem)
        mem.clear()
        old.forEach { mem[it.cid] = it }
        mem.putAll(cur)
    }

    /** TTL: снять просроченные (для FAILED). */
    @Synchronized fun expire(): List<UplinkEntry> {
        val cut = now() - ttlMs
        val old = mem.values.filter { it.createdAt < cut }
        old.forEach { mem.remove(it.cid); if (it.persisted) store.delete(it.cid) }
        return old
    }

    @Synchronized fun size() = mem.size
}
