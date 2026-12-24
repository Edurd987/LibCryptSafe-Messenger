package com.libcryptsafe

// L2 Кирпич 2b: связь NetworkManager -> получатель событий.
// MainActivity реализует и рисует UI; в 2c сервис реализует и пишет в БД.
// NetworkManager НЕ знает про View/Context отрисовки — только про эти события.
interface MessengerEventHandler {
    fun onStatusChanged(connected: Boolean, reconnects: Int)
    fun onHandshakeDone(fingerprint: String)
    fun onSystemMessage(text: String)
    fun onPeerIdResolved(peerId: String)
    fun onChatReceived(peerId: String, rawDecrypted: String)
    fun onInitialHandshakeReceived(peerId: String, content: String)
    fun onChannelPosts(channelId: String, posts: List<IncomingPost>)
    // Релей принял исходящее (relay_rcvd). peerId — адресат, tag — nonce сообщения.
    fun onRelayAccepted(peerId: String, tag: String) {}
    // №63в: входящий текст УЖЕ в БД (msgId). Экрану — только нарисовать.
    fun onTextStored(peerId: String, msgId: Long, text: String, contact: Boolean) {}
    // №63в (7б): как записать текст первого сообщения. null — не чат v1, идёт прежним путём.
    fun planText(peerId: String, content: String): TextPlan? = null
}

// store — запись в БД (может идти внутри чужой транзакции); after — экран и ✓✓, только ПОСЛЕ её фиксации.
class TextPlan(val store: suspend () -> Unit, val after: () -> Unit)

// Ключи системных сообщений (строковые ресурсы разрешает получатель — у него Context UI)
object SysMsg {
    const val CONNECTED = "@connected"
    const val DECRYPT_ERROR = "@decrypt_error"
}

// Пост канала, пришедший с relay (для проверки подписи + сохранения).
data class IncomingPost(val seq: Long, val ts: Long, val content: String, val sig: ByteArray)
