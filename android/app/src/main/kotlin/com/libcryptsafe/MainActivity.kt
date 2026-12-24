package com.libcryptsafe

import com.libcryptsafe.util.SafeLogger

import androidx.appcompat.app.AppCompatActivity
import android.content.Context
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import android.os.Handler
import android.os.Looper
import com.libcryptsafe.PlayerType
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.MessageEntity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.biometric.BiometricPrompt
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.core.content.ContextCompat
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.content.Intent
import android.app.PendingIntent
import android.os.Build
import androidx.core.app.ActivityCompat

class MainActivity : AppCompatActivity(), MessengerEventHandler, GameCallback {

    private lateinit var containerMessages: LinearLayout
    private lateinit var scrollMessages: ScrollView
    private lateinit var etMessage: EditText
    private lateinit var tvStatus: TextView

    private var webSocket: WebSocket? = null
    private var networkManager: NetworkManager? = null
    private var handshakeDone = false
    // С кем сейчас диалог. Пока однодиалоговый режим -> "UNKNOWN".
    // Кирпич 3 заменит на реальный ID из pubkey собеседника при handshake.
    private var currentPeerId = "UNKNOWN"
    private val gameManager = GameManager(this).also { GameManager.INSTANCE = it }

    // Persist: запомнить последний диалог (для восстановления при перезапуске)
    // №35: под ключом Keystore (KeyStoreManager), не открытым текстом. Пишем только при смене.
    private var lastSavedPeer: String? = null
    private fun saveLastPeerId(peerId: String) {
        if (peerId != "UNKNOWN" && peerId.isNotEmpty() && peerId != lastSavedPeer) {
            try {
                com.libcryptsafe.db.KeyStoreManager.saveLastPeer(this, peerId)
                lastSavedPeer = peerId
            } catch (_: Exception) { /* Keystore недоступен — не роняем чат */ }
        }
    }
    private var isConnected = false
    private var pollingJob: kotlinx.coroutines.Job? = null
    // L1 Кирпич 4: приложение на переднем плане? Если да -> тихий тычок вместо баннера.
    private var isAppForeground = false
    private var reconnectAttempts = 0
    private var intentionallyClosed = false
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private lateinit var db: AppDatabase
    private var myPubKey: ByteArray? = null
    private var myStableId: String = ""      // мой постоянный ID (для обмена при handshake)
    // X3DH: ожидающие отправки первые сообщения (peerId -> plaintext)
    private val pendingMessages = mutableMapOf<String, String>()
    // Статусы доставки: nonce -> локальный id в БД (для updateStatus по ACK)
    private val nonceToIdMap = mutableMapOf<String, Long>()
    // Статусы доставки: nonce -> пузырь на экране (быстро перекрасить галочку)
    private val nonceToViewMap = mutableMapOf<String, TextView>()
    // Входящие тексты строго по порядку: корутина на сообщение с suspend-БД переставляла их (A показал 1,3,2).
    private val inChat by lazy {
        com.libcryptsafe.util.OrderedInbound(lifecycleScope, Dispatchers.IO) { t ->
            SafeLogger.w("INBOUND") { "чат: ${t.javaClass.simpleName}" }
        }
    }

    // Сертификат-пиннинг: привязка к публичному ключу relay (SPKI SHA-256).
    // Защита от MITM даже при компрометации CA (гос-во выдаёт свой корневой
    // сертификат). Подставной сертификат -> отпечаток не совпадёт -> отказ.
    private val client = com.libcryptsafe.util.PinnedHttp.client

    private val SERVER_URL = "wss://cryptsafe-relay.duckdns.org/api/v1/sync"

