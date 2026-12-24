package com.libcryptsafe

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * №55, сторона приложения: релей до входа отбрасывает всё, кроме auth и публикации ключей.
 * Значит, сообщения и запросы ключей уходят только ПОСЛЕ auth_ok — и ни одно не теряется.
 * Сокет подставной: в сеть тест не выходит.
 */
@RunWith(AndroidJUnit4::class)
class SendAfterAuthTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val peer = "TEST-0000-0000-0055"

    private class FakeSocket : WebSocket {
        val sent: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        override fun request(): Request = Request.Builder().url("https://fake.invalid/").build()
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean { sent.add(text); return true }
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() {}
    }
    private class FakeClient : OkHttpClient() {
        val sockets = ArrayList<FakeSocket>()
        lateinit var listener: WebSocketListener
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            return FakeSocket().also { sockets.add(it) }
        }
    }
    private object Silent : MessengerEventHandler {
        override fun onStatusChanged(connected: Boolean, reconnects: Int) {}
        override fun onHandshakeDone(fingerprint: String) {}
        override fun onSystemMessage(text: String) {}
        override fun onPeerIdResolved(peerId: String) {}
        override fun onChatReceived(peerId: String, rawDecrypted: String) {}
        override fun onInitialHandshakeReceived(peerId: String, content: String) {}
        override fun onChannelPosts(channelId: String, posts: List<IncomingPost>) {}
    }

    private fun msg(cid: String) = JSONObject().put("type", "msg").put("to", peer).put("payload", "eA==").put("cid", cid).toString()
    private fun request() = JSONObject().put("type", "prekeys_request").put("targetId", peer).toString()
    private fun opened(s: FakeSocket) = Response.Builder().request(s.request())
        .protocol(Protocol.HTTP_1_1).code(101).message("ok").build()

    /** Что ушло в сокет из НАШИХ кадров (по адресату теста). */
    private fun ours(s: FakeSocket): List<String> = synchronized(s.sent) { s.sent.toList() }.map { JSONObject(it) }
        .filter { it.optString("to") == peer || it.optString("targetId") == peer }
        .map { if (it.getString("type") == "msg") it.getString("cid") else it.getString("type") }.sorted()

    private fun run(body: (NetworkManager, FakeClient) -> Unit) {
        val c = FakeClient()
        val nm = NetworkManager("https://fake.invalid/", c, "TEST-0000-0000-0001", null, ctx, Silent)
        try { body(nm, c) } finally { nm.disconnect() }
    }

    @Test fun nothing_before_auth_everything_after() = run { nm, c ->
        nm.sendJson(msg("offline1")); nm.sendJson(request())       // накопилось без сети
        nm.connect()
        val s = c.sockets.last()
        c.listener.onOpen(s, opened(s))
        nm.sendJson(msg("early2"))                                  // нажали «отправить» между подключением и входом
        assertEquals("ушло ДО входа, новый релей это выбросит", emptyList<String>(), ours(s))
        c.listener.onMessage(s, "{\"type\":\"auth_ok\"}")
        assertEquals("после входа", listOf("early2", "offline1", "prekeys_request"), ours(s))
        nm.sendJson(msg("live3"))
        assertEquals("обычная отправка", listOf("early2", "live3", "offline1", "prekeys_request"), ours(s))
    }

    @Test fun reconnect_waits_for_new_auth() = run { nm, c ->
        nm.connect(); val a = c.sockets.last()
        c.listener.onOpen(a, opened(a)); c.listener.onMessage(a, "{\"type\":\"auth_ok\"}")
        c.listener.onClosed(a, 1006, "обрыв")
        nm.sendJson(msg("gap4"))
        nm.connect(); val b = c.sockets.last()
        c.listener.onOpen(b, opened(b))
        assertEquals("вход со старого соединения не действует на новом", emptyList<String>(), ours(b))
        c.listener.onMessage(b, "{\"type\":\"auth_ok\"}")
        assertEquals(listOf("gap4"), ours(b))
    }
}
