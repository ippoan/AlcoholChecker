package com.example.alcoholchecker.nfc

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * 試験用 (ippoan/alc-app#1250)。携帯の中で作り、外へ出さない署名の鍵 (P-256、AndroidKeyStore)。
 * アプリの更新では残り、アンインストール・データの消去・初期化で消える。
 * 登録は「仮の鍵を作る → 相手が受け取ったら切り替える」の 2 段で、途中で離れても前の鍵が残る。
 * 遅いことがあるので main thread で呼ばない。
 */
class TapKeys(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tap_register", Context.MODE_PRIVATE)
    private val store = KeyStore.getInstance(PROVIDER).apply { load(null) }

    /** 仮の鍵を作り、公開鍵 (65B) + 署名 (DER) を返す */
    fun begin(code: ByteArray): ByteArray {
        val alias = PREFIX + System.currentTimeMillis()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
            )
            generateKeyPair()
        }
        check(prefs.edit().putString(PENDING, alias).commit())
        val pub = publicKey(alias) ?: error("no public key")
        return pub + sign(alias, REGISTER_LABEL + code + pub)
    }

    /** 仮の鍵を本番の鍵にし、ほかの鍵を消す。仮の鍵が無ければ false */
    fun commit(): Boolean {
        val alias = prefs.getString(PENDING, null)?.takeIf { store.containsAlias(it) } ?: return false
        if (!prefs.edit().putString(ACTIVE, alias).remove(PENDING).commit()) return false
        store.aliases().toList()
            .filter { it.startsWith(PREFIX) && it != alias }
            .forEach { store.deleteEntry(it) }
        return true
    }

    /** 鍵の番号 (公開鍵の SHA-256 の先頭 8B) + 署名 (DER)。未登録なら null */
    fun answer(nonce: ByteArray): ByteArray? {
        val alias = prefs.getString(ACTIVE, null) ?: return null
        val pub = publicKey(alias) ?: return null
        val id = MessageDigest.getInstance("SHA-256").digest(pub).copyOf(8)
        return id + sign(alias, ANSWER_LABEL + nonce)
    }

    private fun sign(alias: String, data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(store.getKey(alias, null) as PrivateKey)
            update(data)
            sign()
        }

    private fun publicKey(alias: String): ByteArray? {
        val w = (store.getCertificate(alias)?.publicKey as? ECPublicKey)?.w ?: return null
        return byteArrayOf(4) + fixed32(w.affineX.toByteArray()) + fixed32(w.affineY.toByteArray())
    }

    private fun fixed32(b: ByteArray): ByteArray =
        if (b.size >= 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val PREFIX = "tap_register_"
        const val ACTIVE = "active"
        const val PENDING = "pending"
        val REGISTER_LABEL = "alc-phone-tap-register-v1".toByteArray(Charsets.US_ASCII)
        val ANSWER_LABEL = "alc-phone-tap-answer-v1".toByteArray(Charsets.US_ASCII)
    }
}