    // L1 уведомления: канал существует с первого запуска. Канон id = messages_channel.
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "messages_channel",
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notif_channel_desc)
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    // L2 Кирпич 2b Шаг 1: реализация MessengerEventHandler.
    // Пока только "крючок" — NetworkManager ещё НЕ подключён, старый сокет работает.
    // Все UI-вызовы обёрнуты в runOnUiThread (callback приходит из IO-корутины менеджера).
    override fun onStatusChanged(connected: Boolean, reconnects: Int) {
        isConnected = connected          // зеркало для панели Сеть
        reconnectAttempts = reconnects
        runOnUiThread {
            tvStatus.text = if (connected) getString(R.string.status_connected)
                            else getString(R.string.reconnecting)
            GameActivity.CURRENT?.onConnectionChanged(connected)
            // панель «Сеть» — из того же источника, что и шапка (раньше рисовалась один раз и врала «Отключено»)
            if (findViewById<TextView?>(R.id.net_status) != null) updateNetworkPanel()
        }
    }
    override fun onHandshakeDone(fingerprint: String) {
        handshakeDone = true             // зеркало для панели Сеть
        runOnUiThread {
            tvStatus.text = "\uD83D\uDFE2 E2EE \u0430\u043a\u0442\u0438\u0432\u043d\u043e | ${fingerprint.take(8)}..."
            // Состояние E2EE — только в строке статуса, без баблов в ленте.
        }
    }
    // Релей принял (relay_rcvd): PENDING -> SENT. БД: только из PENDING (SQL). Пузырь: только из часов
    // (StatusMark.isPending) — медиа в БД не пишется (rows=0 норма), две/одна галочка не откатываются.
    override fun onRelayAccepted(peerId: String, tag: String) {
        com.libcryptsafe.util.DbSerial.submit {
            val rows = db.messageDao().markRelayAcceptedByNonce(peerId, tag)
            SafeLogger.d("RELAY_OK") { "nonce=${tag.take(8)} rows=$rows" }
            withContext(Dispatchers.Main) {
                storedSeq++   // история могла читаться прямо сейчас — перечитает уже с ✓
                nonceToViewMap[tag]?.let {
                    if (com.libcryptsafe.util.StatusMark.isPending(it.text.toString()))
                        it.text = bubbleText(it.text.toString(), true, "SENT")
                }
            }
        }
    }

    override fun onSystemMessage(text: String) {
        val resolved = when (text) {
            SysMsg.CONNECTED -> getString(R.string.status_connected)
            SysMsg.DECRYPT_ERROR -> getString(R.string.decrypt_error)
            else -> text
        }
        // 'Подключено' — только в шапке: при пульсе/быстром реконнекте баблы засоряли
        // ленту на каждом переподключении. Ошибки расшифровки по-прежнему видны в ленте.
        if (text == SysMsg.CONNECTED) return
        runOnUiThread { addMessage(resolved, isOwn = false) }
    }
    override fun onPeerIdResolved(peerId: String) {
        // №38: адресата меняет ТОЛЬКО пользователь (нажатие на контакт). Сеть - никогда.
    }
    // №63в: сколько входящих записано с момента старта экрана; только главный поток. Нужно loadHistory.
    private var storedSeq = 0L

    // №63в: текст уже в БД — только рисуем. Историю мог успеть нарисовать loadHistory: второй раз не рисуем.
    override fun onTextStored(peerId: String, msgId: Long, text: String, contact: Boolean) {
        runOnUiThread {
            if (currentPeerId == "UNKNOWN" && ContactSet.isKnown(peerId)) { currentPeerId = peerId; saveLastPeerId(peerId) }
            storedSeq++
            val drawn = (0 until containerMessages.childCount).any { i ->
                val v = containerMessages.getChildAt(i); v is TextView && v.tag == msgId }
            if (!drawn) addMessage(text, isOwn = false, persist = false, peerId = peerId, msgId = msgId)
            if (shouldNotify(contact)) notifyIncoming()
        }
    }

    override fun onChatReceived(peerId: String, rawDecrypted: String) {
        runOnUiThread {
            // Активный чат меняем ТОЛЬКО если он ещё не выбран (первый контакт).
            // Иначе входящее от Боба НЕ угонит открытый чат Алисы: сообщение
            // сохранится под своим пиром (handleDecrypted), notifyIncoming предупредит.
            // №38: входящее не меняет ни открытый, ни сохранённый чат - только если чат не выбран вообще
            // №45b: «первый собеседник» — только свой контакт; незнакомец чат на экран не открывает.
            if (currentPeerId == "UNKNOWN" && ContactSet.isKnown(peerId)) { currentPeerId = peerId; saveLastPeerId(peerId) }
            handleDecrypted(peerId, rawDecrypted)
        }
    }
    override fun onInitialHandshakeReceived(peerId: String, content: String) {
        runOnUiThread {
            if (currentPeerId == "UNKNOWN" && ContactSet.isKnown(peerId)) { currentPeerId = peerId; saveLastPeerId(peerId) }   // №38, №45b
            if (com.libcryptsafe.util.InitialContent.isChatV1(content)) handleDecrypted(peerId, content)   // общий конвейер: ACK, повтор, незнакомцы, порядок
            else deliverIncoming(content, peerId)   // старый формат: голый текст
        }
    }

    override fun onChannelPosts(channelId: String, posts: List<IncomingPost>) {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                for (p in posts) {
                    try {
                        channelRepo.saveIncomingPost(
                            com.libcryptsafe.db.PostEntity(channelId, p.seq, p.ts, p.content, p.sig))
                    } catch (e: SecurityException) {
                        // подделка/мусор с relay -> пропустить, продолжить остальные
                    } catch (e: Exception) { }
                }
            }
            // если открыт этот канал — обновить ленту
            if (openChannelId == channelId) refreshPosts(channelId)
        }
    }

    // === Нарды Кирпич 4а: реализация GameCallback (мост GameManager <-> UI/сеть) ===
    override fun onSendGameEvent(targetPeerId: String, gameJson: String) {
        sendGameEvent(targetPeerId, gameJson)
    }
    // №45a: приглашение от КОНТАКТА — диалог с именем и хвостом ID; от НЕЗНАКОМЦА — диалога нет,
    // отклоняем молча для него и показываем заметку с полным ID (не чаще раза в 10 мин на ID).
    private val strangerInviteNotedAt = HashMap<String, Long>()
    override fun onInviteReceived(fromPeerId: String) {
        lifecycleScope.launch {
            val book = withContext(Dispatchers.IO) { db.contactDao().getAllOnce() }.map { it.name to it.contactId }
            val now = android.os.SystemClock.elapsedRealtime()
            when (val d = IncomingInvite.decide(book, fromPeerId, strangerInviteNotedAt[fromPeerId], now)) {
                is IncomingInvite.Decision.Stranger -> {
                    gameManager.declineInvite()
                    SafeLogger.w("GAME_MGR") { "приглашение от незнакомца отклонено" }
                    if (d.notify) { strangerInviteNotedAt[fromPeerId] = now; toast(IncomingInvite.strangerText(fromPeerId)) }
                }
                is IncomingInvite.Decision.Show -> androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Нарды")
                    .setMessage("Приглашение в игру от " + d.label)
                    .setPositiveButton("Принять") { _, _ -> gameManager.acceptInvite() }
                    .setNegativeButton("Отклонить") { _, _ -> gameManager.declineInvite(notifyPeer = true) }
                    .setCancelable(false)
                    .show()
            }
        }
    }
    override fun onGameStarted(peerId: String, gameId: String) {
        runOnUiThread {
            android.widget.Toast.makeText(this, "\u041f\u0430\u0440\u0442\u0438\u044f \u043d\u0430\u0447\u0430\u043b\u0430\u0441\u044c", android.widget.Toast.LENGTH_SHORT).show()
            SafeLogger.i("GAME_MGR") { "\u041f\u0430\u0440\u0442\u0438\u044f ACTIVE game=$gameId peer=$peerId" }
            startActivity(android.content.Intent(this, GameActivity::class.java))
        }
    }

    override fun onOpeningDone(first: PlayerType, myDie: Int, peerDie: Int) {
        runOnUiThread { GameActivity.CURRENT?.startOnlineGameWithTurn(first, myDie, peerDie) }
    }
    override fun onRemoteMove(from: Int, to: Int, die: Int) {
        runOnUiThread { GameActivity.CURRENT?.applyRemoteMove(from, to, die) }
    }
    override fun onRemoteRoll(a: Int, b: Int) {
        runOnUiThread { GameActivity.CURRENT?.applyRemoteRoll(a, b) }
    }
    override fun onLocalRoll(a: Int, b: Int) {   // №48 шаг 3: мой бросок из общей случайности
        runOnUiThread { GameActivity.CURRENT?.applyOwnRoll(a, b) }
    }

    override fun onOpponentLeft() {
        runOnUiThread {
            android.widget.Toast.makeText(this, "\u0441\u043e\u043f\u0435\u0440\u043d\u0438\u043a \u043f\u043e\u043a\u0438\u043d\u0443\u043b \u0438\u0433\u0440\u0443", android.widget.Toast.LENGTH_LONG).show()
            // через 2 сек закрыть экран игры у второго игрока -> вернётся в меню, готов к новому приглашению
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                GameActivity.CURRENT?.finish()
            }, 2000)
        }
    }

    override fun onGameSystemMessage(text: String) {
        runOnUiThread { android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyScreenSecurity()
        createNotificationChannel()
        requestNotificationPermission()
        startMessengerService()
        setContentView(R.layout.activity_main)
        cleanupExports()   // S4-C: подмести расшифрованные экспорт-следы прошлых сессий
        setupSelectionPanel()
        cleanupVoiceTemp()   // подмести plain-звук прошлых сессий


        containerMessages = findViewById(R.id.container_messages)
        scrollMessages    = findViewById(R.id.scroll_messages)
        etMessage         = findViewById(R.id.et_message)
        tvStatus          = findViewById(R.id.tv_status)

        // №18: БД открываем НЕ в главном потоке. getInstance() форсирует открытие SQLCipher
        // (PBKDF2 + миграции): на слабом устройстве это секунды -> main заблокирован,
        // MessengerService не успевает startForeground -> RemoteServiceException/ANR
        // (поймано трассой ANR на эмуляторе: main в AppDatabase.getInstance).
        // Всё, что трогает db, стартует только после готовности (checkAppLock -> startApp).
        lifecycleScope.launch {
            db = withContext(Dispatchers.IO) {
                val d = AppDatabase.getInstance(this@MainActivity)
                // Прогрев тяжёлой крипты тоже в фоне: EC-ключ личности в Keystore и загрузка
                // libcryptosafe + генерация пары (замер: 4.9 с main под ARM-трансляцией).
                // Оба вызова идемпотентны/кешируются -> в startApp() станут мгновенными.
                com.libcryptsafe.db.KeyStoreManager.getOrCreateStableId(this@MainActivity)
                com.libcryptsafe.util.NetIdentity.pubKey
                d
            }
            checkAppLock()
        }
    }

    // L2 Кирпич 1: запуск фонового сервиса. startForegroundService (не startService) —
    // иначе на Android 8+ упадёт; сервис сам вызывает startForeground в onStartCommand.
    private var messengerService: MessengerService? = null
    private val svcConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName?, b: android.os.IBinder?) {
            val svc = (b as MessengerService.LocalBinder).getService()
            messengerService = svc
            networkManager = svc.ensureNetwork(SERVER_URL, myStableId, myPubKey)
            svc.registerActivity(this@MainActivity)
        }
        override fun onServiceDisconnected(name: android.content.ComponentName?) { messengerService = null }
    }
    private fun bindMessengerService() {
        bindService(Intent(this, MessengerService::class.java), svcConnection, Context.BIND_AUTO_CREATE)
    }

    private fun startMessengerService() {
        val intent = Intent(this, MessengerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    // Проверка блокировки приложения при старте
    private fun checkAppLock() {
        val prefs = getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
        val locked = prefs.getBoolean("app_lock_enabled", false)
        if (!locked) {
            startApp()
            return
        }
        val bm = BiometricManager.from(this)
        val can = bm.canAuthenticate(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
        if (can != BiometricManager.BIOMETRIC_SUCCESS) {
            startApp()
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    startApp()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    finish()
                }
            })
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.lock_title))
            .setSubtitle(getString(R.string.lock_subtitle))
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
        prompt.authenticate(promptInfo)
    }

    // ПОЛНОЕ КРИПТОУДАЛЕНИЕ всех данных (необратимо!)
    private fun wipeAllData() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                // 1. чистим строки БД (на случай открытой БД)
                try { db.messageDao().clearAll() } catch (_: Exception) {}
                // 2. закрываем БД
                try { db.close() } catch (_: Exception) {}
                // 3. УНИЧТОЖАЕМ ключ и passphrase (крипто-shredding)
                com.libcryptsafe.db.KeyStoreManager.wipeKey(this@MainActivity)
                // 4. удаляем файл БД
                try { deleteDatabase("libcryptsafe_messages.db") } catch (_: Exception) {}
                // 5. чистим все настройки
                try {
                    getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
                        .edit().clear().apply()
                } catch (_: Exception) {}
            }
            // 6. закрываем приложение полностью
            finishAffinity()
        }
    }

    // Запуск приложения после разблокировки (или если блокировка выкл)
    private fun startApp() {
        // Persist: восстановить последний диалог -> loadHistory увидит непустой peer
        val lastPeer = try { com.libcryptsafe.db.KeyStoreManager.loadLastPeer(this) } catch (_: Exception) { null }
        if (lastPeer != null) { currentPeerId = lastPeer; lastSavedPeer = lastPeer }
        loadHistory()
        // Стабильный ID клиента (постоянный, переживает перезапуски) — пока в лог
        val stableId = com.libcryptsafe.db.KeyStoreManager.getOrCreateStableId(this)
        myStableId = stableId
        SafeLogger.d("CRYPT_SAFE") { "My Stable ID: $stableId" }
        // X3DH: инициализация prekeys (идемпотентно). Использует identity-ключ
        // из KeyStore (не myPubKey!). На IO — генерация 50 ключей + TEE-подпись.
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                PrekeyManager.bootstrap(this@MainActivity)
            } catch (e: Exception) {
                SafeLogger.e("PREKEY_MGR") { "bootstrap: ${e.message}" }
            }
        }
        // Карточка ID в хабе 'Ещё': показать + копировать
        findViewById<TextView>(R.id.tv_my_id).text = stableId
        findViewById<Button>(R.id.btn_copy_id).setOnClickListener {
            val clip = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clip.setPrimaryClip(android.content.ClipData.newPlainText("LibCryptSafe ID", stableId))
            android.widget.Toast.makeText(this, getString(R.string.my_id_copied), android.widget.Toast.LENGTH_SHORT).show()
        }
        myPubKey = com.libcryptsafe.util.NetIdentity.pubKey   // B: одна пара на процесс
        if (myPubKey != null) {
            val fp = CryptoManager.getFingerprint()
            tvStatus.text = getString(R.string.status_connecting, fp.take(8))
        }
        bindMessengerService()   // B: сеть берём у сервиса
        findViewById<android.widget.ImageButton>(R.id.btn_attach_photo).setOnClickListener {
            startPhotoPicker()
        }
        findViewById<android.widget.ImageButton>(R.id.btn_voice).setOnClickListener {
            if (voiceRecorder != null) stopVoiceRecording()   // идёт запись -> стоп
            else if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
                     == android.content.pm.PackageManager.PERMISSION_GRANTED) startVoiceRecording()
            else audioPermLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        }
        findViewById<Button>(R.id.btn_send).setOnClickListener {
            val text = etMessage.text.toString().trim()
            if (text.isNotEmpty()) {
                // X3DH-команды (/to, /reset) не зависят от старого handshake
                // Блок 3: отправка всегда через sendMessage -> sendToPeer (per-contact X3DH).
                // Убран устаревший UI-барьер handshakeDone (рудимент g_session) —
                // он плодил "ожидание второго пользователя" в ленте чата.
                sendMessage(text)
                etMessage.text.clear()
            }
        }
        setupTabs()
        setupClearHistory()
        setupWipeData()
        setupMore()
        setupGames()
        setupChannels()
        setupSubscribe()
        setupContacts()
        checkEnvironment()
    }

    private fun setupTabs() {
        val tabChat   = findViewById<TextView>(R.id.tab_chat)
        val tabNet    = findViewById<TextView>(R.id.tab_network)
        val chatView  = findViewById<ScrollView>(R.id.scroll_messages)
        val netView   = findViewById<LinearLayout>(R.id.container_network)
        val inputBar  = findViewById<LinearLayout>(R.id.container_input)
        val tabMore   = findViewById<TextView>(R.id.tab_more)
        val moreView  = findViewById<android.view.View>(R.id.container_more)
        val tabGames  = findViewById<TextView>(R.id.tab_games)
        val gamesView = findViewById<android.widget.ScrollView>(R.id.container_games)
        val tabContacts = findViewById<TextView>(R.id.tab_contacts)
        val contactsView = findViewById<android.widget.ScrollView>(R.id.container_contacts)
        val tabChannels = findViewById<TextView>(R.id.tab_channels)
        val channelsView = findViewById<android.widget.ScrollView>(R.id.container_channels)
        val tabVault = findViewById<TextView>(R.id.tab_vault)
        val vaultView = findViewById<android.widget.ScrollView>(R.id.container_vault)

// Единый переключатель вкладок: показывает один контейнер, гасит остальные.
        // active — id активного таба. inputBar виден только на чате.
        val tabs = listOf(tabChat, tabNet, tabMore, tabGames, tabContacts, tabChannels, tabVault)
        fun selectTab(active: TextView) {
            chatView.visibility  = if (active == tabChat)  android.view.View.VISIBLE else android.view.View.GONE
            netView.visibility   = if (active == tabNet)   android.view.View.VISIBLE else android.view.View.GONE
            moreView.visibility  = if (active == tabMore)  android.view.View.VISIBLE else android.view.View.GONE
            gamesView.visibility = if (active == tabGames) android.view.View.VISIBLE else android.view.View.GONE
            contactsView.visibility = if (active == tabContacts) android.view.View.VISIBLE else android.view.View.GONE
            channelsView.visibility = if (active == tabChannels) android.view.View.VISIBLE else android.view.View.GONE
            vaultView.visibility = if (active == tabVault) android.view.View.VISIBLE else android.view.View.GONE
            inputBar.visibility  = if (active == tabChat)  android.view.View.VISIBLE else android.view.View.GONE
            for (t in tabs) {
                val on = t == active
                t.setBackgroundResource(if (on) R.drawable.tab_active else R.drawable.tab_inactive)
                t.setTextColor(if (on) 0xFF7CFFB0.toInt() else 0xFF8A93A0.toInt())
            }
        }

        tabVault.setOnClickListener { selectTab(tabVault); loadVault() }
        tabChat.setOnClickListener  { selectTab(tabChat) }
        tabNet.setOnClickListener   { selectTab(tabNet); updateNetworkPanel() }
        tabMore.setOnClickListener  { selectTab(tabMore) }
        tabGames.setOnClickListener { selectTab(tabGames) }
        tabContacts.setOnClickListener { selectTab(tabContacts); refreshContacts() }
        tabChannels.setOnClickListener { selectTab(tabChannels); refreshChannels() }
    }

    // Карточки игр (пока заглушки — игры в разработке)
    // Каналы: создание через диалог (только имя), генерация пары, запись в БД
    private val channelRepo by lazy { ChannelRepository(this) }
    // МЕДИА (Этап 2): чистый контроллер, свои зависимости; НЕ тянет db/сеть.
    /** S2: сохранить фото в сейф (private). Вынесен ОТДЕЛЬНЫМ методом, а не в
     *  lazy-блоке mediaController — вызов mediaController изнутри его же
     *  инициализации даёт recursive type-check. Здесь mediaController уже создан. */
    private fun saveMediaToVault(bytes: ByteArray, peer: String?, btn: android.widget.TextView) {
        val vault = mediaController.encryptForVault(bytes)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                db.mediaDao().insert(com.libcryptsafe.db.MediaEntity(
                    peerId = peer, storageKey = vault.first,
                    encryptedBlob = vault.second, mediaKind = "photo"))
                runOnUiThread { btn.text = "\uD83D\uDD12 Сохранено"; btn.isClickable = false }
                SafeLogger.i("MEDIA_VAULT") { "photo saved to vault" }
            } catch (e: Exception) {
                SafeLogger.e("MEDIA_VAULT") { "save failed: ${e.message}" }
                runOnUiThread { toast("не удалось сохранить") }
            }
        }
    }

    // ✓✓ для медиа: отправитель кадра, который сейчас в mediaController.onIncoming
    // (onMediaComplete вызывается синхронно внутри него). Только главный поток.
    private var mediaAckPeer: String? = null

    private val mediaController by lazy {
        com.libcryptsafe.media.MediaController(
            com.libcryptsafe.media.MediaCrypto(com.libcryptsafe.media.NativeChunkCipher()),
            com.libcryptsafe.media.MediaSerializer(com.libcryptsafe.media.AndroidBase64Codec())
        ).also { mc ->
            // Приём готового файла. Тело — в UI-2 (сохранить + показать как фото в чате).
            mc.onMediaComplete = { tid, kind, bytes ->
                // ✓✓ для медиа: подтвердить отправителю сборку — ТОЛЬКО контакту (№45b).
                mediaAckPeer?.let { p ->
                    if (ContactSet.isKnown(p)) sendAck(p, com.libcryptsafe.media.MediaAck.nonce(
                        com.libcryptsafe.media.AndroidBase64Codec().encode(tid.bytes)))
                }
                // UI-2: входящее фото -> Bitmap -> ImageView в ленте. IN-MEMORY:
                // байты НЕ пишем на диск (форензик-след на изъятом телефоне —
                // тот самый метаданный риск, от которого весь проект). Дисковая
                // персистентность (шифровать/TTL/ручное сохранить) — отдельный
                // OPSEC-кирпич позже, осознанным решением.
                runOnUiThread {
                    // VOICE -> плеер, PHOTO -> картинка (kind из INIT, под-шаг 1).
                    if (kind == com.libcryptsafe.media.MediaKind.VOICE) {
                        addVoiceBubble(bytes); return@runOnUiThread
                    }
                    val bmp = try {
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } catch (e: Exception) { null }
                    if (bmp != null) {
                        val iv = android.widget.ImageView(this@MainActivity).apply {
                            setImageBitmap(bmp)
                            adjustViewBounds = true
                            maxWidth = (resources.displayMetrics.widthPixels * 0.8).toInt()
                            setPadding(8, 8, 8, 8)
                            setBackgroundResource(R.drawable.bubble_other)
                        }
                        // S2: контейнер фото + кнопка "Сохранить в сейф". Дефолт —
                        // ЭФЕМЕРНОСТЬ (байты в RAM, исчезнут при рестарте/смене ключей).
                        // Нажал "Сохранить" -> шифруем storage-ключом -> MediaDao (private).
                        val savedPeer = currentPeerId
                        val box = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(iv)
                        }
                        val saveBtn = android.widget.TextView(this@MainActivity).apply {
                            text = "\uD83D\uDCBE Сохранить в сейф"
                            textSize = 13f
                            setPadding(8, 6, 8, 6)
                            setTextColor(0xFF7CFFB0.toInt())
                        }
                        saveBtn.setOnClickListener { saveMediaToVault(bytes, savedPeer, saveBtn) }
                        box.addView(saveBtn)
                        attachMediaDelete(box)
                        SafeLogger.d("MEDIA_RECV") { "photo shown" }
                        addBubbleView(box, isOwn = false)
                    } else {
                        // decode вернул null (битые/недособранные байты) — НЕ молча
                        // пустой прямоугольник (это выглядело бы как \"фото не пришло\"),
                        // а честный видимый маркер приёма.
                        SafeLogger.w("MEDIA_RECV") { "decode failed, placeholder shown" }
                        addMessage("\uD83D\uDDBC не удалось отобразить", isOwn = false)
                    }
                }
            }
        }
    }
    private fun setupChannels() {
        findViewById<android.widget.Button>(R.id.btn_create_channel).setOnClickListener {
            val input = android.widget.EditText(this).apply {
                hint = getString(R.string.channel_name_hint); isSingleLine = true
            }
            val pad = (16 * resources.displayMetrics.density).toInt()
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0); addView(input)
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.channel_new_title))
                .setView(box)
                .setPositiveButton(getString(R.string.channel_create_ok)) { _, _ ->
                    val title = input.text.toString().trim()
                    if (title.isNotEmpty()) {
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                            val ch = withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.createChannel(title) }
                            if (ch != null) refreshChannels()
                        }
                    }
                }
                .setNegativeButton(getString(R.string.channel_cancel), null)
                .show()
        }
    }

    // Подписаться на чужой канал: ввод channelId (Base64) + локальное имя.
    // Общий путь подписки: и ручной ввод, и QR-сканер используют один код (без дублирования).
    private fun doSubscribe(cid: String) {
        if (cid.isEmpty()) return
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.subscribe(cid, cid.take(12)) }
            refreshChannels()
            fetchChannelFromRelay(cid)
        }
    }

    // Сканер QR (zxing-android-embedded, ActivityResultContract).
    private val qrScanLauncher = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        val cid = result.contents
        if (!cid.isNullOrEmpty()) doSubscribe(cid)
    }

    // Разрешение камеры (runtime, современный ActivityResultContract).
    private var voiceRecorder: android.media.MediaRecorder? = null
    private var voiceFile: java.io.File? = null
    private var voiceStartMs: Long = 0L
    private val audioPermLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) startVoiceRecording() else toast("нужно разрешение микрофона") }

    private val cameraPermLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            qrScanLauncher.launch(com.journeyapps.barcodescanner.ScanOptions().apply {
                setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                setPrompt(getString(R.string.channel_id_hint))
                setBeepEnabled(false)
            })
        } else {
            android.widget.Toast.makeText(this, getString(R.string.channel_id_hint), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // ===== ФОТО (UI-1): системный Photo Picker (БЕЗ разрешений на Android 13+) =====
    private val photoPickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) handleSelectedPhoto(uri)
    }

    private fun startPhotoPicker() {
        if (currentPeerId == "UNKNOWN" || currentPeerId.isEmpty()) {
            android.widget.Toast.makeText(this, "Сначала выбери контакт", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        photoPickerLauncher.launch(
            androidx.activity.result.PickVisualMediaRequest.Builder()
                .setMediaType(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)
                .build()
        )
    }

    // UI-3: выбор качества перед отправкой. High (~2МБ, ~90 чанков) входит в
    // непроверенную зону доставки (backpressure/CONTROL-добор — отложены), потому
    // предупреждаем. Настоящий оригинал (10МБ+) НЕ даём до backpressure-кирпича.
    private fun handleSelectedPhoto(uri: android.net.Uri) {
        val presets = arrayOf("Сжато (~100КБ)", "Среднее (~500КБ)", "Качество (~2МБ)")
        val limits = intArrayOf(100 * 1024, 500 * 1024, 2 * 1024 * 1024)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Качество фото")
            .setItems(presets) { _, which ->
                if (which == 2) {
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setMessage("Большое фото может не дойти на нестабильной сети. Отправить?")
                        .setPositiveButton("Отправить") { _, _ -> doSendPhoto(uri, limits[2]) }
                        .setNegativeButton("Отмена", null).show()
                } else doSendPhoto(uri, limits[which])
            }.show()
    }

    private fun doSendPhoto(uri: android.net.Uri, limitBytes: Int) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bitmap = contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it)
                }
                if (bitmap == null) {
                    runOnUiThread { android.widget.Toast.makeText(this@MainActivity, "не удалось прочитать фото", android.widget.Toast.LENGTH_SHORT).show() }
                    return@launch
                }
                val jpeg = compressToLimit(bitmap, limitBytes)
                // OPSEC: без размера/peerId в логе (метаданные связи).
                SafeLogger.i("MEDIA_UI") { "photo selected, sending" }
                sendMedia(currentPeerId, com.libcryptsafe.media.MediaKind.PHOTO, jpeg,
                    "\uD83D\uDCF7 \u0444\u043e\u0442\u043e (${jpeg.size/1024}KB)")
            } catch (e: Exception) {
                SafeLogger.e("MEDIA_UI") { "photo pick error" }
            }
        }
    }

    // Сжимает Bitmap в JPEG <= limitBytes: quality 90->20, потом уменьшает разрешение вдвое.
    private fun compressToLimit(src: android.graphics.Bitmap, limitBytes: Int): ByteArray {
        var bmp = src
        while (true) {
            for (q in 90 downTo 20 step 10) {
                val out = java.io.ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, out)
                val bytes = out.toByteArray()
                if (bytes.size <= limitBytes) return bytes
            }
            val nw = bmp.width / 2; val nh = bmp.height / 2
            if (nw < 100 || nh < 100) {
                val out = java.io.ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 20, out)
                return out.toByteArray()
            }
            bmp = android.graphics.Bitmap.createScaledBitmap(bmp, nw, nh, true)
        }
    }

    private fun startQrScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            qrScanLauncher.launch(com.journeyapps.barcodescanner.ScanOptions().apply {
                setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                setPrompt(getString(R.string.channel_id_hint))
                setBeepEnabled(false)
            })
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun setupSubscribe() {
        val btn = findViewById<android.widget.Button>(R.id.btn_subscribe_channel)
        btn.setOnClickListener {
            val input = android.widget.EditText(this).apply {
                hint = getString(R.string.channel_id_hint); isSingleLine = true
            }
            val scanBtn = android.widget.Button(this).apply {
                text = getString(R.string.channel_scan_qr)
            }
            val pad = (16 * resources.displayMetrics.density).toInt()
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0)
                addView(scanBtn); addView(input)
            }
            val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.channel_sub_title))
                .setView(box)
                .setPositiveButton(getString(R.string.channel_sub_ok)) { _, _ ->
                    doSubscribe(input.text.toString().trim())
                }
                .setNegativeButton(getString(R.string.channel_cancel), null)
                .create()
            scanBtn.setOnClickListener {
                dialog.dismiss()
                startQrScan()
            }
            dialog.show()
        }
    }

    // Долгий тап -> удалить канал. Разное предупреждение: свой (необратимо) vs подписка (безопасно).
    private fun confirmDeleteChannel(channelId: String, title: String, isOwned: Boolean) {
        val msg = if (isOwned) getString(R.string.channel_delete_owned) else getString(R.string.channel_delete_sub)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.channel_delete_title) + ": " + title)
            .setMessage(msg)
            .setPositiveButton(getString(R.string.channel_delete_ok)) { _, _ ->
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                    withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.deleteChannel(channelId) }
                    refreshChannels()
                }
            }
            .setNegativeButton(getString(R.string.channel_cancel), null)
            .show()
    }

    private fun refreshChannels() {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            val channels = withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.getChannels() }
            val list = findViewById<LinearLayout>(R.id.list_channels)
            list.removeAllViews()
            for (ch in channels) {
                val tv = android.widget.TextView(this@MainActivity).apply {
                    text = ch.title + (if (ch.isOwned) " " + getString(R.string.channel_owned) else "")
                    textSize = 16f
                    setPadding(24, 24, 24, 24)
                    setTextColor(0xFFFFFFFF.toInt())
                    setOnClickListener { openChannel(ch.channelId, ch.title, ch.isOwned) }
                    setOnLongClickListener { confirmDeleteChannel(ch.channelId, ch.title, ch.isOwned); true }
                }
                list.addView(tv)
            }
        }
    }

    // Открыть канал: показать посты, поле ввода только владельцу.
    private var openChannelId: String? = null
    private fun openChannel(channelId: String, title: String, isOwned: Boolean) {
        openChannelId = channelId
        findViewById<android.widget.ScrollView>(R.id.container_channels).visibility = android.view.View.GONE
        val posts = findViewById<LinearLayout>(R.id.container_posts)
        posts.visibility = android.view.View.VISIBLE
        findViewById<android.widget.TextView>(R.id.posts_channel_title).apply {
            text = title + (if (isOwned) " " + getString(R.string.channel_owned) else "")
            // тап на заголовок -> показать QR (+ кнопка скопировать ID как fallback)
            setOnClickListener { showChannelQr(channelId) }
        }
        // поле написания новости — ТОЛЬКО владельцу
        findViewById<LinearLayout>(R.id.input_post_area).visibility =
            if (isOwned) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.widget.TextView>(R.id.btn_posts_back).setOnClickListener {
            posts.visibility = android.view.View.GONE
            findViewById<android.widget.ScrollView>(R.id.container_channels).visibility = android.view.View.VISIBLE
            openChannelId = null
        }
        findViewById<android.widget.Button>(R.id.btn_publish_post).setOnClickListener {
            val input = findViewById<android.widget.EditText>(R.id.input_post)
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                    val post = withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.publishPost(channelId, text) }
                    if (post != null) {
                        input.setText(""); refreshPosts(channelId)
                        sendPostToRelay(post)   // публикуем на слепой relay
                    }
                }
            }
        }
        refreshPosts(channelId)
        fetchChannelFromRelay(channelId)   // тянем свежие посты с relay
    }

    // Brick 3: short-polling of the relay with jitter for background feed refresh.
    private fun startChannelPolling() {
        pollingJob?.cancel()
        pollingJob = lifecycleScope.launch {
            while (isActive) {
                val jitter = (115_000..125_000).random().toLong()
                kotlinx.coroutines.delay(jitter)
                val channels = withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.getChannels() }
                for (ch in channels) fetchChannelFromRelay(ch.channelId)
            }
        }
    }
    private fun stopChannelPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }
    // Отправить пост на слепой relay: {channel_post, channelId, seq, payload:{ts,content,sig}}
    private fun sendPostToRelay(post: com.libcryptsafe.db.PostEntity) {
        try {
            val payload = org.json.JSONObject().apply {
                put("ts", post.timestamp)
                put("content", post.content)
                put("sig", android.util.Base64.encodeToString(post.signature, android.util.Base64.NO_WRAP))
            }
            val envelope = org.json.JSONObject().apply {
                put("type", "channel_post")
                put("channelId", post.channelId)
                put("seq", post.seq)
                put("payload", payload.toString())
            }.toString()
            networkManager?.sendJson(envelope)
        } catch (e: Exception) { SafeLogger.e("CHANNEL_POST") { "send failed: " + e.javaClass.simpleName } }
    }

    // Запросить у relay посты канала с seq>lastSeq (инкрементальная докачка).
    private fun fetchChannelFromRelay(channelId: String) {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            val sinceSeq = withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.libcryptsafe.db.AppDatabase.getInstance(this@MainActivity).postDao().lastSeq(channelId) ?: 0L
            }
            val req = org.json.JSONObject().apply {
                put("type", "channel_fetch")
                put("channelId", channelId)
                put("sinceSeq", sinceSeq)
            }.toString()
            networkManager?.sendJson(req)
        }
    }

    // Показать QR-код канала для передачи (генерация полностью офлайн, данные никуда не уходят).
    private fun showChannelQr(channelId: String) {
        val imageView = android.widget.ImageView(this).apply {
            val size = (260 * resources.displayMetrics.density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
        }
        try {
            val writer = com.google.zxing.MultiFormatWriter()
            val matrix = writer.encode(channelId, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
            val bitmap = com.journeyapps.barcodescanner.BarcodeEncoder().createBitmap(matrix)
            imageView.setImageBitmap(bitmap)
        } catch (e: Exception) {
            SafeLogger.e("CHAN_QR") { "ошибка генерации QR: " + e.message }
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
            addView(imageView)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.channel_id_hint))
            .setView(box)
            .setPositiveButton(getString(R.string.channel_copy_id)) { _, _ ->
                val clip = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clip.setPrimaryClip(android.content.ClipData.newPlainText("channelId", channelId))
                android.widget.Toast.makeText(this@MainActivity, getString(R.string.channel_id_copied), android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(getString(R.string.channel_cancel), null)
            .show()
    }

    private fun refreshPosts(channelId: String) {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            val posts = withContext(kotlinx.coroutines.Dispatchers.IO) { channelRepo.getPosts(channelId) }
            val list = findViewById<LinearLayout>(R.id.list_posts)
            list.removeAllViews()
            if (posts.isEmpty()) {
                val empty = android.widget.TextView(this@MainActivity).apply {
                    text = getString(R.string.channel_empty)
                    textSize = 14f; setPadding(24, 24, 24, 24); setTextColor(0xFF8A93A0.toInt())
                }
                list.addView(empty)
            } else {
                val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
                for (post in posts) {   // seq ASC: старые сверху, новые снизу (как чат)
                    val tv = android.widget.TextView(this@MainActivity).apply {
                        text = post.content + "\n" + fmt.format(java.util.Date(post.timestamp))
                        textSize = 15f; setPadding(24, 20, 24, 20); setTextColor(0xFFFFFFFF.toInt())
                    }
                    list.addView(tv)
                }
                // прокрутить вниз к свежему
                findViewById<android.widget.ScrollView>(R.id.scroll_posts).post {
                    findViewById<android.widget.ScrollView>(R.id.scroll_posts).fullScroll(android.view.View.FOCUS_DOWN)
                }
            }
        }
    }

    // Контакты: добавление через диалог (имя + ID), валидация, запись в БД
    private fun setupContacts() {
        findViewById<Button>(R.id.btn_add_contact).setOnClickListener {
            val pad = (16 * resources.displayMetrics.density).toInt()
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
            }
            val inName = android.widget.EditText(this).apply {
                hint = getString(R.string.contact_name_hint)
                isSingleLine = true
            }
            val inId = android.widget.EditText(this).apply {
                hint = getString(R.string.contact_id_hint)
                isSingleLine = true
            }
            box.addView(inName); box.addView(inId)

            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.contacts_add))
                .setView(box)
                .setPositiveButton(getString(R.string.contact_save), null)  // override ниже
                .setNegativeButton(getString(R.string.contact_cancel), null)
                .create()
                .apply {
                    setOnShowListener {
                        getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            val name = ContactName.clean(inName.text.toString())   // 2..40, без управляющих
                            // канонизация ID: только hex, верхний регистр, ровно 16
                            val raw = inId.text.toString().uppercase().filter { it in "0123456789ABCDEF" }
                            when {
                                name == null ->
                                    toast(getString(R.string.contact_err_name))
                                raw.length != 16 ->
                                    toast(getString(R.string.contact_err_id))
                                else -> {
                                    val canon = raw.chunked(4).joinToString("-")
                                    val myId = com.libcryptsafe.db.KeyStoreManager.getOrCreateStableId(this@MainActivity)
                                    if (canon == myId) { toast(getString(R.string.contact_err_self)); return@setOnClickListener }
                                    lifecycleScope.launch {
                                        val dup = withContext(Dispatchers.IO) { db.contactDao().countById(canon) }
                                        if (dup > 0) { toast(getString(R.string.contact_err_dup)); return@launch }
                                        withContext(Dispatchers.IO) {
                                            db.contactDao().insert(com.libcryptsafe.db.ContactEntity(name = name, contactId = canon))
                                            db.messageDao().acceptStranger(canon)   // №45b: его запросы -> обычная переписка
                                        }
                                        toast(getString(R.string.contact_added))
                                        refreshContacts()
                                        dismiss()
                                    }
                                }
                            }
                        }
                    }
                }
                .show()
        }
    }

    // Перерисовка списка контактов из БД (разовый запрос, как loadHistory)
    private fun refreshContacts() {
        val list = findViewById<LinearLayout>(R.id.list_contacts)
        val empty = findViewById<TextView>(R.id.tv_contacts_empty)
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { db.contactDao().getAllOnce() }
            ContactSet.replaceAll(items.map { it.contactId })   // №45b: свой/незнакомец
            list.removeAllViews()
            empty.visibility = if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            val pad = (12 * resources.displayMetrics.density).toInt()
            for (c in items) {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, pad)
                    setBackgroundResource(R.drawable.glass_card)
                }
                val nameView = TextView(this@MainActivity).apply {
                    text = c.name
                    setTextColor(0xFFEAF1EC.toInt())
                    textSize = 15f
                }
                val idView = TextView(this@MainActivity).apply {
                    text = c.contactId
                    setTextColor(0xFF7CFFB0.toInt())
                    textSize = 13f
                    typeface = android.graphics.Typeface.MONOSPACE
                }
                row.addView(nameView); row.addView(idView)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * resources.displayMetrics.density).toInt() }
                row.layoutParams = lp
                // К5: тап по контакту -> открыть его диалог
                val peer = c.contactId
                val peerName = c.name
                row.setOnClickListener {
                    currentPeerId = peer
                    saveLastPeerId(peer)
                    loadHistory()                                // загрузить переписку этого контакта
                    findViewById<TextView>(R.id.tab_chat).performClick()  // перейти на вкладку Чат
                }
                // Удаление: долгое нажатие -> выбор (как у каналов). Сессию ключей НЕ трогаем.
                row.setOnLongClickListener { contactActions(c); true }
                list.addView(row)
            }
            renderRequests(list, pad)   // №45b: запросы — под контактами, в той же корутине (после removeAllViews)
        }
    }

    // №45b шаг 2: «Запросы от незнакомцев» — под списком контактов. Полный ID, число, время последнего.
    private suspend fun renderRequests(list: LinearLayout, pad: Int) {
        val reqs = withContext(Dispatchers.IO) {
            StrangerRequests.build(
                db.messageDao().strangerRequests(),
                db.contactDao().getAllOnce().map { it.contactId }.toSet(),
                db.blockedDao().allIds().toSet())
        }
        if (reqs.isEmpty()) return
        list.addView(TextView(this@MainActivity).apply {
            text = getString(R.string.requests_title, reqs.size)
            setTextColor(0xFFFFC46B.toInt()); textSize = 13f
            setPadding(0, pad, 0, pad / 2)
        })
        val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
        for (r in reqs) {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                setBackgroundResource(R.drawable.glass_card)
            }
            row.addView(TextView(this@MainActivity).apply {
                text = r.peerId                                   // ПОЛНЫЙ ID: хвост подбирается перебором
                setTextColor(0xFFFFC46B.toInt()); textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
            })
            row.addView(TextView(this@MainActivity).apply {
                text = getString(R.string.requests_meta, r.count, fmt.format(java.util.Date(r.lastTs)))
                setTextColor(0xFF8A93A0.toInt()); textSize = 12f
            })
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * resources.displayMetrics.density).toInt() }
            val peer = r.peerId
            row.setOnClickListener { openRequest(peer) }
            list.addView(row)
        }
    }

    // Прочитать запрос. Чтение НИЧЕГО не отправляет незнакомцу (ни ACK, ни «прочитано»).
    private fun openRequest(peerId: String) {
        lifecycleScope.launch {
            val msgs = withContext(Dispatchers.IO) { db.messageDao().strangerMessages(peerId) }
            val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
            val body = getString(R.string.requests_note) + "\n\n" +
                msgs.joinToString("\n\n") { fmt.format(java.util.Date(it.timestamp)) + "\n" + StrangerRequests.safeText(it.text) }
            val tv = TextView(this@MainActivity).apply {
                text = body; textSize = 14f; autoLinkMask = 0          // никаких автоссылок в чужом тексте
                val p = (20 * resources.displayMetrics.density).toInt(); setPadding(p, p / 2, p, 0)
            }
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle(getString(R.string.requests_from, peerId))
                .setView(android.widget.ScrollView(this@MainActivity).apply { addView(tv) })
                .setPositiveButton(getString(R.string.request_add)) { _, _ -> addFromRequest(peerId) }
                .setNeutralButton(getString(R.string.request_block)) { _, _ -> confirmRequest(peerId, block = true) }
                .setNegativeButton(getString(R.string.request_delete)) { _, _ -> confirmRequest(peerId, block = false) }
                .show()
        }
    }

    // «В контакты»: имя по тем же правилам; запросы становятся обычной перепиской.
    private fun addFromRequest(peerId: String) {
        val input = android.widget.EditText(this).apply {
            isSingleLine = true; hint = getString(R.string.request_name_hint)
            filters = arrayOf(android.text.InputFilter.LengthFilter(ContactName.MAX))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.request_add) + "  (" + peerId.takeLast(4) + ")")
            .setView(input)
            .setPositiveButton(getString(R.string.contact_save)) { _, _ ->
                val name = ContactName.clean(input.text.toString())
                if (name == null) { toast(getString(R.string.contact_err_name)); return@setPositiveButton }
                lifecycleScope.launch {
                    val added = withContext(Dispatchers.IO) {
                        if (db.contactDao().countById(peerId) > 0) false
                        else {
                            db.contactDao().insert(com.libcryptsafe.db.ContactEntity(name = name, contactId = peerId))
                            db.messageDao().acceptStranger(peerId)
                            true
                        }
                    }
                    toast(getString(if (added) R.string.contact_added else R.string.contact_err_dup))
                    refreshContacts()
                }
            }
            .setNegativeButton(getString(R.string.contact_cancel), null)
            .show()
    }

    // «Заблокировать» (+ удалить запросы) или «Удалить» (только запросы) — с подтверждением.
    private fun confirmRequest(peerId: String, block: Boolean) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setMessage(getString(if (block) R.string.request_block_confirm else R.string.request_delete_confirm, peerId))
            .setPositiveButton(getString(if (block) R.string.request_block else R.string.request_delete)) { _, _ ->
                lifecycleScope.launch {
                    val ids = withContext(Dispatchers.IO) {
                        if (block) db.blockedDao().insert(com.libcryptsafe.db.BlockedEntity(peerId))
                        db.messageDao().deleteStrangerMessages(peerId)
                        db.blockedDao().allIds()
                    }
                    if (block) BlockList.replaceAll(ids)
                    toast(getString(if (block) R.string.contact_blocked else R.string.request_deleted))
                    refreshContacts()
                }
            }
            .setNegativeButton(getString(R.string.contact_cancel), null)
            .show()
    }

    // Долгое нажатие на контакт: переименовать / удалить. В заголовке — хвост ID, чтобы не спутать тёзок.
    private fun contactActions(c: com.libcryptsafe.db.ContactEntity) {
        lifecycleScope.launch {
            val blocked = withContext(Dispatchers.IO) { db.blockedDao().countById(c.contactId) > 0 }
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle(c.name + "  (" + c.contactId.takeLast(4) + ")" + if (blocked) "  ⛔" else "")
                .setItems(arrayOf(getString(R.string.contact_rename), getString(R.string.contact_delete_title),
                    getString(if (blocked) R.string.contact_unblock else R.string.contact_block))) { _, which ->
                    when (which) { 0 -> renameContact(c); 1 -> confirmDeleteContact(c); else -> setBlocked(c, !blocked) }
                }
                .setNegativeButton(getString(R.string.channel_cancel), null)
                .show()
        }
    }

    // Чёрный список: входящее от этого ID выбрасывается в MessengerService (сообщения, игры, медиа, ACK).
    // Ему ничего не сообщаем. Присланное за время блокировки не сохраняется.
    private fun setBlocked(c: com.libcryptsafe.db.ContactEntity, block: Boolean) {
        lifecycleScope.launch {
            val ids = withContext(Dispatchers.IO) {
                val dao = db.blockedDao()
                if (block) dao.insert(com.libcryptsafe.db.BlockedEntity(c.contactId)) else dao.delete(c.contactId)
                dao.allIds()
            }
            BlockList.replaceAll(ids)
            toast(getString(if (block) R.string.contact_blocked else R.string.contact_unblocked))
        }
    }

    // Переименование: меняется только локальное имя (ID, сессия ключей и переписка — те же).
    private fun renameContact(c: com.libcryptsafe.db.ContactEntity) {
        val input = android.widget.EditText(this).apply {
            setText(c.name); setSelection(text.length); isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(ContactName.MAX))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.contact_rename) + "  (" + c.contactId.takeLast(4) + ")")
            .setView(input)
            .setPositiveButton(getString(R.string.contact_save)) { _, _ ->
                val newName = ContactName.clean(input.text.toString())
                if (newName == null) { toast(getString(R.string.contact_err_name)); return@setPositiveButton }
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { db.contactDao().rename(c.contactId, newName) }
                    refreshContacts()
                    toast(getString(R.string.contact_renamed))
                }
            }
            .setNegativeButton(getString(R.string.contact_cancel), null)
            .show()
    }

    // Удаление контакта. Сессия ключей СОХРАНЯЕТСЯ: собеседник продолжит писать по ней
    // (иначе его сообщения стали бы «ошибкой расшифровки»), а при повторном добавлении
    // переписка продолжится без нового X3DH.
    private fun confirmDeleteContact(c: com.libcryptsafe.db.ContactEntity) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.contact_delete_title) + ": " + c.name)
            .setMessage(getString(R.string.contact_delete_msg))
            .setPositiveButton(getString(R.string.contact_delete_all)) { _, _ -> deleteContact(c, wipeHistory = true) }
            .setNeutralButton(getString(R.string.contact_delete_keep)) { _, _ -> deleteContact(c, wipeHistory = false) }
            .setNegativeButton(getString(R.string.channel_cancel), null)
            .show()
    }

    private fun deleteContact(c: com.libcryptsafe.db.ContactEntity, wipeHistory: Boolean) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                db.contactDao().delete(c)
                if (wipeHistory) db.messageDao().clearDialog(c.contactId)
            }
            // Открыт чат удалённого -> закрыть его и забыть «последнего собеседника»,
            // иначе после перезапуска приложение снова откроет этот чат.
            if (currentPeerId == c.contactId) {
                currentPeerId = "UNKNOWN"; lastSavedPeer = null
                try { com.libcryptsafe.db.KeyStoreManager.clearLastPeer(this@MainActivity) } catch (_: Exception) { }
                loadHistory()
            }
            refreshContacts()
            toast(getString(if (wipeHistory) R.string.contact_deleted_all else R.string.contact_deleted_keep))
        }
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    // Онлайн-приглашение в нарды выбранного варианта. Один контакт обязателен
    // (currentPeerId). LONG/SHORT решает пункт меню; вариант едет в GAME_INVITE.
    // №51: соперника выбирает человек из СВОИХ контактов (InvitePicker). Раньше приглашение
    // молча уходило текущему собеседнику чата — 2026-11-06 ушло на эмулятор вместо телефона B.
    // Незнакомцу (собеседник не из контактов) пригласить нельзя.
    private fun inviteToNardi(variant: NardiVariant) {
        lifecycleScope.launch {
            val book = withContext(Dispatchers.IO) { db.contactDao().getAllOnce() }.map { it.name to it.contactId }
            // Уже жду ответа -> предложить отменить (не ждать 8 минут, если соперник молчит).
            gameManager.pendingInvitePeer()?.let { p ->
                val name = book.firstOrNull { it.second == p }?.first ?: "контакт"
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Ждём ответа")
                    .setMessage("Приглашение уже отправлено: $name (${p.takeLast(4)}). Отменить его?")
                    .setPositiveButton("Отменить приглашение") { _, _ -> gameManager.cancelInvite() }
                    .setNegativeButton("Ждать", null)
                    .show()
                return@launch
            }
            val opts = InvitePicker.options(book, currentPeerId)
            if (opts.isEmpty()) { toast("сначала добавь контакт"); return@launch }
            val title = if (variant == NardiVariant.SHORT) "Короткие — кого пригласить?" else "Длинные — кого пригласить?"
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setItems(opts.map { it.label }.toTypedArray()) { _, k ->
                    gameManager.sendInvite(opts[k].peerId, variant)
                    toast("приглашение → " + opts[k].label)
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
        }
    }

    private fun loadVault() {
        val list = findViewById<LinearLayout>(R.id.list_vault)
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { db.mediaDao().getAll() }
            list.removeAllViews()
            if (items.isEmpty()) {
                list.addView(TextView(this@MainActivity).apply {
                    text = "Сейф пуст"; setTextColor(0xFF8A93A0.toInt()); textSize = 14f
                }); return@launch
            }
            for (m in items) {
                val plain = mediaController.decryptForVault(m.storageKey, m.encryptedBlob) ?: continue
                val bmp = try { android.graphics.BitmapFactory.decodeByteArray(plain, 0, plain.size) }
                          catch (e: Exception) { null } ?: continue
                list.addView(android.widget.ImageView(this@MainActivity).apply {
                    setImageBitmap(bmp); adjustViewBounds = true
                    maxWidth = (resources.displayMetrics.widthPixels * 0.9).toInt(); setPadding(4, 4, 4, 4)
                })
                list.addView(TextView(this@MainActivity).apply {
                    text = "Отправить (покидает сейф)"
                    setTextColor(0xFF7CFFB0.toInt()); textSize = 13f; setPadding(4, 6, 4, 6)
                    setOnClickListener { confirmExport(m) }
                })
                list.addView(TextView(this@MainActivity).apply {
                    text = "Удалить из сейфа"
                    setTextColor(0xFFFF8A8A.toInt()); textSize = 13f; setPadding(4, 4, 4, 14)
                    setOnClickListener { shredMedia(m.id) }
                })
            }
        }
    }

    // S4: баннер информированного согласия перед выходом за периметр.
    private fun confirmExport(m: com.libcryptsafe.db.MediaEntity) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("⚠️ Данные покидают защищённую среду")
            .setMessage("Фото будет передано В ОТКРЫТОМ ВИДЕ (без ключей сейфа) через WhatsApp/Telegram или другое приложение. Дальше оно ВНЕ нашей защиты и может быть доступно третьим лицам. Продолжить?")
            .setPositiveButton("Продолжить") { _, _ -> exportMedia(m) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // Расшифровать -> временный файл в cacheDir/export/ -> FileProvider -> ACTION_SEND.
    // Временный файл = ПЛЕЙН-ТЕКСТ на диске (самый чувствительный след) -> затирается
    // в onResume/onCreate через secureShredFile (перезапись + удаление, не просто delete).
    private fun exportMedia(m: com.libcryptsafe.db.MediaEntity) {
        val plain = mediaController.decryptForVault(m.storageKey, m.encryptedBlob)
        if (plain == null) { toast("не удалось расшифровать"); return }
        try {
            val dir = java.io.File(cacheDir, "export").apply { mkdirs() }
            val f = java.io.File(dir, "img_" + System.currentTimeMillis() + ".jpg")
            f.writeBytes(plain)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "com.libcryptsafe.messenger.fileprovider", f)
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(android.content.Intent.createChooser(send, "Отправить фото"))
            SafeLogger.i("MEDIA_EXPORT") { "photo exported out of vault" }
            // ОTLOЖ. ЗАТИРАНИЕ: получатель (WhatsApp/Telegram) читает файл асинхронно,
            // мгновенно стереть нельзя (получит пустоту). Ждём 30с (чтения хватает
            // за 1-2с, запас большой), потом shred. Файл живёт СЕКУНДЫ, не до возврата
            // в приложение -> закрывает OPSEC-окно (plain-текст на диске недолго).
            lifecycleScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(30_000)
                try { secureShredFile(f); SafeLogger.i("MEDIA_EXPORT") { "timed shred ${f.name}" } }
                catch (e: Exception) { SafeLogger.e("MEDIA_EXPORT") { "timed shred failed: ${e.message}" } }
            }
        } catch (e: Exception) {
            SafeLogger.e("MEDIA_EXPORT") { "export failed: ${e.message}" }
            toast("ошибка экспорта")
        }
    }

    // Затереть ВСЕ временные экспорт-файлы (расшифрованные) shred'ом: перезапись
    // случайными байтами -> удаление. delete() на flash не стирает -> форензик-след.
    private fun cleanupExports() {
        lifecycleScope.launch(Dispatchers.IO) {
            val dir = java.io.File(cacheDir, "export")
            val files = dir.listFiles()
            SafeLogger.i("MEDIA_EXPORT") { "cleanup: dir=${dir.absolutePath} exists=${dir.exists()} files=${files?.size ?: -1}" }
            if (files == null) return@launch
            for (f in files) try {
                secureShredFile(f)
                SafeLogger.i("MEDIA_EXPORT") { "shredded ${f.name}" }
            } catch (e: Exception) {
                SafeLogger.e("MEDIA_EXPORT") { "shred FAILED ${f.name}: ${e.message}" }
            }
        }
    }

    private fun secureShredFile(f: java.io.File) {
        if (!f.exists()) return
        val len = f.length()
        if (len > 0) {
            val raf = java.io.RandomAccessFile(f, "rws")
            val buf = ByteArray(4096); val rnd = java.security.SecureRandom()
            var written = 0L
            while (written < len) {
                rnd.nextBytes(buf)
                val chunk = minOf(buf.size.toLong(), len - written).toInt()
                raf.write(buf, 0, chunk); written += chunk
            }
            raf.fd.sync(); raf.close()
        }
        f.delete()
    }

    private fun shredMedia(id: Long) {
        lifecycleScope.launch(Dispatchers.IO) {
            val zeros = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            db.mediaDao().shredKey(id, zeros)
            db.mediaDao().deleteRow(id)
            withContext(Dispatchers.Main) { loadVault() }
        }
    }

    // VOICE (вариант C): тап -> запись, тап -> стоп -> предпросмотр -> отправить.
    // Формат: OGG/OPUS моно 16kbps (~120КБ/мин, уровень среднего -> проходит надёжно).
    private fun startVoiceRecording() {
        if (voicePlayer != null) { toast("идёт воспроизведение"); return }
        if (voiceSending) { toast("идёт отправка"); return }
        try {
            val f = java.io.File(cacheDir, "voice_" + System.currentTimeMillis() + ".ogg")
            val rec = if (android.os.Build.VERSION.SDK_INT >= 31)
                android.media.MediaRecorder(this) else @Suppress("DEPRECATION") android.media.MediaRecorder()
            rec.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(android.media.MediaRecorder.OutputFormat.OGG)
            rec.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.OPUS)
            rec.setAudioChannels(1)
            rec.setAudioEncodingBitRate(16000)
            rec.setAudioSamplingRate(16000)
            rec.setMaxDuration(60_000)   // лимит 60с -> авто-стоп
            rec.setOnInfoListener { _, what, _ ->
                if (what == android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stopVoiceRecording()
            }
            rec.setOutputFile(f.absolutePath)
            rec.prepare(); rec.start()
            voiceRecorder = rec; voiceFile = f; voiceStartMs = System.currentTimeMillis()
            toast("Запись... (тап ещё раз = стоп)")
            SafeLogger.i("VOICE") { "recording started" }
        } catch (e: Exception) {
            SafeLogger.e("VOICE") { "start failed: ${e.message}" }; toast("ошибка записи")
            voiceRecorder = null; voiceFile = null
        }
    }

    private fun stopVoiceRecording() {
        val rec = voiceRecorder ?: return
        val f = voiceFile
        val durSec = ((System.currentTimeMillis() - voiceStartMs) / 1000).toInt()
        try { rec.stop() } catch (_: Exception) {}
        try { rec.release() } catch (_: Exception) {}
        voiceRecorder = null
        if (f == null || !f.exists() || f.length() == 0L || durSec < 1) {
            toast("слишком коротко"); f?.let { lifecycleScope.launch(Dispatchers.IO) { secureShredFile(it) } }; return
        }
        // Предпросмотр (вариант C): отправить или отменить.
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Голосовое ($durSec сек)")
            .setMessage("Отправить?")
            .setPositiveButton("Отправить") { _, _ -> sendVoiceFile(f) }
            .setNegativeButton("Отмена") { _, _ -> lifecycleScope.launch(Dispatchers.IO) { secureShredFile(f) } }
            .setCancelable(false).show()
    }

    private fun sendVoiceFile(f: java.io.File) {
        voiceSending = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bytes = f.readBytes()
                sendMedia(currentPeerId, com.libcryptsafe.media.MediaKind.VOICE, bytes,
                    "\uD83C\uDFA4 голосовое (${bytes.size/1024}KB)")
                SafeLogger.i("VOICE") { "voice sent" }
            } catch (e: Exception) {
                SafeLogger.e("VOICE") { "send failed: ${e.message}" }
            } finally {
                secureShredFile(f)   // затереть plain-звук после отправки
                voiceSending = false
            }
        }
    }

    // VOICE-плеер: голос в ленте = кнопка "воспроизвести". Байты держим в замыкании
    // (IN-MEMORY, как фото); воспроизведение пишет ВРЕМЕННЫЙ файл (MediaPlayer нужен
    // файл/дескриптор), затираем его после плея (plain-звук на диске - как экспорт).
    private fun addVoiceBubble(bytes: ByteArray) {
        val btn = TextView(this).apply {
            text = "▶ Голосовое сообщение"
            textSize = 15f; setPadding(28, 18, 28, 18)
            setBackgroundResource(R.drawable.bubble_other)
            setTextColor(0xFFD5DCE4.toInt())
            setOnClickListener { playVoice(bytes) }
        }
        attachMediaDelete(btn)
        addBubbleView(btn, isOwn = false)
        SafeLogger.d("VOICE") { "voice bubble shown" }
    }

    // Вторая линия обороны: plain-звук прошлых сессий (стоп до фикса, убийство процесса
    // посреди воспроизведения/записи) — затереть при запуске. Как cleanupExports().
    private fun cleanupVoiceTemp() {
        lifecycleScope.launch(Dispatchers.IO) {
            cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".ogg") &&
                (f.name.startsWith("play_") || f.name.startsWith("voice_")) }
                ?.forEach { secureShredFile(it) }
        }
    }

    private var voicePlayer: android.media.MediaPlayer? = null
    @Volatile private var voiceSending = false
    private var voicePlayFile: java.io.File? = null   // временный plain-звук текущего воспроизведения
    private fun playVoice(bytes: ByteArray) {
        if (voicePlayer != null) {   // тап по играющему -> стоп
            try { voicePlayer?.stop(); voicePlayer?.release() } catch (_: Exception) {}
            voicePlayer = null
            voicePlayFile?.let { pf -> lifecycleScope.launch(Dispatchers.IO) { secureShredFile(pf) } }
            voicePlayFile = null; return
        }
        if (voiceRecorder != null) { toast("идёт запись"); return }
        if (voiceSending) { toast("идёт отправка"); return }
        lifecycleScope.launch(Dispatchers.IO) {
            var f: java.io.File? = null
            try {
                f = java.io.File(cacheDir, "play_" + System.currentTimeMillis() + ".ogg")
                f.writeBytes(bytes)
                voicePlayer?.release()
                val mp = android.media.MediaPlayer()
                mp.setDataSource(f.absolutePath)
                mp.prepare()
                val tmp = f
                voicePlayFile = f
                mp.setOnCompletionListener {
                    it.release(); voicePlayer = null
                    lifecycleScope.launch(Dispatchers.IO) { secureShredFile(tmp) }
                }
                mp.start()
                voicePlayer = mp
                SafeLogger.i("VOICE") { "playing" }
            } catch (e: Exception) {
                SafeLogger.e("VOICE") { "play failed: ${e.message}" }
                f?.let { secureShredFile(it) }
                runOnUiThread { toast("не удалось воспроизвести") }
            }
        }
    }

    // Удаление сообщения (локально, у себя): long-press -> диалог -> deleteById + убрать бабл.
    // SQLCipher: DELETE оставляет ЗАШИФРОВАННЫЙ след (ключ в TEE) -> безопасный мусор
    // без ключа. У СЕБЯ: честный контроль своих данных, не чужого телефона.
    private fun showDeleteDialog(id: Long, view: android.view.View) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Удалить сообщение?")
            .setMessage("Сообщение удалится только у вас (на этом устройстве).")
            .setPositiveButton("Удалить") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) { db.messageDao().deleteById(id) }
                containerMessages.removeView(view)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // Удаление МЕДИА из окна чата (фото/голос): ТОЛЬКО removeView (убрать с экрана).
    // Чат = предпросмотр (in-memory), Сейф = активы (управляются в галерее S3).
    // Эфемерное медиа в БД нет -> удалять нечего; сохранённое остаётся в сейфе.
    private fun attachMediaDelete(view: android.view.View) {
        view.setOnLongClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Убрать из чата?")
                .setMessage("Медиа уберётся с экрана. Сохранённое в Сейф останется (удалите в галерее).")
                .setPositiveButton("Убрать") { _, _ -> containerMessages.removeView(view) }
                .setNegativeButton("Отмена", null)
                .show()
            true
        }
    }

    // MULTI-SELECT (групповое удаление, только текст). Состояние в памяти.
    private var selectionMode = false
    private val selectedMsgIds = mutableSetOf<Long>()
    private val selectedViews = mutableMapOf<Long, android.view.View>()

    private fun setupSelectionPanel() {
        findViewById<Button>(R.id.selection_delete).setOnClickListener {
            if (selectedMsgIds.isEmpty()) { exitSelectionMode(); return@setOnClickListener }
            val ids = selectedMsgIds.toList()
            lifecycleScope.launch(Dispatchers.IO) {
                ids.forEach { db.messageDao().deleteById(it) }   // из БД
                withContext(Dispatchers.Main) {
                    ids.forEach { id -> selectedViews[id]?.let { containerMessages.removeView(it) } }
                    exitSelectionMode()
                }
            }
        }
        findViewById<Button>(R.id.selection_cancel).setOnClickListener { exitSelectionMode() }
    }

    // Вход в режим + выбрать первый бабл.
    private fun enterSelectionMode(id: Long, view: android.view.View) {
        selectionMode = true
        findViewById<android.view.View>(R.id.selection_panel).visibility = android.view.View.VISIBLE
        addToSelection(id, view)
    }

    // Переключить выбор бабла (alpha-подсветка, НЕ background — сохраняем форму бабла).
    private fun toggleSelection(id: Long, view: android.view.View) {
        if (selectedMsgIds.contains(id)) {
            selectedMsgIds.remove(id); selectedViews.remove(id); view.alpha = 1.0f
            if (selectedMsgIds.isEmpty()) exitSelectionMode()
        } else addToSelection(id, view)
    }

    private fun addToSelection(id: Long, view: android.view.View) {
        selectedMsgIds.add(id); selectedViews[id] = view; view.alpha = 0.4f
        updateSelectionCount()
    }

    private fun updateSelectionCount() {
        findViewById<TextView>(R.id.selection_count).text = "Выбрано: ${selectedMsgIds.size}"
    }

    private fun exitSelectionMode() {
        selectedViews.values.forEach { it.alpha = 1.0f }   // снять подсветку
        selectionMode = false; selectedMsgIds.clear(); selectedViews.clear()
        findViewById<android.view.View>(R.id.selection_panel).visibility = android.view.View.GONE
    }

    private fun setupGames() {
        findViewById<LinearLayout>(R.id.card_backgammon).setOnClickListener {
            // Кирпич 5а: разделение режимов. Офлайн (локально/бот) НЕ трогает сеть;
            // онлайн идёт через GameManager (труба).
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("\u041d\u0430\u0440\u0434\u044b")
                .setItems(arrayOf(
                    "\u041b\u043e\u043a\u0430\u043b\u044c\u043d\u043e (\u043e\u0444\u043b\u0430\u0439\u043d)",
                    "\u0414\u043b\u0438\u043d\u043d\u044b\u0435 \u2014 \u043f\u0440\u0438\u0433\u043b\u0430\u0441\u0438\u0442\u044c (\u043e\u043d\u043b\u0430\u0439\u043d)",
                    "\u041a\u043e\u0440\u043e\u0442\u043a\u0438\u0435 \u2014 \u043f\u0440\u0438\u0433\u043b\u0430\u0441\u0438\u0442\u044c (\u043e\u043d\u043b\u0430\u0439\u043d)"
                )) { _, which ->
                    when (which) {
                        0 -> startActivity(android.content.Intent(this, GameActivity::class.java))
                        1 -> inviteToNardi(NardiVariant.LONG)
                        2 -> inviteToNardi(NardiVariant.SHORT)
                    }
                }
                .show()
        }
    }

    // Кнопка полного криптоудаления (двойное подтверждение, необратимо)
    private fun setupWipeData() {
        val trigger = findViewById<TextView>(R.id.tv_env_status)
        trigger.setOnLongClickListener {
            // ПЕРВОЕ подтверждение
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.wipe_title))
                .setMessage(getString(R.string.wipe_msg1))
                .setPositiveButton(getString(R.string.wipe_continue)) { _, _ ->
                    // ВТОРОЕ подтверждение
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle(getString(R.string.wipe_confirm_title))
                        .setMessage(getString(R.string.wipe_msg2))
                        .setPositiveButton(getString(R.string.wipe_final)) { _, _ ->
                            wipeAllData()
                        }
                        .setNegativeButton(getString(R.string.btn_cancel), null)
                        .show()
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
            true
        }
    }

    private fun setupClearHistory() {
        findViewById<TextView>(R.id.tv_title).setOnLongClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.clear_history_title))
                .setMessage(getString(R.string.clear_history_msg))
                .setPositiveButton(getString(R.string.btn_clear)) { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { db.messageDao().clearAll() }
                        containerMessages.removeAllViews()
                        addMessage("🗑 История очищена", isOwn = false)
                    }
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
            true
        }
    }

    private fun isScreenSecure(): Boolean {
        val prefs = getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
        return prefs.getBoolean("screen_security", true)  // ВКЛ по умолчанию
    }

    private fun applyScreenSecurity() {
        if (isScreenSecure()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun checkEnvironment() {
        val report = EnvironmentSecurity.analyze(this)
        val statusView = findViewById<TextView>(R.id.tv_env_status)
        val noteView = findViewById<TextView>(R.id.tv_env_note)

        if (report.isClean) {
            statusView.text = getString(R.string.env_clean)
            statusView.setTextColor(0xFF7CFFB0.toInt())
            noteView.visibility = android.view.View.GONE
        } else {
            val problems = mutableListOf<String>()
            if (report.rootDetected) problems.add(getString(R.string.env_root))
            if (report.isEmulator) problems.add(getString(R.string.env_emulator))
            if (report.debuggerAttached) problems.add(getString(R.string.env_debugger))
            statusView.text = problems.joinToString("\n")
            statusView.setTextColor(0xFFFFB84D.toInt())
            noteView.visibility = android.view.View.VISIBLE
        }

        // Проверка целостности подписи APK
        val integrityView = findViewById<TextView>(R.id.tv_integrity_status)
        if (EnvironmentSecurity.isIntegrityOk(this)) {
            integrityView.text = getString(R.string.integrity_ok)
            integrityView.setTextColor(0xFF7CFFB0.toInt())
        } else {
            integrityView.text = getString(R.string.integrity_fail)
            integrityView.setTextColor(0xFFFFB84D.toInt())
        }
    }

    private fun setupMore() {
        val sw = findViewById<android.widget.Switch>(R.id.switch_screen_security)
        sw.isChecked = isScreenSecure()
        sw.setOnCheckedChangeListener { _, checked ->
            if (!checked) {
                // Отключают защиту -> ЧЕСТНЫЙ баннер с риском
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(getString(R.string.screen_warn_title))
                    .setMessage(getString(R.string.screen_warn_msg))
                    .setPositiveButton(getString(R.string.btn_disable)) { _, _ ->
                        saveScreenSecurity(false)
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    .setNegativeButton(getString(R.string.btn_cancel)) { _, _ ->
                        sw.isChecked = true  // откатываем тумблер обратно
                    }
                    .setOnCancelListener {
                        sw.isChecked = true
                    }
                    .show()
            } else {
                saveScreenSecurity(true)
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        // Тумблер блокировки приложения
        val swLock = findViewById<android.widget.Switch>(R.id.switch_app_lock)
        val prefs = getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
        swLock.isChecked = prefs.getBoolean("app_lock_enabled", false)
        swLock.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                // Проверяем, есть ли на устройстве биометрия/PIN
                val bm = BiometricManager.from(this)
                val can = bm.canAuthenticate(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
                if (can == BiometricManager.BIOMETRIC_SUCCESS) {
                    prefs.edit().putBoolean("app_lock_enabled", true).apply()
                } else {
                    // нет биометрии/PIN — нечем блокировать, откатываем
                    swLock.isChecked = false
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle(getString(R.string.app_lock_no_auth_title))
                        .setMessage(getString(R.string.app_lock_no_auth_msg))
                        .setPositiveButton(getString(R.string.btn_cancel), null)
                        .show()
                }
            } else {
                prefs.edit().putBoolean("app_lock_enabled", false).apply()
            }
        }
        setupNotifToggles()
    }

    // L1 Кирпич 5: тумблеры звук/вибрация. Паттерн как у app_lock: читаем флаг ->
    // isChecked, слушатель -> сохраняем. Дефолты совпадают с soundEnabled/vibrationEnabled.
    private fun setupNotifToggles() {
        val prefs = getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
        val swSound = findViewById<android.widget.Switch>(R.id.switch_notif_sound)
        swSound.isChecked = prefs.getBoolean("notif_sound", false)
        swSound.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("notif_sound", checked).apply()
        }
        val swVib = findViewById<android.widget.Switch>(R.id.switch_notif_vibration)
        swVib.isChecked = prefs.getBoolean("notif_vibration", true)
        swVib.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("notif_vibration", checked).apply()
        }
        val swDis = findViewById<android.widget.Switch>(R.id.switch_disappearing)
        swDis.isChecked = prefs.getBoolean("disappearing_24h", false)
        swDis.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("disappearing_24h", checked).apply()
            if (checked) purgeExpiredNow()
        }
        if (swDis.isChecked) purgeExpiredNow()
    }

    private fun purgeExpiredNow() {
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { com.libcryptsafe.util.DisappearingPurge.run(applicationContext) }
            if (n > 0) loadHistory()
        }
    }

    private fun saveScreenSecurity(value: Boolean) {
        getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
            .edit().putBoolean("screen_security", value).apply()
    }

    private fun updateNetworkPanel() {
        findViewById<TextView>(R.id.net_transport).text =
            getString(R.string.net_transport)
        findViewById<TextView>(R.id.net_status).text =
            getString(R.string.net_status, if (isConnected) getString(R.string.net_status_on) else getString(R.string.net_status_off))
        // E2EE: не вечное «активно», а число установленных X3DH-сессий (0 — честное «нет»). №38: X3DH по контактам
        val e2eeView = findViewById<TextView>(R.id.net_e2ee)
        lifecycleScope.launch(Dispatchers.IO) {
            val n = db.sessionDao().count()
            withContext(Dispatchers.Main) {
                e2eeView.text = getString(R.string.net_e2ee,
                    if (n > 0) getString(R.string.e2ee_on, n) else getString(R.string.e2ee_none))
            }
        }
        findViewById<TextView>(R.id.net_cipher).text =
            getString(R.string.net_cipher)
        findViewById<TextView>(R.id.net_fingerprint).text =
            getString(R.string.net_fingerprint, CryptoManager.getFingerprint().take(16))
        findViewById<TextView>(R.id.net_server).text =
            getString(R.string.net_server, SERVER_URL)
        findViewById<TextView>(R.id.net_reconnects).text =
            getString(R.string.net_reconnects, reconnectAttempts)
    }

    private fun handleDecrypted(peerId: String, raw: String) {
        try {
            val j = JSONObject(raw)
            val v = j.optInt("v", 0)
            when {
                v >= 2 -> {
                    // будущий протокол: не падаем, просим обновиться
                    SafeLogger.w("PROTO") { "unknown version v=$v — update required" }
                    addMessage(getString(R.string.update_required), isOwn = false)
                    return
                }
                v == 1 -> {
                    // Игровая труба: зашифрованное игровое событие роутится в игру, НЕ в чат.
                    // Relay видит только CHAT_ENCRYPTED — игра неотличима от сообщения.
                    val type = j.optString("type", "")
                    if (type.startsWith("GAME_")) {
                        gameManager.handleGameEvent(peerId, j)
                        return
                    }
                    // === МАЯК МЕДИА (Этап 2, коммит 2) — единственное касание живой логики ===
                    // Перехват ТОЛЬКО media_*: onIncoming вернёт true, если это медиа (обработал),
                    // false — если нет (падаем дальше к ack/чату как раньше). try/catch = fail-safe:
                    // баг в медиа-парсинге НЕ уронит чат (лог + течём дальше). Для не-медиа ветка
                    // вообще не входит -> поведение чата/каналов/ack ИДЕНТИЧНО прежнему.
                    if (type.startsWith("media_")) {
                        try {
                            mediaAckPeer = peerId
                            if (mediaController.onIncoming(raw)) return
                        } catch (e: Exception) {
                            SafeLogger.e("MEDIA_RECV") { "media fail (chat не тронут): ${e.message}" }
                        } finally {
                            mediaAckPeer = null
                        }
                    }
                    val ack = j.optString("a", "")
                    if (ack.isNotEmpty()) { markDelivered(peerId, ack); return }
                    val n = j.optString("n", "")
                    if (n.isNotEmpty()) {
                        // ANTI-REPLAY (время): старше окна -> отвергаем. Нет ts — старый формат, полагаемся на nonce.
                        val ts = j.optLong("ts", 0L)
                        if (ts > 0 && System.currentTimeMillis() - ts > com.libcryptsafe.util.ReplayWindow.MAX_AGE_MS) {
                            SafeLogger.i("REPLAY") { "stale chat ts from $peerId — отклонено" }; return
                        }
                        // ANTI-REPLAY: повтор пакета (тот же n) -> не показываем второй раз.
                        // ACK шлём ВСЕГДА: первый мог потеряться, иначе отправитель повторяет вечно.
                        // №45b: незнакомцу ACK НЕ шлём (квитанция выдаёт, что мы в сети), текст — с лимитом.
                        inChat.submit {
                            val fresh = db.seenNonceDao().markSeen(peerId, n)
                            val contact = isContactIo(peerId)
                            val stored = if (contact) 0 else db.messageDao().countFromStranger(peerId)
                            val verdict = StrangerPolicy.chat(contact, fresh, stored)
                            withContext(Dispatchers.Main) {
                                if (verdict.store) handleIncoming(j.optString("t", ""), peerId, notify = shouldNotify(contact), fromStranger = !contact)
                                else if (fresh) SafeLogger.i("STRANGER") { "незнакомец …${peerId.takeLast(4)}: лимит хранения — не сохранено" }
                                else SafeLogger.i("REPLAY") { "dup chat nonce from $peerId — скрыто" }
                                if (verdict.ack) sendAck(peerId, n)
                            }
                        }
                        return
                    }
                    return
                }
                // v == 0 -> не наш новый протокол: откат ниже
            }
        } catch (_: Exception) { /* fallback below */ }
        deliverIncoming(raw, peerId)
    }

    // №45b: свой контакт? (с фонового потока; кэш ContactSet общий с MessengerService)
    private fun isContactIo(peerId: String): Boolean =
        ContactSet.isContact(peerId) { db.contactDao().allIdsBlocking() }

    // №45b: уведомлять ли — незнакомцы не чаще раза в 10 мин на всех сразу.
    private fun shouldNotify(contact: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val ok = StrangerPolicy.notify(contact, true, StrangerPolicy.lastStrangerNotifyAt, now)
        if (ok && !contact) StrangerPolicy.lastStrangerNotifyAt = now
        return ok
    }

    // №45b: входящее без nonce (первое сообщение X3DH, старый текстовый формат) — тот же лимит незнакомца.
    private fun deliverIncoming(raw: String, peerId: String) {
        inChat.submit {   // по порядку с остальными входящими
            val contact = isContactIo(peerId)
            val stored = if (contact) 0 else db.messageDao().countFromStranger(peerId)
            val verdict = StrangerPolicy.chat(contact, fresh = true, storedFromPeer = stored)
            withContext(Dispatchers.Main) {
                if (verdict.store) handleIncoming(raw, peerId, notify = shouldNotify(contact), fromStranger = !contact)
                else SafeLogger.i("STRANGER") { "незнакомец …${peerId.takeLast(4)}: лимит хранения — не сохранено" }
            }
        }
    }

    // ACK: статус пишется В БД по (собеседник, nonce) — работает и после перезапуска отправителя.
    // Чужой собеседник не может «подтвердить» не своё сообщение (peerId в условии).
    private fun markDelivered(peerId: String, nonce: String) {
        val tv = nonceToViewMap.remove(nonce)
        nonceToIdMap.remove(nonce)
        tv?.let { it.text = bubbleText(it.text.toString(), true, "DELIVERED") }
        com.libcryptsafe.util.DbSerial.submit {
            val rows = db.messageDao().markDeliveredByNonce(peerId, nonce)
            SafeLogger.d("ACK") { "delivered nonce=${nonce.take(8)} rows=$rows" }
            // открыт этот чат, но пузырь нарисован из истории (после перезапуска) -> перерисовать
            if (rows > 0 && tv == null && peerId == currentPeerId) withContext(Dispatchers.Main) { loadHistory() }
        }
    }

    private fun sendAck(targetId: String, nonce: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val body = JSONObject().apply { put("v", 1); put("a", nonce) }.toString()
            val pkt = SessionManager.encryptMessage(this@MainActivity, targetId, body) ?: return@launch
            val payloadB64 = Base64.encodeToString(
                pkt.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val envelope = JSONObject().apply {
                put("type", "msg"); put("to", targetId); put("payload", payloadB64)
            }.toString()
            networkManager?.sendJson(envelope)
            SafeLogger.d("ACK") { "sent -> $targetId nonce=${nonce.take(8)}" }
        }
    }

    // L1 Кирпич 2: сигнал о входящем сообщении чата. БЕЗ текста и имени —
    // только "Новое сообщение" (имя контакта локально, не отдаём системе).
    // Канал messages_channel уже задаёт звук/вибрацию/VISIBILITY_SECRET.
    // Короткий тактильный тычок (foreground): пользователь в приложении, шумный
    // баннер не нужен, но лёгкий сигнал полезен (мог скроллить/печатать).
    // L1 Кирпич 5: флаги уведомлений. По умолчанию звук ВЫКЛ (Privacy by Design —
    // приложение стартует тихо, не выдаёт звонком), вибрация ВКЛ.
    private fun soundEnabled(): Boolean =
        getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
            .getBoolean("notif_sound", false)
    private fun vibrationEnabled(): Boolean =
        getSharedPreferences("libcryptsafe_secure_prefs", MODE_PRIVATE)
            .getBoolean("notif_vibration", true)

    private fun hapticNudge() {
        if (!vibrationEnabled()) return
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(android.content.Context.VIBRATOR_MANAGER_SERVICE)
                as android.os.VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(android.content.Context.VIBRATOR_SERVICE) as android.os.Vibrator
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vib.vibrate(android.os.VibrationEffect.createOneShot(50,
                android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION") vib.vibrate(50)
        }
    }

    private fun notifyIncoming() {
        // Кирпич 4: приложение видно -> тихий тактильный тычок, без баннера/звука.
        if (isAppForeground) { hapticNudge(); return }
        com.libcryptsafe.util.IncomingNotifier.post(this)
    }

    private fun handleIncoming(raw: String, senderPeerId: String, notify: Boolean = true, fromStranger: Boolean = false) {
        // Сохраняем по ИСТОЧНИКУ (senderPeerId), не по открытому чату. Раньше
        // addMessage дефолтил peerId=currentPeerId -> сообщение от Боба, пришедшее
        // при открытом чате Алисы, садилось под Алису и "пропадало" при рестарте.
        val safePeer = if (senderPeerId.isNotEmpty() && senderPeerId != "UNKNOWN")
            senderPeerId else currentPeerId
        val json = try {
            org.json.JSONObject(raw)
        } catch (e: Exception) {
            // не JSON => старый формат, чистый текст чата
            addMessage(raw, isOwn = false, persist = true, peerId = safePeer, fromStranger = fromStranger)
            if (notify) notifyIncoming()
            return
        }
        // нет версии => старый формат (на всякий случай)
        if (!json.has("v")) {
            addMessage(raw, isOwn = false, persist = true, peerId = safePeer)
            return
        }
        // Безопасность: whitelist известных типов
        when (json.optString("type")) {
            "CHAT" -> {
                val text = json.optString("text", "")
                addMessage(text, isOwn = false, persist = true, peerId = safePeer, fromStranger = fromStranger)
                if (notify) notifyIncoming()
            }
            else -> {
                // неизвестный тип => игнор (не падаем, не доверяем сети)
            }
        }
    }

    // Блок 3: единый узел отправки. Клик по контакту ставит currentPeerId,
    // поле ввода зовёт sendToPeer(currentPeerId, text) — команда /to больше не нужна.
    // Нарды Кирпич 2: отправка игрового события через ТОТ ЖЕ шифр-туннель, что и чат,
    // но БЕЗ чат-обёртки (n/t) и БЕЗ addMessage — game-JSON шифруется как есть.
    // gameJson уже содержит {v:1, type:"GAME_...", gameId, seq, ...} на верхнем уровне,
    // чтобы труба в handleDecrypted увидела type сразу после расшифровки.
    /** Зашифровать и отправить ОДИН конверт СИНХРОННО (в текущей корутине, без
     *  своего launch). Одна точка правды на «сессия -> шифр -> msg-envelope ->
     *  sendJson». sendJson синхронный (OkHttp send() c внутренней FIFO), поэтому
     *  ПОСЛЕДОВАТЕЛЬНЫЕ вызовы из ОДНОЙ корутины сохраняют порядок на проводе —
     *  это и чинит гонку init/chunk/done в медиа. */
    private suspend fun sendGameEnvelopeSync(targetId: String, gameJson: String, tag: String? = null) {
        val session = db.sessionDao().getSession(targetId)
        if (session == null) {
            SafeLogger.w("GAME_SEND") { "\u043d\u0435\u0442 \u0441\u0435\u0441\u0441\u0438\u0438 \u0441 $targetId" }
            return
        }
        val pkt = SessionManager.encryptMessage(this@MainActivity, targetId, gameJson)
        if (pkt != null) {
            val payloadB64 = Base64.encodeToString(
                pkt.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val envelope = JSONObject().apply {
                put("type", "msg"); put("to", targetId); put("payload", payloadB64)
            }.toString()
            networkManager?.sendJson(envelope, tag)
            SafeLogger.i("GAME_SEND") { "\u0438\u0433\u0440\u043e\u0432\u043e\u0435 \u0441\u043e\u0431\u044b\u0442\u0438\u0435 -> $targetId" }
        }
    }

    /** Игровое событие: обёртка над sendGameEnvelopeSync в своей корутине.
     *  Поведение для игр не меняется (одно событие = одна корутина). */
    fun sendGameEvent(targetId: String, gameJson: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            sendGameEnvelopeSync(targetId, gameJson)
        }
    }

    // МЕДИА-ОТПРАВКА (Этап 2, пока зовётся только из теста Этапа 3).
    // Готовит конверты через mediaController.buildTransfer и шлёт КАЖДЫЙ через
    // существующий sendGameEvent (та же проверенная труба, что игровые события:
    // сессионное шифрование -> CHAT_ENCRYPTED -> msg). ephKey генерит контроллер.
    //
    // !!! МАЯК BACKPRESSURE (НЕ решено — отдельный кирпич Этапа 2.5): sendGameEvent
    // сам делает lifecycleScope.launch, поэтому N конвертов вылетают N корутинами
    // ПОЧТИ ОДНОВРЕМЕННО. На БОЛЬШОМ файле (десятки чанков) это может переполнить
    // буфер сокета и/или прийти НЕ ПО ПОРЯДКУ. TransferManager на приёме собирает
    // неупорядоченно (это ок), но сокет может захлебнуться. Пока ТЕСТИРУЕМ ТОЛЬКО
    // МАЛЫЙ файл (<=3 чанка ~120KB). Реальные фото — после кирпича backpressure
    // (последовательная отправка + пауза при переполнении bufferedAmount).
    private fun sendMedia(targetId: String, kind: com.libcryptsafe.media.MediaKind, bytes: ByteArray, label: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val ephKey = mediaController.newEphemeralKeyForSend()   // 32B, живёт один файл
            val envelopes = mediaController.buildTransfer(kind, bytes, ephKey)
            // ✓✓ для медиа: пузырь с маркером media:<transferId>; ACK получателя найдёт его через nonceToViewMap.
            val ackNonce = com.libcryptsafe.media.MediaAck.transferIdOf(envelopes.first())
                ?.let { com.libcryptsafe.media.MediaAck.nonce(it) }
            runOnUiThread { addMessage(label, isOwn = true, peerId = targetId, nonce = ackNonce, status = if (ackNonce != null) "PENDING" else "NONE") }
            SafeLogger.i("MEDIA_SEND") { "готовим ${envelopes.size} конвертов -> $targetId" }
            if (envelopes.size > 5) SafeLogger.w("MEDIA_SEND") { "ВНИМАНИЕ: ${envelopes.size} конвертов залпом — backpressure не решён, риск на большом файле" }
            // ПОСЛЕДОВАТЕЛЬНО в ЭТОЙ корутине (не sendGameEvent — тот плодит
            // корутину на конверт -> гонка init/chunk/done, DONE обгонял чанки).
            // sendJson синхронный (OkHttp FIFO), поэтому порядок держится. delay(15)
            // -> страховка от переупорядочивания на relay при близких send().
            // BACKPRESSURE: не шлём вслепую (delay было фиксированным -> буфер сокета
            // рос до 690КБ на 20 чанках -> сокет рвался). Ждём, пока queueSize упадёт
            // ниже порога, ПОТОМ шлём следующий. Подстраиваемся под скорость сети.
            // BACKPRESSURE + ТЕМП: держим буфер МАЛЫМ (30КБ = меньше одного чанка ->
            // ждём почти полной разгрузки перед каждым) + пауза 80мс после отправки,
            // чтобы relay успевал форвардить и НЕ дропал (потеря 8/21 = relay захлёб).
            val QUEUE_LIMIT = 30 * 1024L
            for ((i, env) in envelopes.withIndex()) {
                var waited = 0
                while ((networkManager?.wsQueueSize() ?: 0L) > QUEUE_LIMIT && waited < 400) {
                    kotlinx.coroutines.delay(50); waited++
                }
                sendGameEnvelopeSync(targetId, env, ackNonce)
                kotlinx.coroutines.delay(80)   // дать relay форвотнуть, не заливать
                SafeLogger.i("MEDIA_SEND") { "chunk $i/${envelopes.size} sent, queue=${networkManager?.wsQueueSize() ?: -1}" }
            }
            SafeLogger.i("MEDIA_SEND") { "все конверты отправлены ПО ПОРЯДКУ -> $targetId" }
        }
    }

    private fun sendToPeer(targetId: String, plaintext: String) {
        // Статусы доставки: случайный непрозрачный маркер сообщения.
        // НЕ локальный id БД (тот глобальный счётчик — выдал бы собеседнику
        // общее число сообщений). Живёт только внутри шифра.
        val msgNonce = java.util.UUID.randomUUID().toString()
        addMessage(plaintext, isOwn = true, persist = true, peerId = targetId, nonce = msgNonce, status = "PENDING")
        currentPeerId = targetId
        saveLastPeerId(targetId)
        lifecycleScope.launch(Dispatchers.IO) {
            val session = db.sessionDao().getSession(targetId)
            if (session != null) {
                // сессия есть -> CHAT_ENCRYPTED на Kenc (Блок 2)
                val inner = JSONObject().apply {
                    put("v", 1)
                    put("n", msgNonce)
                    put("t", plaintext)
                    put("ts", System.currentTimeMillis())   // анти-replay: внутри шифра, подделать нельзя
                }.toString()
                val pkt = SessionManager.encryptMessage(this@MainActivity, targetId, inner)
                if (pkt != null) {
                    val payloadB64 = Base64.encodeToString(
                        pkt.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    val envelope = JSONObject().apply {
                        put("type", "msg"); put("to", targetId); put("payload", payloadB64)
                    }.toString()
                    networkManager?.sendJson(envelope, msgNonce, persist = true)   // №63а: текст переживает перезапуск
                    SafeLogger.d("X3DH_SEND") { "CHAT_ENCRYPTED -> $targetId" }
                } else {
                    runOnUiThread { addMessage("ошибка шифрования", isOwn = false) }
                }
            } else {
                // сессии нет -> X3DH: очередь + запрос prekeys
                // запрос уже в пути -> его ответ заберёт и это сообщение (раньше: новый запрос и затирание предыдущего)
                if (networkManager?.stashPending(targetId, plaintext, msgNonce) != true) return@launch
                val req = JSONObject().apply {
                    put("type", "prekeys_request"); put("targetId", targetId)
                }.toString()
                networkManager?.sendJson(req)
                SafeLogger.d("X3DH_SEND") { "prekeys_request -> $targetId" }
            }
        }
    }

    private fun sendMessage(text: String) {
        // ВРЕМЕННО: /reset — очистить X3DH-сессии (для теста)
        if (text.trim() == "/reset") {
            lifecycleScope.launch(Dispatchers.IO) {
                val n = db.sessionDao().count()
                db.sessionDao().deleteAll()
                runOnUiThread { addMessage("сессии очищены (было $n)", isOwn = false) }
            }
            return
        }
        // X3DH: "/to <peerId> <текст>" -> первое зашифрованное сообщение
        if (text.startsWith("/to ")) {
            val parts = text.substringAfter("/to ").split(" ", limit = 2)
            if (parts.size < 2 || parts[0].isBlank()) {
                addMessage("формат: /to <peerId> <текст>", isOwn = false); return
            }
            val targetId = parts[0].trim()
            val plaintext = parts[1]
            sendToPeer(targetId, plaintext)
            return
        }
        // Блок 3: обычная отправка идёт по выбранному контакту (currentPeerId).
        // Команда /to больше не нужна — клик по контакту задаёт собеседника.
        if (currentPeerId == "UNKNOWN" || currentPeerId.isEmpty()) {
            addMessage("Выберите контакт (вкладка Контакты)", isOwn = false)
            return
        }
        sendToPeer(currentPeerId, text)
    }

    // К4: упаковка зашифрованного контента в адресный конверт {type,to,payload}.
    // to = текущий собеседник (currentPeerId). Relay доставит только ему.
    private fun sendEnvelope(plainWrapper: String) {
        val encrypted = CryptoManager.encrypt(plainWrapper.toByteArray(Charsets.UTF_8)) ?: return
        val payloadB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        val envelope = JSONObject().apply {
            put("type", "msg")
            put("to", currentPeerId)
            put("payload", payloadB64)
        }.toString()
        networkManager?.sendJson(envelope)
    }

    // Отправка игрового события (ход/игровой чат) в той же E2EE-обёртке
    private fun sendGameEvent(type: String, gameId: String, payload: String) {
        val wrapper = JSONObject().apply {
            put("v", 1)
            put("type", type)        // GAME_MOVE / GAME_CHAT
            put("gameId", gameId)
            put("payload", payload)
        }.toString()
        sendEnvelope(wrapper)
    }

    // Единый рендер пузыря: только СВОИ сообщения получают галочки статуса.
    // PENDING (часы) -> SENT (одна галочка: релей принял, relay_rcvd) -> DELIVERED (две: E2E-ACK).
    // NONE — без значка. Логика и снятие прежнего значка — util/StatusMark (тест StatusMarkTest).
    private fun bubbleText(text: String, isOwn: Boolean, status: String): String {
        return com.libcryptsafe.util.StatusMark.render(text, isOwn, status)
    }

    private fun addMessage(text: String, isOwn: Boolean, persist: Boolean = false, peerId: String = currentPeerId, nonce: String? = null, status: String = "NONE", msgId: Long = -1L, fromStranger: Boolean = false) {
        // ФАНТОМНЫЕ СООБЩЕНИЯ: рисуем в ленту ТОЛЬКО если peerId == открытый чат.
        if (peerId != currentPeerId) {
            // не в открытом чате — но сохранить в БД всё равно (без отрисовки).
            if (persist) com.libcryptsafe.util.DbSerial.submit {
                val newId = db.messageDao().insert(MessageEntity(peerId = peerId, text = text, isOwn = isOwn, nonce = nonce, fromStranger = fromStranger, status = status))
                if (nonce != null) nonceToIdMap[nonce] = newId
            }
            return
        }
        val tv = TextView(this).apply {
            this.text = bubbleText(text, isOwn, status)
            textSize  = 15f
            setPadding(28, 18, 28, 18)
            setBackgroundResource(if (isOwn) R.drawable.bubble_mine else R.drawable.bubble_other)
            setTextColor(if (isOwn) 0xFFCFFFE0.toInt() else 0xFFD5DCE4.toInt())
            if (msgId > 0) tag = msgId   // история: id известен сразу
            setOnLongClickListener { v ->
                val id = v.tag as? Long
                if (id != null) {
                    if (selectionMode) toggleSelection(id, v) else enterSelectionMode(id, v)
                }
                true
            }
            setOnClickListener { v ->
                val id = v.tag as? Long
                if (selectionMode && id != null) toggleSelection(id, v)   // в режиме тап = выбор
                // вне режима тап по тексту ничего не делает (как было)
            }
        }
        // insert ПОСЛЕ создания tv -> проставляем tag ЭТОМУ tv напрямую (по ссылке),
        // работает для входящих И исходящих (у входящих нет nonce, но tv есть).
        if (persist) com.libcryptsafe.util.DbSerial.submit {
            val newId = db.messageDao().insert(MessageEntity(peerId = peerId, text = text, isOwn = isOwn, nonce = nonce, fromStranger = fromStranger, status = status))
            if (nonce != null) nonceToIdMap[nonce] = newId
            runOnUiThread { tv.tag = newId }   // tag тому самому tv, без nonce
        }
        if (nonce != null) nonceToViewMap[nonce] = tv
        addBubbleView(tv, isOwn)
    }

    /** Единая укладка бабла в ленту: те же LayoutParams (gravity/поля 80) для
     *  ЛЮБОГО View — TextView и ImageView ложатся идентично по построению, одна
     *  точка правды на геометрию бабла. */
    private fun addBubbleView(view: android.view.View, isOwn: Boolean) {
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity      = if (isOwn) Gravity.END else Gravity.START
            bottomMargin = 8
            marginStart  = if (isOwn) 80 else 0
            marginEnd    = if (isOwn) 0 else 80
        }
        containerMessages.addView(view, params)
        scrollMessages.post { scrollMessages.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    // Загружает переписку ТЕКУЩЕГО диалога (currentPeerId), не всё подряд.
    private fun loadHistory() {
        // диалог ещё не выбран -> показываем пусто
        if (currentPeerId == "UNKNOWN" || currentPeerId.isEmpty()) {
            containerMessages.removeAllViews()
            return
        }
        val peer = currentPeerId
        lifecycleScope.launch {
            // №63в: пока читали БД, могло прийти новое — перечитываем, иначе очистка ниже сотрёт его пузырь.
            var history: List<MessageEntity>
            do {
                val seq = storedSeq
                history = withContext(Dispatchers.IO) { db.messageDao().getMessagesForPeerOnce(peer) }
            } while (seq != storedSeq)
            nonceToViewMap.clear()
            containerMessages.removeAllViews()   // очистить перед загрузкой диалога
            for (m in history) {
                // №63г: nonce обязателен — по нему ✓ и ✓✓ находят пузырь; без него после перезапуска часы висели до переоткрытия.
                addMessage(m.text, m.isOwn, persist = false, peerId = peer, nonce = if (m.isOwn) m.nonce else null, status = m.status, msgId = m.id)
            }
            // МИНИ-S3: показать сохранённые в сейф фото этого диалога (PRIVATE).
            // Расшифровываем storage-ключом и рисуем ImageView в ленте. Эфемерные
            // (несохранённые) сюда не попадают — их в БД нет (DEFAULT-состояние).
            val savedMedia = withContext(Dispatchers.IO) { db.mediaDao().getByPeer(peer) }
            for (mm in savedMedia) {
                val plain = mediaController.decryptForVault(mm.storageKey, mm.encryptedBlob)
                if (plain == null) continue   // ключ затёрт (shred) или порча -> пропускаем
                val bmp = try { android.graphics.BitmapFactory.decodeByteArray(plain, 0, plain.size) }
                          catch (e: Exception) { null } ?: continue
                val iv = android.widget.ImageView(this@MainActivity).apply {
                    setImageBitmap(bmp)
                    adjustViewBounds = true
                    maxWidth = (resources.displayMetrics.widthPixels * 0.8).toInt()
                    setPadding(8, 8, 8, 8)
                    setBackgroundResource(R.drawable.bubble_other)
                }
                attachMediaDelete(iv)
                addBubbleView(iv, isOwn = false)
            }
        }
    }


    override fun onResume() {
        cleanupExports()   // S4-A: затереть временный файл после возврата (WhatsApp дочитал)
        super.onResume()
        isAppForeground = true
        intentionallyClosed = false
        if (!isConnected) {
            networkManager?.connect()
        }
        startChannelPolling()
    }
    override fun onPause() {
        super.onPause()
        isAppForeground = false
        stopChannelPolling()
    }

    override fun onDestroy() {
        super.onDestroy()
        intentionallyClosed = true
        reconnectHandler.removeCallbacksAndMessages(null)
        // B: сокет живёт в сервисе — Activity только отписывается.
        messengerService?.unregisterActivity()
        try { unbindService(svcConnection) } catch (_: Exception) {}
        networkManager = null
        // НЕ выключать пул: client общий (PinnedHttp) и живёт дольше Activity.
        // shutdown здесь убивал клиент навсегда -> 'executor rejected' при реконнекте.
    }
}
