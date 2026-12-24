package org.ippoan.employee

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 連絡先の控え。画面をすぐ出すためと、着信の名前を電波が無くても出すため (ユーザーの決定 2026-12-23)。
 * サーバーの応答のまま、Android Keystore の鍵で暗号化して、バックアップに乗らない所に置く。
 * 登録を消した・取り消されたと分かったら消す ([ContactsSyncJob] が 1 日 1 回確かめる)。メインスレッドの外で呼ぶ。
 */
internal object ContactsStore {
    private const val TAG = "ContactsStore"
    private const val FILE_NAME = "contacts"
    private const val KEY_ALIAS = "contacts"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val IV_LENGTH = 12

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))

    /** サーバーの応答。まだ無い・読めないときは null */
    @Synchronized
    fun load(context: Context): String? {
        val file = file(context)
        if (!file.baseFile.exists()) return null
        return try {
            val bytes = file.readFully()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_LENGTH))
            }
            String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
        } catch (e: Exception) { // 壊れた・鍵を失った。次に読めたときに書き直す
            Log.w(TAG, "控えを読めない (${e.javaClass.simpleName})")
            null
        }
    }

    /** 書けなくても、画面はサーバーの応答で出せるので投げない */
    @Synchronized
    fun save(context: Context, json: String) {
        val file = file(context)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            val bytes = cipher.iv + cipher.doFinal(json.toByteArray(Charsets.UTF_8))
            val out = file.startWrite()
            try {
                out.write(bytes)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        } catch (e: Exception) {
            Log.w(TAG, "控えを書けない (${e.javaClass.simpleName})")
        }
    }

    @Synchronized
    fun clear(context: Context) = file(context).delete()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }
}
