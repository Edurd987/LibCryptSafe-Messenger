package com.libcryptsafe

import kotlinx.coroutines.launch
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

// L2 Кирпич 1: минимальный foreground service — СКЕЛЕТ.
// Пока только живёт (startForeground + уведомление). Сокет перенесём Кирпичом 2.
// Цель: доказать, что процесс переживает сворачивание/закрытие приложения.
class MessengerService : Service() {

    // L2 Кирпич 2c: сервис владеет движком; Activity регистрируется как ЖИВОЙ слушатель.
    private var activityHandler: MessengerEventHandler? = null
    private val binder = LocalBinder()

    inner class LocalBinder : android.os.Binder() {
        fun getService(): MessengerService = this@MessengerService
    }

    // Activity зовёт при старте: "я жива, шли события и мне тоже"
    fun registerActivity(handler: MessengerEventHandler) {
        handler.onStatusChanged(lastConnected, lastReconnects)
        // назначение и снимок очереди атомарно с dispatch*. Сброс идёт на главном потоке синхронно,
        // новые кадры из сети встают в очередь главного потока ПОСЛЕ него — порядок сохраняется.
        val queued = synchronized(pending) { activityHandler = handler; pending.toList().also { pending.clear() } }
        queued.forEach { it(handler) }   // отдать то, что пришло без Activity
    }

    // B: сервис владеет сетью — ОДИН сокет на процесс. Activity — подписчик.
    var networkManager: NetworkManager? = null
        private set
    private val pending = mutableListOf<(MessengerEventHandler) -> Unit>()
    @Volatile private var lastConnected = false
    @Volatile private var lastReconnects = 0

    // №45b: входящее сообщение. Без Activity — уведомление по StrangerPolicy (незнакомцы — с интервалом).
    private fun dispatchIncoming(contact: Boolean, userMessage: Boolean, ev: (MessengerEventHandler) -> Unit) {
        // проверка и постановка в pending — под тем же замком, что и registerActivity: кадр не застрянет
        val h = synchronized(pending) { activityHandler ?: run { pending.add(ev); null } }
        if (h != null) { ev(h); return }
        val now = System.currentTimeMillis()
        if (StrangerPolicy.notify(contact, userMessage, StrangerPolicy.lastStrangerNotifyAt, now)) {
            if (!contact) StrangerPolicy.lastStrangerNotifyAt = now
            com.libcryptsafe.util.IncomingNotifier.post(applicationContext)
        }
    }

    // №45b: свой контакт? Кэш ContactSet; с IO-потока входящих синхронное чтение БД допустимо.
    private fun isContact(peerId: String): Boolean = ContactSet.isContact(peerId) {
        com.libcryptsafe.db.AppDatabase.getInstance(applicationContext).contactDao().allIdsBlocking()
    }

    private fun dispatch(notify: Boolean = false, ev: (MessengerEventHandler) -> Unit) {
        // проверка и постановка в pending — под тем же замком, что и registerActivity: кадр не застрянет
        val h = synchronized(pending) { activityHandler ?: run { pending.add(ev); null } }
        if (h != null) { ev(h); return }
        // Activity уничтожена -> сообщить пользователю (без отправителя и текста).
        if (notify) com.libcryptsafe.util.IncomingNotifier.post(applicationContext)
    }

    // №63в: текст чата пишет СЕРВИС — на диск до relay_ack и ✓✓, экран не нужен. true = кадр обработан здесь.
    // Зовётся с IO-потока входящих: runBlocking держит порядок. Исключение -> relay_ack не уйдёт, релей повторит.
    private fun storeText(peerId: String, contact: Boolean, raw: String): Boolean {
        val p = textPlan(peerId, contact, raw) ?: return false
        kotlinx.coroutines.runBlocking { p.store() }
        p.after()
        return true
    }

