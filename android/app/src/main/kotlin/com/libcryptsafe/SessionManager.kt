package com.libcryptsafe

import com.libcryptsafe.util.SafeLogger

import android.content.Context
import android.util.Base64
import com.libcryptsafe.db.AppDatabase
import com.libcryptsafe.db.SessionEntity
import com.libcryptsafe.db.KeyStoreManager
import org.json.JSONObject

// X3DH оркестратор сессий (Развилка 5.3 + 6). Обе роли.
// Собирает из проверенных примитивов: x3dhInitiator/Responder + AES-GCM(Kenc).
// Хранит SK (Kenc+Kauth) per-peer. Double Ratchet — отдельная веха (НЕ здесь).
object SessionManager {

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    // ── РОЛЬ АЛИСЫ: собрать первое сообщение из связки Боба ──
    // peerBundle — ответ relay (ik_sign, ik_dh, spk{value,sig,keyId}, opk{id,value}|null).
    // Возвращает JSON первого сообщения (INITIAL_HANDSHAKE) или null при ошибке.
    // Проверяет подпись SPK ключом ik_sign Боба (MITM-защита) — иначе отказ.
    suspend fun buildInitialMessage(
        context: Context, recipientId: String,
        peerBundle: JSONObject, plaintext: ByteArray,
        save: (suspend (SessionEntity, JSONObject) -> Unit)? = null   // №63г: сохранить сессию ВМЕСТЕ с конвертом
    ): JSONObject? {
        val dao = AppDatabase.getInstance(context).prekeyDao()

        // 1. извлекаем связку Боба
        val ikSign = unb64(peerBundle.getString("ik_sign"))
        val ikDh   = unb64(peerBundle.getString("ik_dh"))
        // ZERO TRUST: ID = stableId(IK_SIGN). Relay мог подставить свою связку целиком —
        // подпись SPK при этом честная (от ключа атакующего). Сверяем ключ с ID получателя.
        if (KeyStoreManager.stableIdFromPublicKey(ikSign) != recipientId) {
            SafeLogger.e("SESSION") { "ik_sign не соответствует ID получателя — возможна подмена ключа" }
            return null
        }
        val spkObj = peerBundle.getJSONObject("spk")
        val spkPub = unb64(spkObj.getString("value"))
        val spkSig = unb64(spkObj.getString("sig"))
        val spkKeyId = spkObj.getInt("keyId")
        val opkObj = peerBundle.optJSONObject("opk")   // может быть null
        val opkPub = opkObj?.let { unb64(it.getString("value")) }
        val opkId  = opkObj?.getInt("id")

        // 2. ПРОВЕРКА ПОДПИСИ SPK (Развилка 1 — защита от подмены на relay)
        // Объект подписи = SPK_pub || keyId (95б, без ts — ротация отложена).
        // Алиса собирает ТОТ ЖЕ объект, что подписал Боб -> подпись сходится.
        val signObject = PrekeyManager.buildSpkSignObject(spkPub, spkKeyId)
        val sigValid = CryptoManager.verifySignature(ikSign, signObject, spkSig)
        if (!sigValid) {
            SafeLogger.e("SESSION") { "подпись SPK не сошлась — отказ (возможна подмена)" }
            return null
        }

        // 3. наш IK_DH приватный
        val myIkDh = dao.getPrekeyById("IK_DH", PrekeyManager.IK_DH_KEY_ID) ?: return null

        // 4. X3DH инициатор -> Kenc, Kauth, EK_pub
        val r = CryptoManager.x3dhInitiator(myIkDh.privateKey, ikDh, spkPub, opkPub) ?: return null
        val kEnc = r[0]; val kAuth = r[1]; val ekPub = r[2]

        // 5. шифруем payload ключом Kenc
        val cipher = CryptoManager.encryptWithKey(kEnc, plaintext) ?: return null

        // 6. наш IK_DH публичный (для заголовка — Боб посчитает DH2)
        val myIkDhPub = myIkDh.publicKey
        // наш IK_SIGN публичный (для идентификации Бобом: peerId = stableId(ik_sign))
        val myIkSignPub = KeyStoreManager.getIdentityPublicKeyEncoded(context)
        // ZERO TRUST: подпись IK_SIGN связывает наш DH-ключ и эфемерный ключ с нашей личностью
        // и с получателем. Без неё любой выдал бы себя за нас (ik_sign публичен).
        // Префикс — разделение доменов (не спутать с подписью SPK).
        val authSig = KeyStoreManager.signData(
            "LCS-X3DH-v1|${b64(myIkDhPub)}|${b64(ekPub)}|$recipientId".toByteArray(Charsets.UTF_8))

        // собираем пакет по Развилке 5.3
        val packet = JSONObject().apply {
            put("type", "INITIAL_HANDSHAKE")   // Слой 1
            put("to", recipientId)
            // Слой 2 — X3DH-заголовок (открытый)
            put("ik_a", b64(myIkDhPub))
            put("ik_sign_a", b64(myIkSignPub))   // для идентификации отправителя
            put("ek_a", b64(ekPub))
            put("opk_id", opkId ?: JSONObject.NULL)
            put("auth_sig", b64(authSig))
            // Слой 3 — payload (зашифрован)
            put("cipher", b64(cipher))
        }
        // Сессия под recipientId (stableId Боба из контактов) — ПОСЛЕ сборки пакета: сбой выше её не оставит.
        val session = SessionEntity(recipientId, kEnc, kAuth, System.currentTimeMillis())
        if (save != null) save(session, packet) else AppDatabase.getInstance(context).sessionDao().upsert(session)
        return packet
    }

