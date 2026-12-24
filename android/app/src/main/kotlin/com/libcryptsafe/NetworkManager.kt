package com.libcryptsafe

import com.libcryptsafe.util.SafeLogger

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

// L2 Кирпич 2a: сетевой орган, вынесенный из MainActivity.
// САМОДОСТАТОЧЕН: получает всё в конструкторе, НЕ лезет в Activity.
// Крипто-цепочки (CryptoManager/SessionManager/PrekeyManager) — ДОСЛОВНО как были.
// currentPeerId НЕ владеет — сообщает через handler, Activity сама решает.
// Свой CoroutineScope (не lifecycleScope Activity) — чтобы пережить в сервисе (2c).
class NetworkManager(
    private val serverUrl: String,
    private val client: OkHttpClient,
    private val myStableId: String,
    private val myPubKey: ByteArray?,
    private val appContext: Context,
    private val handler: MessengerEventHandler
) {
    private var webSocket: WebSocket? = null
    var isConnected = false; private set
    // №55: сокет, на котором релей подтвердил вход (auth_ok). До входа релей отбрасывает msg и prekeys_request,
    // поэтому всё исходящее ждёт в очередях. Ссылка на сокет, а не флаг: вход на старом не действует на новом.
    @Volatile private var authedWs: WebSocket? = null
    var handshakeDone = false; private set
    var reconnectAttempts = 0; private set
    private var intentionallyClosed = false

    private val reconnectHandler = Handler(Looper.getMainLooper())
    // №43: любой необработанный сбой в корутинах сети -> лог, а не смерть процесса.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO +
        kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            SafeLogger.e("NET") { "корутина: ${t.javaClass.simpleName}" } })
    // Входящие: одна полоса, FIFO. Порядок кадров соперника = порядок в сокете
    // (иначе reveal обгонял commit и партия вешалась — лог 6 ноября).
    @OptIn(ExperimentalCoroutinesApi::class)
    private val inbound = Dispatchers.IO.limitedParallelism(1)
    // Входящие строго в порядке релея (limitedParallelism сам по себе порядок не держит — см. OrderedInbound).
    private val ordered = com.libcryptsafe.util.OrderedInbound(scope, inbound) { t ->
        SafeLogger.w("INBOUND") { "кадр не обработан: ${t.javaClass.simpleName}" }
    }

    fun connect() {
        intentionallyClosed = false
        authedWs = null
        webSocket?.cancel()
        webSocket = null
        val request = Request.Builder().url(serverUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                SafeLogger.i("NET_DIAG") { "onOpen: СОКЕТ ЖИВ (было попыток=$reconnectAttempts)" }
                isConnected = true
                reconnectAttempts = 0
                registerNetCallback()   // после 1-го onOpen: стартовый onAvailable игнорируется
                handler.onStatusChanged(true, reconnectAttempts)
                handler.onSystemMessage(SysMsg.CONNECTED)
                // №38: свой legacy-ключ 'pubkey' больше НЕ шлём (relay его не рассылает; X3DH - через prekeys).
                // №55: накопленное уходит не здесь, а после auth_ok
                // X3DH: публикуем связку prekeys (публичные части)
                scope.launch {
                    try {
                        val uploadJson = PrekeyManager.buildUploadJson(appContext, myStableId)
                        ws.send(uploadJson)
                        SafeLogger.d("PREKEY_MGR") { "связка prekeys опубликована на relay" }
                    } catch (e: Exception) {
                        SafeLogger.e("PREKEY_MGR") { "публикация: ${e.message}" }
                    }
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    if (json.getString("type") == "pubkey") {
                        // №38: legacy-кадр игнорируем ЦЕЛИКОМ. Раньше он молча менял адресата
                        // (onPeerIdResolved -> currentPeerId). Relay недоверенный: такой кадр
                        // может прислать и взломанный relay - реагировать нельзя.
                        return
                    }
                    // X3DH: ответ со связкой -> собрать первое сообщение
                    if (json.getString("type") == "prekeys_response") {
                        val targetId = json.optString("targetId", "")
                        if (targetId.isEmpty()) return
                        val batch = pendingX3dh.begin(targetId)
                        if (batch.isEmpty()) return   // нечего слать или сессия уже строится (повторный ответ)
                        if (json.isNull("ik_sign") || json.isNull("ik_dh") || json.isNull("spk")) {
                            pendingX3dh.abort(targetId)
                            handler.onSystemMessage("у $targetId нет ключей на relay")
                            return
                        }
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {   // очередь на диске: Room не для главного потока
                            try {
                                var rest = batch
                                // сессия уже есть (гонка с параллельным запросом) -> второй X3DH НЕ строим, всё обычным путём
                                if (com.libcryptsafe.db.AppDatabase.getInstance(appContext).sessionDao().getSession(targetId) == null) {
                                val first = batch.first(); rest = batch.drop(1)
                                // №63г: сессия и конверт — одной транзакцией; умер процесс -> конверт поднимет restore().
                                val cid = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                                var out = ""
                                val initJson = SessionManager.buildInitialMessage(
                                    appContext, targetId, json, chatInner(first).toByteArray(Charsets.UTF_8)) { session, packet ->
                                    val payloadB64 = Base64.encodeToString(
                                        packet.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                                    out = JSONObject().put("type", "msg").put("to", targetId)
                                        .put("payload", payloadB64).put("cid", cid).toString()
                                    X3dhOutCommit.commit(com.libcryptsafe.db.AppDatabase.getInstance(appContext), session) {
                                        com.libcryptsafe.db.OutboxPendingEntity(cid, out, targetId, first.tag, System.currentTimeMillis(), 0)
                                    }
                                }
                                if (initJson == null) {
                                    pendingX3dh.abort(targetId)
                                    handler.onSystemMessage("не удалось собрать (подпись?)")
                                    return@launch
                                }
                                sendJson(out, first.tag, persist = true)   // тот же cid: строка на диске уже есть, вставка её не меняет
                                SafeLogger.d("X3DH_SEND") { "первое сообщение отправлено -> $targetId" }
                                handler.onSystemMessage("✓ отправлено (X3DH) $targetId")
                                }
                                // остальные — в установленной сессии; плюс то, что добавилось, пока она строилась
                                while (true) {
                                    for (item in rest) sendInSession(targetId, item)
                                    rest = pendingX3dh.more(targetId)
                                    if (rest.isEmpty()) break
                                }
                            } catch (e: Exception) {
                                pendingX3dh.abort(targetId)
                                SafeLogger.e("X3DH_SEND") { "ошибка: ${e.message}" }
                            }
                        }
                        return
                    }
                    // Каналы: ответ relay со списком постов -> проброс в MainActivity (там проверка подписи)
                    if (json.getString("type") == "channel_posts") {
                        val channelId = json.getString("channelId")
                        val postsArr = json.getJSONArray("posts")
                        val list = mutableListOf<IncomingPost>()
                        for (i in 0 until postsArr.length()) {
                            try {
                                val p = postsArr.getJSONObject(i)
                                val payload = JSONObject(p.getString("payload"))
                                list.add(IncomingPost(
                                    p.getLong("seq"),
                                    payload.getLong("ts"),
                                    payload.getString("content"),
                                    Base64.decode(payload.getString("sig"), Base64.NO_WRAP)
                                ))
                            } catch (e: Exception) { /* битый пост в массиве -> пропустить */ }
                        }
                        handler.onChannelPosts(channelId, list)
                        return
                    }
                                        // адресное сообщение — распаковка конверта {from,to,payload}
                    // ВХОД ПО ПОДПИСИ: relay прислал одноразовый вызов -> подписываем IK_SIGN.
                    // ID = stableId(IK_SIGN), поэтому занять чужой ID без приватного ключа нельзя.
                    if (json.getString("type") == "auth_challenge") {
                        val nonce = json.optString("nonce")
                        scope.launch {
                            try {
                                val sig = com.libcryptsafe.db.KeyStoreManager.signData(
                                    "LCS-AUTH-v1|$nonce|$myStableId".toByteArray(Charsets.UTF_8))
                                val ik = com.libcryptsafe.db.KeyStoreManager.getIdentityPublicKeyEncoded(appContext)
                                ws.send(JSONObject().apply {
                                    put("type", "auth"); put("senderId", myStableId)
                                    put("ik_sign", Base64.encodeToString(ik, Base64.NO_WRAP))
                                    put("sig", Base64.encodeToString(sig, Base64.NO_WRAP))
                                }.toString())
                            } catch (e: Exception) { SafeLogger.e("AUTH") { "подпись вызова: ${e.message}" } }
                        }
                        return
                    }
                    if (json.getString("type") == "auth_ok") {
                        SafeLogger.i("AUTH") { "auth_ok" }
                        authedWs = ws     // СНАЧАЛА отметка, потом снимок очередей: добавленное между ними не потеряется
                        flushOutbox(ws)   // накопленное офлайн
                        resendUnacked(ws) // неподтверждённые relay'ем (мёртвый сокет до обнаружения)
                        recoverUnsent()   // №63г: зависшие PENDING, которых нет в очереди
                        return
                    }
                    if (json.getString("type") == "auth_fail") { SafeLogger.i("AUTH") { "auth_fail" }; return }
                    if (json.getString("type") == "relay_rcvd") {
                        // медиа: один tag на все кадры передачи -> галочка только когда релей принял ПОСЛЕДНИЙ
                        val (u, more) = uplink.ack(json.optString("cid"))
                        val uTag = u?.tag; val uPeer = u?.peer
                        if (uTag != null && uPeer != null && !more) handler.onRelayAccepted(uPeer, uTag)
                        return
                    }
                    if (json.getString("type") == "msg") {
                        // №63в: relay_ack — ПОСЛЕ обработки (текст уже в БД). Сбой записи -> без ack, релей пришлёт снова.
                        // Битое и ненужное подтверждаем: иначе релей слал бы его 7 дней.
                        val qid = json.optLong("qid", -1L)
                        fun relayAck() {
                            if (qid <= 0) return
                            synchronized(seenQids) { seenQids.add(qid) }
                            ws.send(JSONObject().put("type", "relay_ack").put("qid", qid).toString())
                        }
                        fun alreadyDone() = qid > 0 && synchronized(seenQids) { qid in seenQids }
                        if (alreadyDone()) { relayAck(); return }
                        val payloadB64 = json.optString("payload", "")
                        if (payloadB64.isEmpty()) { relayAck(); return }
                        val cipherBytes = try { Base64.decode(payloadB64, Base64.NO_WRAP) }
                            catch (_: IllegalArgumentException) { relayAck(); return }
                        if (cipherBytes.size > 64 * 1024) { relayAck(); return }   // DoS-лимит
                        try {
                            val inner = JSONObject(String(cipherBytes, Charsets.UTF_8))
                            if (inner.optString("type") == "INITIAL_HANDSHAKE") {
                                ordered.submit {
                                    if (alreadyDone()) { relayAck(); return@submit }   // повтор пришёл, пока первый ждал очереди
                                    var textPlan: TextPlan? = null   // №63в (7б): текст пишется в транзакции с ключами
                                    val result = try { SessionManager.handleInitialMessage(appContext, inner) { p, c ->
                                            handler.planText(p, c).also { textPlan = it }?.store } }
                                        catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
                                        catch (e: android.database.SQLException) { throw e }   // сбой БД — не «битое»: без ack
                                        catch (t: Throwable) { SafeLogger.w("X3DH_RECV") { "битый INITIAL_HANDSHAKE: ${t.javaClass.simpleName}" }; null }
                                    if (result?.content != null) {
                                        val done = textPlan
                                        if (done != null) done.after()
                                        else handler.onInitialHandshakeReceived(
                                            result.peerId, String(result.content, Charsets.UTF_8))
                                    } else {
                                        handler.onSystemMessage(SysMsg.DECRYPT_ERROR)
                                    }
                                    relayAck()
                                }
                                return
                            }
                            if (inner.optString("type") == "CHAT_ENCRYPTED") {
                                val cipherStr = inner.optString("cipher", "")
                                ordered.submit {
                                    if (alreadyDone()) { relayAck(); return@submit }
                                    val result = try { SessionManager.decryptAnySession(appContext, cipherStr) }
                                        catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
                                        catch (e: android.database.SQLException) { throw e }
                                        catch (t: Throwable) { SafeLogger.w("CHAT_RECV") { "битый CHAT_ENCRYPTED: ${t.javaClass.simpleName}" }; null }
                                    if (result?.content != null) {
                                        handler.onChatReceived(
                                            result.peerId, String(result.content, Charsets.UTF_8))
                                    } else {
                                        handler.onSystemMessage(SysMsg.DECRYPT_ERROR)
                                    }
                                    relayAck()   // исключение выше сюда не дойдёт
                                }
                                return
                            }
                        } catch (_: Exception) { /* не наш JSON */ }
                        relayAck()   // неизвестный кадр: повтор не поможет
                    }
                } catch (t: Throwable) { /* №43: битый кадр -> игнор, не падение */ }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (authedWs === ws) authedWs = null
                isConnected = false
                handshakeDone = false
                SafeLogger.w("NET_DIAG") { "onFailure: ${t.javaClass.simpleName}: ${t.message} attempt=$reconnectAttempts" }
                handler.onStatusChanged(false, reconnectAttempts)
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (authedWs === ws) authedWs = null
                isConnected = false
                handshakeDone = false
                SafeLogger.w("NET_DIAG") { "onClosed: code=$code reason='$reason' intentional=$intentionallyClosed" }
                if (!intentionallyClosed) {
                    handler.onStatusChanged(false, reconnectAttempts)
                    scheduleReconnect()
                }
            }
        })
    }

    // Универсальная отправка готового JSON
    // MINI-OUTBOX: отправитель офлайн (или сокет мёртв, send()=false) -> уже
    // ЗАШИФРОВАННЫЙ конверт ждёт в памяти, уходит при onOpen по порядку (FIFO).
    // Раньше webSocket?.send молча терял сообщение. Лимит — защита памяти от медиа-залпа.
    // RELAY-ACK: qid уже полученных сообщений — отбрасываем повторы после переподключения.
    private val seenQids: MutableSet<Long> = java.util.Collections.newSetFromMap(
        object : LinkedHashMap<Long, Boolean>(256, 0.75f, false) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, Boolean>?) = size > 5000
        })
    // UPLINK-ACK: 'msg' хранится до relay_rcvd. Мёртвый, но ещё не обнаруженный сокет
    // (до ~40с) принимает send()=true и теряет данные — такие переотправляются в onOpen.
    // tag (nonce сообщения) и адресат — только для статуса в UI; в сеть уходит out как был.
    // №63а: очередь до relay_rcvd. Текст (persist=true) переживает перезапуск: Room, открывается ЛЕНИВО
    // (конструктор может быть на главном потоке; первое обращение к БД — всегда с фона).
    private val uplink = UplinkQueue(RoomUplinkStore { com.libcryptsafe.db.AppDatabase.getInstance(appContext).outboxDao() })
    @Volatile private var uplinkRestored = false
    private val outbox = java.util.ArrayDeque<String>()
    private val OUTBOX_MAX = 500
    fun sendJson(json: String, tag: String? = null, persist: Boolean = false) {   // persist: только текст (решение 07.09)
        try {
            val o = JSONObject(json)
            if (o.optString("type") == "msg") {
                val cid = o.optString("cid").ifEmpty { java.util.UUID.randomUUID().toString().replace("-", "").take(16) }
                o.put("cid", cid); val out = o.toString()
                val dropped = uplink.add(cid, out, o.optString("to").ifEmpty { null }, tag, persist)
                if (dropped.isNotEmpty()) SafeLogger.i("UPLINK") { "overflow: вытеснено ${dropped.size} (FAILED — шаг 5)" }
                authedWs?.send(out)   // не вошли или не подтвердят — повторим после auth_ok
                return
            }
        } catch (e: Exception) { SafeLogger.i("UPLINK") { "sendJson: ${e.javaClass.simpleName}" } }   // не молча
        if (authedWs?.send(json) == true) return
        val size = synchronized(outbox) {
            if (outbox.size >= OUTBOX_MAX) outbox.pollFirst()
            outbox.addLast(json); outbox.size
        }
        SafeLogger.i("OUTBOX") { "queued, size=$size" }
        authedWs?.let { flushOutbox(it) }   // вошли, пока клали в очередь
    }
    // №63г: источник правды — messages. Сообщение видно в чате с часами, но в очереди его нет -> ставим снова.
    // nonce прежний: если оно всё-таки дошло раньше, получатель отсеет повтор (seenNonce).
    private fun recoverUnsent() {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val db = com.libcryptsafe.db.AppDatabase.getInstance(appContext)
                val list = db.messageDao().unsentOwn(System.currentTimeMillis() - 72L * 3600_000)   // тот же срок, что у UplinkQueue
                if (list.isNotEmpty()) SafeLogger.i("RECOVER") { "unsent ${list.size}" }
                for (m in list) {
                    if (db.sessionDao().getSession(m.peerId) != null)
                        sendInSession(m.peerId, com.libcryptsafe.util.PendingX3dh.Item(m.text, m.nonce))
                    else if (stashPending(m.peerId, m.text, m.nonce))
                        sendJson(JSONObject().put("type", "prekeys_request").put("targetId", m.peerId).toString())
                }
            } catch (e: Exception) { SafeLogger.w("RECOVER") { "не удалось: ${e.javaClass.simpleName}" } }   // повтор при следующем onOpen
        }
    }
    private fun resendUnacked(ws: WebSocket) {
        // onOpen = фоновый поток OkHttp: здесь Room разрешён. restore — один раз; упал -> повтор при следующем onOpen.
        if (!uplinkRestored) try { uplink.restore(); uplinkRestored = true }
            catch (e: Exception) { SafeLogger.i("UPLINK") { "restore failed: ${e.javaClass.simpleName}" } }
        val expired = uplink.expire()
        if (expired.isNotEmpty()) SafeLogger.i("UPLINK") { "TTL: снято ${expired.size} (FAILED — шаг 5)" }
        val list = uplink.pendingOuts()
        list.forEach { ws.send(it) }
        if (list.isNotEmpty()) SafeLogger.i("UPLINK") { "resent ${list.size} unacked" }
    }
    private fun flushOutbox(ws: WebSocket) {
        var n = 0
        while (true) {
            val j = synchronized(outbox) { outbox.pollFirst() } ?: break
            if (!ws.send(j)) { synchronized(outbox) { outbox.addFirst(j) }; break }
            n++
        }
        if (n > 0) SafeLogger.i("OUTBOX") { "flushed $n" }
    }

    // Размер неотправленного буфера сокета (байты). Растёт, если шлём быстрее сети.
    fun wsQueueSize(): Long = webSocket?.queueSize() ?: 0L

    // X3DH: положить текст в буфер и запросить prekeys (ответ придёт в onMessage)
    // X3DH: очередь на адресата до прихода prekeys (раньше Map — второе сообщение затирало первое).
    private val pendingX3dh = com.libcryptsafe.util.PendingX3dh()
    /** true — нужно отправить prekeys_request (запроса ещё нет или ответа нет 30 с). */
    fun stashPending(targetId: String, plaintext: String, tag: String? = null): Boolean =
        pendingX3dh.stash(targetId, plaintext, tag)

    // Формат сообщения чата (как MainActivity.sendToPeer): v/n/t/ts. Тот же — и внутри X3DH-рукопожатия,
    // чтобы первое сообщение получило ACK, защиту от повтора и политику незнакомцев, как обычное.
    private fun chatInner(item: com.libcryptsafe.util.PendingX3dh.Item): String = JSONObject().apply {
        put("v", 1); if (item.tag != null) put("n", item.tag); put("t", item.text); put("ts", System.currentTimeMillis())
    }.toString()

    // Сообщение из X3DH-очереди в уже установленной сессии: формат как MainActivity.sendToPeer (v/n/t/ts).
    private suspend fun sendInSession(targetId: String, item: com.libcryptsafe.util.PendingX3dh.Item) {
        val inner = chatInner(item)
        val pkt = SessionManager.encryptMessage(appContext, targetId, inner)
        if (pkt == null) { SafeLogger.e("X3DH_SEND") { "очередь: шифрование не удалось" }; return }
        val payloadB64 = Base64.encodeToString(pkt.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        sendJson(JSONObject().apply { put("type", "msg"); put("to", targetId); put("payload", payloadB64) }.toString(), item.tag, persist = true)
        SafeLogger.d("X3DH_SEND") { "из очереди в сессии -> $targetId" }
    }

    // БЫСТРЫЙ РЕКОННЕКТ: система сообщила "сеть появилась" -> не ждём backoff (до 16с).
    private var netCallbackRegistered = false
    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            reconnectHandler.post {
                if (!isConnected && !intentionallyClosed) {
                    SafeLogger.i("NET_DIAG") { "network available -> быстрый реконнект" }
                    reconnectHandler.removeCallbacksAndMessages(null)
                    reconnectAttempts = 0
                    connect()
                }
            }
        }
    }
    private fun registerNetCallback() {
        if (netCallbackRegistered) return
        try {
            appContext.getSystemService(android.net.ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(netCallback)
            netCallbackRegistered = true
        } catch (e: Exception) { SafeLogger.e("NET_DIAG") { "netCallback: ${e.message}" } }
    }

    fun disconnect() {
        if (netCallbackRegistered) {
            try { appContext.getSystemService(android.net.ConnectivityManager::class.java)
                .unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
            netCallbackRegistered = false
        }
        intentionallyClosed = true
        authedWs = null
        reconnectHandler.removeCallbacksAndMessages(null)
        webSocket?.cancel()
        webSocket = null
        isConnected = false
    }

    fun isSocketNull(): Boolean = webSocket == null

    private fun scheduleReconnect() {
        if (intentionallyClosed) return
        if (isConnected) return
        reconnectHandler.removeCallbacksAndMessages(null)
        val delaySec = minOf(1 shl reconnectAttempts, 16)
        SafeLogger.i("NET_DIAG") { "scheduleReconnect: жду ${delaySec}s (attempt=$reconnectAttempts)" }
        reconnectAttempts++
        reconnectHandler.postDelayed({
            if (!isConnected && !intentionallyClosed) connect()
        }, delaySec * 1000L)
    }
}
