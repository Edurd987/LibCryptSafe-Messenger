package com.libcryptsafe

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

// Пиннинг: каждый пин из PinnedHttp проверяется ОТДЕЛЬНО на живом relay.
// Контроль — ложный пин обязан оборвать соединение (иначе пиннинг не работает).
@RunWith(AndroidJUnit4::class)
class PinningTest {
    private val host = "cryptsafe-relay.duckdns.org"

    private fun connect(pin: String): Throwable? = try {
        val c = okhttp3.OkHttpClient.Builder()
            .certificatePinner(okhttp3.CertificatePinner.Builder().add(host, pin).build())
            .build()
        c.newCall(okhttp3.Request.Builder().url("https://$host/").build()).execute().close()
        null
    } catch (e: Throwable) { e }

    @Test fun root_ye_pin_alone_valid() =
        assertNull("пин корня Root YE должен сам удерживать соединение", connect("sha256/sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w="))

    // LE чередует YE1/YE2 (YE3 — резерв): живьём проверяем НАБОР промежуточных, а не один.
    // Красный = LE выдал промежуточный вне набора -> пора обновлять пины.
    private fun connectAny(vararg pins: String): Throwable? = try {
        val b = okhttp3.CertificatePinner.Builder(); pins.forEach { b.add(host, it) }
        okhttp3.OkHttpClient.Builder().certificatePinner(b.build()).build()
            .newCall(okhttp3.Request.Builder().url("https://$host/").build()).execute().close()
        null
    } catch (e: Throwable) { e }

    @Test fun intermediate_set_holds_connection() =
        assertNull("текущий промежуточный LE не входит в {YE1, YE2, YE3}", connectAny(
            "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=",
            "sha256/s/tdAOmUzd8syaTuqfgGvFcn6DzA5Cmb+Vby1ST+U3Y=",
            "sha256/ppiiCCS+BOR6GjPE+kiHMb6SAR8jox6QDiyibJwqz84="))

    // Пины верны — но использует ли их НАСТОЯЩИЙ клиент приложения (Activity + сервис)?
    @Test fun app_client_enforces_pins() {
        val p = com.libcryptsafe.util.PinnedHttp.client.certificatePinner
        assertNotSame("клиент приложения работает БЕЗ пиннинга", okhttp3.CertificatePinner.DEFAULT, p)
        assertEquals("ожидаем 5 пинов (Root YE, YE1, YE2, YE3, Root X2)", 5, p.pins.size)
        val h = p.pins.map { it.hash.base64() }.toSet()
        assertTrue("нет пина ISRG Root X2", "diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=" in h)
        assertFalse("остался устаревший leaf-пин", "khIJt119KS3MHja5jvJhrYarWJUv+0WchZoq+Cz8S6I=" in h)
    }

    // Вшитый якорь (res/raw/root_ye) — действительно Root YE: его ключ = пин sCkq.
    @Test fun bundled_root_matches_pin() {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val cert = ctx.resources.openRawResource(R.raw.root_ye).use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) as java.security.cert.X509Certificate
        }
        val spki = java.security.MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
        assertEquals("sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", android.util.Base64.encodeToString(spki, android.util.Base64.NO_WRAP))
    }

    // HTTP без TLS: клиент приложения обязан отказать ДО выхода в сеть (network_security_config).
    // Контроль — текст исключения: именно политика CLEARTEXT, а не сетевой сбой.
    private fun cleartext(url: String): Throwable? = try {
        com.libcryptsafe.util.PinnedHttp.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().close(); null
    } catch (e: Throwable) { e }

    @Test fun cleartext_blocked_for_relay() {
        val e = cleartext("http://cryptsafe-relay.duckdns.org/")
        assertTrue("ожидали запрет CLEARTEXT, получено: $e", e is java.net.UnknownServiceException && e.message!!.contains("CLEARTEXT"))
    }

    // Имя чужое, адрес подставной (192.0.2.1 — учебный, никуда не ведёт): DNS и чужой сайт тесту не нужны.
    // Если запрет HTTP сломается, будет сетевая ошибка вместо CLEARTEXT — тест покраснеет.
    @Test fun cleartext_blocked_for_any_host() {
        val noDns = object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("192.0.2.1"))
        }
        val e = try {
            com.libcryptsafe.util.PinnedHttp.client.newBuilder().dns(noDns).build()
                .newCall(okhttp3.Request.Builder().url("http://example.com/").build()).execute().close(); null
        } catch (e: Throwable) { e }
        assertTrue("ожидали запрет CLEARTEXT, получено: $e", e is java.net.UnknownServiceException && e.message!!.contains("CLEARTEXT"))
    }

    // Плохие сертификаты (badssl.com): клиент приложения обязан отвергнуть каждый.
    // Повторяем ТОЛЬКО «имя не найдено» (сеть эмулятора). Ответ про сертификат возвращаем сразу, его повтор не скрывает.
    private fun appGet(url: String): Throwable? {
        var e: Throwable? = null
        repeat(4) {
            e = try {
                com.libcryptsafe.util.PinnedHttp.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().close(); null
            } catch (t: Throwable) { t }
            if (e !is java.net.UnknownHostException) return e
            Thread.sleep(2_000)
        }
        return e
    }

    @Test fun badssl_valid_control() =
        assertNull("контроль: сайт с правильным сертификатом должен открываться", appGet("https://badssl.com/"))

    @Test fun badssl_bad_certs_rejected() {
        for (u in listOf("https://expired.badssl.com/", "https://wrong.host.badssl.com/",
                         "https://self-signed.badssl.com/", "https://untrusted-root.badssl.com/")) {
            val e = appGet(u)
            assertTrue("$u должен быть отвергнут, получено: $e", e is javax.net.ssl.SSLException)
        }
    }

    // Relay по IP: сертификат выдан на имя, не на адрес -> обязана упасть проверка имени.
    @Test fun relay_by_ip_rejected() {
        val e = appGet("https://87.199.204.168/")
        assertTrue("подключение по IP должно быть отвергнуто, получено: $e", e is javax.net.ssl.SSLException)
    }

    @Test fun bogus_pin_rejected() {
        val e = connect("sha256/" + "A".repeat(43) + "=")
        assertTrue("ложный пин обязан оборвать соединение, получено: $e", e is javax.net.ssl.SSLPeerUnverifiedException)
    }
}