    // ── РОЛЬ БОБА: обработать первое сообщение -> расшифровать ──
    // Возвращает расшифрованный текст или null. Удаляет OPK_priv ПОСЛЕ успеха.
    // Результат приёма: текст + peerId, вычисленный КРИПТОГРАФИЧЕСКИ из ik_sign_a
    data class DecryptedMessage(val content: ByteArray?, val peerId: String) {
        // №71: ключи и текст в toString() не печатаем — объект может попасть в лог или ошибку.
        override fun toString() = "DecryptedMessage(peerId=$peerId)"
    }

    // plan: по (peerId, текст) возвращает запись текста, она выполнится в ОДНОЙ транзакции с ключами (№63в, 7б).
    suspend fun handleInitialMessage(context: Context, msg: JSONObject,
                                     plan: ((String, String) -> (suspend () -> Unit)?)? = null): DecryptedMessage {
        val dao = AppDatabase.getInstance(context).prekeyDao()

        val ikA = unb64(msg.getString("ik_a"))
        val ikSignA = unb64(msg.getString("ik_sign_a"))   // identity отправителя
        val ekA = unb64(msg.getString("ek_a"))
        val opkId = if (msg.isNull("opk_id")) null else msg.getInt("opk_id")
        val cipher = unb64(msg.getString("cipher"))
        // peerId = stableId(ik_sign) — криптографически привязан к личности,
        // НЕ к произвольному полю (защита от identity spoofing)
        val peerId = KeyStoreManager.stableIdFromPublicKey(ikSignA)
        // ANTI-REPLAY X3DH: ТОЧНЫЙ повтор пакета (тот же auth_sig) отвергаем — иначе replay
        // перезапишет сессию старыми ключами (откат forward secrecy). Привязка к auth_sig,
        // а НЕ к факту сессии: честное повторное знакомство (собеседник переустановил) проходит.
        val authSigId = msg.optString("auth_sig", "")
        if (authSigId.isNotEmpty() &&
            AppDatabase.getInstance(context).seenNonceDao().isSeen(peerId, "x3dh:" + authSigId)) {   // №34: только чтение
            SafeLogger.w("SESSION") { "INITIAL_HANDSHAKE повтор (auth_sig видели) — replay, отклонено" }
            return DecryptedMessage(null, "")
        }
        // ZERO TRUST: подпись отправителя над (ik_a, ek_a, наш ID). Иначе любой с публичным
        // ik_sign Алисы выдал бы себя за неё и перезаписал настоящую сессию.
        val myId = KeyStoreManager.getOrCreateStableId(context)
        val authSig = if (msg.isNull("auth_sig")) null else unb64(msg.getString("auth_sig"))
        val signed = "LCS-X3DH-v1|${msg.getString("ik_a")}|${msg.getString("ek_a")}|$myId".toByteArray(Charsets.UTF_8)
        if (authSig == null || !CryptoManager.verifySignature(ikSignA, signed, authSig)) {
            SafeLogger.e("SESSION") { "INITIAL_HANDSHAKE без валидной подписи отправителя — отклонено" }
            return DecryptedMessage(null, "")
        }

        // наши приватные ключи
        val myIkDh = dao.getPrekeyById("IK_DH", PrekeyManager.IK_DH_KEY_ID) ?: return DecryptedMessage(null, "")
        val mySpk  = dao.getCurrentSpk() ?: return DecryptedMessage(null, "")
        val myOpk  = opkId?.let { dao.getOpkById(it) }   // приватный OPK по id

        // X3DH responder -> Kenc
        val r = CryptoManager.x3dhResponder(
            myIkDh.privateKey, mySpk.privateKey, ikA, ekA, myOpk?.privateKey) ?: return DecryptedMessage(null, "")
        val kEnc = r[0]

        // расшифровываем (GCM-tag проверяется внутри -> null при подделке)
        val plain = CryptoManager.decryptWithKey(kEnc, cipher) ?: run {
            SafeLogger.e("SESSION") { "расшифровка не удалась (tag/ключ)" }
            return DecryptedMessage(null, "")
        }

        // №34: auth_sig помечаем «виденным» ТОЛЬКО после успешной расшифровки — мусор и
        // подпорченные копии (cipher вне подписи) не оседают в базе и не «сжигают» настоящий пакет.
        // №63в (7б): отметка, удаление OPK_priv (Forward Secrecy, Развилка 6), сессия под peerId и текст — одной транзакцией.
        // План строим ДО неё: проверка контакта читает БД под своим замком.
        val store = plan?.invoke(peerId, String(plain, Charsets.UTF_8))
        val fresh = try {
            com.libcryptsafe.X3dhCommit.commit(AppDatabase.getInstance(context),
                SessionEntity(peerId, kEnc, r[1], System.currentTimeMillis()), authSigId, opkId, store)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
        catch (e: Exception) { throw android.database.SQLException("X3DH commit", e) }   // откат: relay_ack не уйдёт, будет повтор
        if (!fresh) {
            SafeLogger.w("SESSION") { "INITIAL_HANDSHAKE повтор после расшифровки — отклонено" }
            return DecryptedMessage(null, "")
        }
        SafeLogger.d("SESSION") { "сессия установлена с $peerId" }

        return DecryptedMessage(plain, peerId)
    }

    /**
     * Шифрует последующее сообщение на сохранённом Kenc (сессия уже есть).
     * null -> сессии нет, UI должен сделать X3DH (первое сообщение).
     */
    suspend fun encryptMessage(context: Context, peerId: String, plaintext: String): JSONObject? {
        val session = AppDatabase.getInstance(context).sessionDao().getSession(peerId)
            ?: return null
        val cipherBytes = CryptoManager.encryptWithKey(session.kEnc, plaintext.toByteArray(Charsets.UTF_8))
            ?: return null
        SafeLogger.d("SESSION") { "encryptMessage -> $peerId (na Kenc)" }
        return JSONObject().apply {
            put("type", "CHAT_ENCRYPTED")
            put("cipher", b64(cipherBytes))
        }
    }

    /**
     * Расшифровывает последующее сообщение на Kenc сессии.
     * GCM-tag проверяется внутри -> null при подделке/неверном ключе.
     */
    suspend fun decryptMessage(context: Context, peerId: String, cipherB64: String): ByteArray? {
        val session = AppDatabase.getInstance(context).sessionDao().getSession(peerId)
            ?: return null
        return CryptoManager.decryptWithKey(session.kEnc, unb64(cipherB64))
    }

    /**
     * Вариант Г: перебор всех сессий для CHAT_ENCRYPTED (конверт слепой,
     * отправитель НЕ в метаданных). GCM-tag = детектор: расшифровалось -> та сессия.
     */
    suspend fun decryptAnySession(context: Context, cipherB64: String): DecryptedMessage? {
        val cipher = unb64(cipherB64)
        val sessions = AppDatabase.getInstance(context).sessionDao().getAllSessions()
        for (s in sessions) {
            val plain = CryptoManager.decryptWithKey(s.kEnc, cipher)
            if (plain != null) {
                SafeLogger.d("SESSION") { "decryptAnySession -> ${s.peerId}" }
                return DecryptedMessage(plain, s.peerId)
            }
        }
        return null
    }
}
