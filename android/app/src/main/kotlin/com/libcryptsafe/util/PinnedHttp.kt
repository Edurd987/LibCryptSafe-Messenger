package com.libcryptsafe.util

import java.util.concurrent.TimeUnit

/**
 * ЕДИНЫЙ OkHttp-клиент с certificate pinning для Activity и MessengerService.
 * Одна точка правды: при ротации сертификата пины меняются ТОЛЬКО здесь.
 * Защита от MITM даже при компрометации CA (гос-во выдаёт свой корневой сертификат).
 */
// Малый буфер отправки сокета ОС. Иначе ~500КБ медиа уходят в буфер ОС: backpressure
// (очередь OkHttp) их не видит, а ping/pong встают за ними -> на медленном канале (VPN)
// пульс считает соединение мёртвым и рвёт его посреди медиа. С 64КБ backpressure
// подстраивает темп под канал, а служебные кадры ждут не дольше нескольких секунд.
private class SmallSendBufferSocketFactory : javax.net.SocketFactory() {
    private val d = javax.net.SocketFactory.getDefault()
    private fun tune(s: java.net.Socket): java.net.Socket { try { s.sendBufferSize = 64 * 1024 } catch (_: Exception) {}; return s }
    override fun createSocket(): java.net.Socket = tune(d.createSocket())
    override fun createSocket(h: String, p: Int): java.net.Socket = tune(d.createSocket(h, p))
    override fun createSocket(h: String, p: Int, la: java.net.InetAddress, lp: Int): java.net.Socket = tune(d.createSocket(h, p, la, lp))
    override fun createSocket(h: java.net.InetAddress, p: Int): java.net.Socket = tune(d.createSocket(h, p))
    override fun createSocket(h: java.net.InetAddress, p: Int, la: java.net.InetAddress, lp: Int): java.net.Socket = tune(d.createSocket(h, p, la, lp))
}

// DNS релея — util/TimedFallbackDns (№42): системный DNS не дольше 4 с, запасной IP всегда в списке адресов.

object PinnedHttp {
    private val pinner = okhttp3.CertificatePinner.Builder()
        // ISRG Root YE — основной: покрывает YE1, YE2, YE3
        .add("cryptsafe-relay.duckdns.org", "sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=")
        // Промежуточные Root YE. LE чередует YE1/YE2 (13.12.2026 сменил YE1 -> YE2), YE3 — резерв без предупреждения
        .add("cryptsafe-relay.duckdns.org", "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=")  // YE1
        .add("cryptsafe-relay.duckdns.org", "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y=")  // YE2
        .add("cryptsafe-relay.duckdns.org", "sha256/ppiiCCS+BOR6GjPE+kiHMb6SAR8jox6QDiyibJwqz84=")  // YE3
        // ISRG Root X2 — страховка: если LE вернёт ECDSA-выпуск через старую иерархию (E7..)
        .add("cryptsafe-relay.duckdns.org", "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=")
        // leaf НЕ пиним: новый ключ при каждом продлении = мина (30.08.2026)
        .build()

    val client: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            // Медленная сеть сливает буфер сокета >10с (дефолт) -> обрыв посреди медиа.
            .writeTimeout(60, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .certificatePinner(pinner)
            .dns(com.libcryptsafe.util.TimedFallbackDns())
            .socketFactory(SmallSendBufferSocketFactory())
            .build()
    }
}