    private fun textPlan(peerId: String, contact: Boolean, raw: String): TextPlan? {
        if (!com.libcryptsafe.util.InitialContent.isChatV1(raw)) return null
        val j = org.json.JSONObject(raw)
        if (j.optString("type").isNotEmpty() || j.optString("a").isNotEmpty()) return null   // игры, медиа, квитанции
        val ts = j.optLong("ts", 0L)
        if (ts > 0 && System.currentTimeMillis() - ts > com.libcryptsafe.util.ReplayWindow.MAX_AGE_MS) {
            com.libcryptsafe.util.SafeLogger.i("REPLAY") { "stale chat ts — отклонено" }
            return TextPlan({}, {})
        }
        val n = j.optString("n"); val text = j.optString("t")
        val db = com.libcryptsafe.db.AppDatabase.getInstance(applicationContext)
        var r = InboundStore.Result(-1L, false)
        return TextPlan(store = { r = InboundStore(db) { contact }.storeChat(peerId, n, text) }, after = {
            com.libcryptsafe.util.SafeLogger.i("INBOX") { "service stored=${r.msgId > 0} ack=${r.ack}" }
            if (r.msgId > 0) dispatchIncoming(contact, true) { it.onTextStored(peerId, r.msgId, text, contact) }
            if (r.ack) {
                val body = org.json.JSONObject().put("v", 1).put("a", n).toString()
                val pkt = kotlinx.coroutines.runBlocking { SessionManager.encryptMessage(applicationContext, peerId, body) }
                if (pkt != null) networkManager?.sendJson(org.json.JSONObject()
                    .put("type", "msg").put("to", peerId)
                    .put("payload", android.util.Base64.encodeToString(pkt.toString().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
                    .toString())
            }
        })
    }

    private val proxy = object : MessengerEventHandler {
        override fun onStatusChanged(connected: Boolean, reconnects: Int) {
            lastConnected = connected; lastReconnects = reconnects
            activityHandler?.onStatusChanged(connected, reconnects)
        }
        override fun onHandshakeDone(fingerprint: String) = dispatch { it.onHandshakeDone(fingerprint) }
        override fun onSystemMessage(text: String) = dispatch { it.onSystemMessage(text) }
        override fun onPeerIdResolved(peerId: String) = dispatch { it.onPeerIdResolved(peerId) }
        override fun onChatReceived(peerId: String, rawDecrypted: String) {
            if (blocked(peerId)) return
            val contact = isContact(peerId)
            if (StrangerPolicy.dropInService(contact, rawDecrypted)) {
                com.libcryptsafe.util.SafeLogger.i("STRANGER") { "медиа/неизвестный кадр от незнакомца …${peerId.takeLast(4)} выброшен" }
                return
            }
            // №23: повтор записанной медиа-передачи (тот же transferId) — выбросить. Постоянно, переживает перезапуск.
            if (!com.libcryptsafe.media.MediaReplayGuard.admit(rawDecrypted) { key ->
                    com.libcryptsafe.db.AppDatabase.getInstance(applicationContext).seenNonceDao()
                        .insertBlocking(com.libcryptsafe.db.SeenNonceEntity(peerId = peerId, nonce = key)) != -1L }) {
                com.libcryptsafe.util.SafeLogger.w("REPLAY") { "повтор медиа от …${peerId.takeLast(4)} — выброшен" }
                return
            }
            if (storeText(peerId, contact, rawDecrypted)) return
            dispatchIncoming(contact, com.libcryptsafe.util.IncomingNotifier.isUserMessage(rawDecrypted)) { it.onChatReceived(peerId, rawDecrypted) }
        }
        // №63в (7б): те же фильтры, что ниже; заблокированный и лишнее — «обработано», писать нечего.
        override fun planText(peerId: String, content: String): TextPlan? {
            if (blocked(peerId)) return TextPlan({}, {})
            val contact = isContact(peerId)
            if (StrangerPolicy.dropInService(contact, content)) return TextPlan({}, {})
            return textPlan(peerId, contact, content)
        }
        override fun onInitialHandshakeReceived(peerId: String, content: String) {
            if (blocked(peerId)) return
            val contact = isContact(peerId)
            if (StrangerPolicy.dropInService(contact, content)) return
            dispatchIncoming(contact, com.libcryptsafe.util.IncomingNotifier.isUserMessage(content)) { it.onInitialHandshakeReceived(peerId, content) }
        }
        override fun onChannelPosts(channelId: String, posts: List<IncomingPost>) = dispatch { it.onChannelPosts(channelId, posts) }
        // №63а: статус в БД пишет СЕРВИС. pending живёт в памяти: без Activity смерть процесса теряла галочку навсегда.
        override fun onRelayAccepted(peerId: String, tag: String) {
            com.libcryptsafe.util.DbSerial.submit {
                val rows = com.libcryptsafe.db.AppDatabase.getInstance(applicationContext).messageDao().markRelayAcceptedByNonce(peerId, tag)
                com.libcryptsafe.util.SafeLogger.i("RELAY_OK") { "service rows=$rows" }
            }
            dispatch { it.onRelayAccepted(peerId, tag) }   // Activity: пузырь на экране
        }
    }

    // Чёрный список: единая точка для ВСЕГО входящего (с Activity и без, уведомление тоже).
    // Зовётся с IO-потока входящих (NetworkManager, inbound) — синхронное чтение БД тут допустимо.
    private fun blocked(peerId: String): Boolean {
        val b = BlockList.isBlocked(peerId) {
            com.libcryptsafe.db.AppDatabase.getInstance(applicationContext).blockedDao().allIdsBlocking()
        }
        if (b) com.libcryptsafe.util.SafeLogger.i("BLOCK") { "входящее от заблокированного …${peerId.takeLast(4)} выброшено" }
        return b
    }

    fun ensureNetwork(serverUrl: String, stableId: String, pubKey: ByteArray?): NetworkManager {
        networkManager?.let { return it }
        val nm = NetworkManager(serverUrl, com.libcryptsafe.util.PinnedHttp.client, stableId, pubKey, applicationContext, proxy)
        networkManager = nm
        nm.connect()
        return nm
    }
    // Activity зовёт при уходе: "забудь про меня" (защита от утечки)
    fun unregisterActivity() { activityHandler = null }

    // L2 Кирпич 2c-1: сервис САМ поднимает крипто и клиент — не зависит от Activity.
    private val serviceClient: OkHttpClient by lazy { com.libcryptsafe.util.PinnedHttp.client }
    private var myStableId: String = ""
    private var myPubKey: ByteArray? = null

    private fun prepareCrypto() {
        myStableId = com.libcryptsafe.db.KeyStoreManager.getOrCreateStableId(applicationContext)
        myPubKey = com.libcryptsafe.util.NetIdentity.pubKey
    }

    // Исчезающие сообщения: очистка каждые 10 мин, пока жив процесс (и при закрытой Activity).
    private var purgeStarted = false
    private fun startPurgeLoop() {
        if (purgeStarted) return
        purgeStarted = true
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            while (true) {
                try { com.libcryptsafe.util.DisappearingPurge.run(applicationContext) }
                catch (e: Exception) { com.libcryptsafe.util.SafeLogger.e("PURGE") { "${e.message}" } }
                try { com.libcryptsafe.db.AppDatabase.getInstance(applicationContext).seenNonceDao()
                        .purgeChatOlderThan(System.currentTimeMillis() - com.libcryptsafe.util.ReplayWindow.RETENTION_MS) }
                catch (e: Exception) { com.libcryptsafe.util.SafeLogger.e("PURGE") { "nonce: ${e.message}" } }
                kotlinx.coroutines.delay(10 * 60 * 1000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(SERVICE_NOTIF_ID, buildServiceNotification())
        startPurgeLoop()
        // START_STICKY: система попытается пересоздать сервис, если убьёт.
        return START_STICKY
    }

    private fun buildServiceNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                SERVICE_CHANNEL_ID,
                getString(R.string.svc_channel_name),
                NotificationManager.IMPORTANCE_LOW  // тихий, без звука/heads-up
            ).apply {
                description = getString(R.string.svc_channel_desc)
                setShowBadge(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(getString(R.string.svc_notif_title))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val SERVICE_CHANNEL_ID = "service_channel"
        const val SERVICE_NOTIF_ID = 2001
    }
}
