package org.ippoan.phonetenko

import android.content.Context
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** この携帯の登録。鍵は Android Keystore の中にあり、署名には使えるが値は読み出せない。 */
internal class PhoneTenkoRegistration(
    val tenantId: String,
    val phoneId: String,
    val site: PhoneTenkoSite,
    internal val key: SecretKey
) {
    fun hmac(message: ByteArray): ByteArray = Mac.getInstance(PhoneTenkoStore.HMAC).run {
        init(key)
        doFinal(message)
    }
}

/**
 * 「携帯で点呼」の登録の置き場。会社と携帯の番号は、バックアップに乗らない noBackupFilesDir に置く。
 * 1 台に 1 社だけだが、後から増やせるよう、ファイルの中は一覧 (いまは要素 1 つ) にしておく。
 */
internal object PhoneTenkoStore {
    const val HMAC = "HmacSHA256"
    private const val TAG = "PhoneTenkoStore"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS_PREFIX = "phone-tenko-"
    private const val FILE_NAME = "phone_tenko.json"

    private var cached: PhoneTenkoRegistration? = null

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    /** 登録が無い、または鍵を失っていれば null。 */
    @Synchronized
    fun load(context: Context): PhoneTenkoRegistration? {
        cached?.let { return it }
        val file = file(context)
        if (!file.baseFile.exists()) return null
        return try {
            val json = JSONObject(String(file.readFully(), Charsets.UTF_8))
                .getJSONArray("registrations").getJSONObject(0)
            val phoneId = json.getString("phone_id")
            val key = keyStore().getKey(ALIAS_PREFIX + phoneId, null) as? SecretKey
            if (key == null) {
                Log.w(TAG, "鍵が無い")
                null
            } else {
                // 案内を読むようになる前の登録には無い
                val site = json.optJSONObject("site")
                    ?.let { PhoneTenkoSite.parse(it.getString("issuer"), it) } ?: PhoneTenkoSite.DEFAULT
                PhoneTenkoRegistration(json.getString("tenant_id"), phoneId, site, key).also { cached = it }
            }
        } catch (e: Exception) { // Keystore の一時的な失敗もありうるので、登録は消さない
            Log.w(TAG, "登録を読めない (${e.javaClass.simpleName})")
            null
        }
    }

    /** 鍵を Keystore に取り込む。失敗は例外で返し、前の登録はそのまま残る。 */
    @Synchronized
    fun save(context: Context, tenantId: String, phoneId: String, key: ByteArray, site: PhoneTenkoSite) {
        val store = keyStore()
        // 携帯の番号ごとに別の名前で入れ、番号と鍵の組み合わせがずれないようにする
        store.setEntry(
            ALIAS_PREFIX + phoneId,
            KeyStore.SecretKeyEntry(SecretKeySpec(key, HMAC)),
            KeyProtection.Builder(KeyProperties.PURPOSE_SIGN).build()
        )
        write(context, tenantId, phoneId, site)
        cached = null
        deleteKeys(store, except = ALIAS_PREFIX + phoneId)
    }

    /** 行き先だけを入れ替える。[from] を読んだ後に登録が消された・替わったなら何もしない */
    @Synchronized
    fun updateSite(context: Context, from: PhoneTenkoRegistration, site: PhoneTenkoSite) {
        if (load(context) !== from) return
        write(context, from.tenantId, from.phoneId, site)
        cached = PhoneTenkoRegistration(from.tenantId, from.phoneId, site, from.key)
    }

    private fun write(context: Context, tenantId: String, phoneId: String, site: PhoneTenkoSite) {
        val file = file(context)
        val registration = JSONObject()
            .put("tenant_id", tenantId).put("phone_id", phoneId).put("site", site.toJson())
        val json = JSONObject().put("registrations", JSONArray().put(registration))
        val out = file.startWrite()
        try {
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    @Synchronized
    fun clear(context: Context) {
        cached = null
        file(context).delete()
        try {
            deleteKeys(keyStore(), except = null)
        } catch (e: Exception) {
            // 番号のファイルは消えているので、残った鍵は使われない。次の登録で片付く
            Log.w(TAG, "鍵を消せない (${e.javaClass.simpleName})")
        }
    }

    private fun deleteKeys(store: KeyStore, except: String?) {
        store.aliases().toList()
            .filter { it.startsWith(ALIAS_PREFIX) && it != except }
            .forEach { store.deleteEntry(it) }
    }
}
