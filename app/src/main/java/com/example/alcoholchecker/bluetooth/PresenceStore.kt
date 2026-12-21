package com.example.alcoholchecker.bluetooth

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/** `pairBluetooth` で登録した PC のアドレスと、広告に載せる携帯の ID。ログインや端末登録とは関係しない。 */
object PresenceStore {
    const val ID_LENGTH = 8
    private const val PREFS_NAME = "bt_presence"
    private const val KEY_PCS = "pcs"
    private const val KEY_ID = "id"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun registerPc(context: Context, address: String) {
        val p = prefs(context)
        // getStringSet の戻り値は書き換えてはいけないので、足した新しい Set を入れる
        p.edit().putStringSet(KEY_PCS, p.getStringSet(KEY_PCS, null).orEmpty() + address).apply()
    }

    fun isRegisteredPc(context: Context, address: String): Boolean =
        prefs(context).getStringSet(KEY_PCS, null).orEmpty().contains(address)

    /** 携帯の ID。初回に乱数で作り、以後は変わらない。 */
    fun id(context: Context): ByteArray {
        val p = prefs(context)
        p.getString(KEY_ID, null)?.let { hex ->
            return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        val id = ByteArray(ID_LENGTH).also { SecureRandom().nextBytes(it) }
        p.edit().putString(KEY_ID, id.joinToString("") { "%02x".format(it) }).apply()
        return id
    }
}
