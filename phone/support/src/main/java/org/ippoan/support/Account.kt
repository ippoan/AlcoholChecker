package org.ippoan.support

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoSite
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 共有のたびに取る短い鍵。社員証の代わりに登録した携帯は、その登録だけで取れる (登録した会社の案内の `support_token`)。
 * まだ登録していない携帯は、管理者の承認を 1 回受ける。口は auth-worker の `/device/pair/start`・`/device/pair/token`・
 * `/device/token` (管理者が確認コードを承認すると、この携帯だけの鍵が 1 回だけ渡る)。
 * 通信する関数はメインスレッドの外で呼ぶ。鍵・コードはログに出さない。
 */
object Account {
    /** 承認の口。会社のサーバーに登録した携帯は使わない */
    private const val BASE_URL = "https://auth.ippoan.org"

    /** auth-worker の `DEVICE_ROLE_PHONE_REMOTE`。できるのは、画面をシステム管理者に見せることだけ */
    private const val ROLE = "device-phone-remote"
    private const val PREFS = "account"
    private const val KEY_ALIAS = "account"
    private const val IV_LENGTH = 12

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    /** 承認待ち。[deviceCode] は秘密、[userCode] は管理者に伝える確認コード */
    class Pairing(val deviceCode: String, val userCode: String, val intervalMs: Long)

    enum class PairResult { PENDING, APPROVED, EXPIRED }

    /** 承認なしで共有を始められるか */
    fun isRegistered(context: Context): Boolean =
        PhoneTenko.isRegistered(context) || prefs(context).contains("credential")

    @Throws(IOException::class)
    fun startPairing(): Pairing {
        val label = "遠隔サポート ${Build.MODEL}"
        val (status, json) = post("/device/pair/start", JSONObject().put("label", label).put("role", ROLE))
        if (status != 201) throw IOException("pair/start HTTP $status")
        return try {
            Pairing(json.getString("device_code"), json.getString("user_code"), json.getLong("interval") * 1000)
        } catch (e: JSONException) {
            throw IOException("pair/start の応答の形が違う", e)
        }
    }

    @Throws(IOException::class, GeneralSecurityException::class)
    fun pollPairing(context: Context, pairing: Pairing): PairResult {
        val (status, json) = post("/device/pair/token", JSONObject().put("device_code", pairing.deviceCode))
        return when {
            status == 410 -> PairResult.EXPIRED
            status != 200 -> throw IOException("pair/token HTTP $status")
            json.optString("status") != "approved" -> PairResult.PENDING
            else -> {
                val credential = JSONObject()
                    .put("device_id", json.getString("device_id"))
                    .put("device_secret", json.getString("device_secret"))
                prefs(context).edit().putString("credential", encrypt(credential.toString())).commit()
                PairResult.APPROVED
            }
        }
    }

    /** 共有の部屋に入るための鍵 [token] (1 時間) と、部屋のあるサーバー */
    class Access(val signaling: String, val token: String)

    /** 登録も承認も取り消されていたら null。 */
    @Throws(IOException::class, GeneralSecurityException::class)
    fun access(context: Context): Access? {
        PhoneTenko.supportProof(context)?.let { proof ->
            val support = proof.site.support ?: return null
            val (status, json) = send(support.token, JSONObject(proof.json))
            if (status == 200) return Access(support.signaling, json.getString("access_token"))
            if (status != 401) throw IOException("support-token HTTP $status")
            // ほかの会社に登録した携帯の画面を、前に承認を受けた一歩庵の側に見せない
            if (proof.site.issuer != PhoneTenkoSite.DEFAULT.issuer) return null
        }
        val stored = prefs(context).getString("credential", null) ?: return null
        val (status, json) = post("/device/token", JSONObject(decrypt(stored)))
        if (status == 401) {
            prefs(context).edit().remove("credential").commit()
            return null
        }
        if (status != 200) throw IOException("token HTTP $status")
        return Access(PhoneTenkoSite.DEFAULT.support!!.signaling, json.getString("access_token"))
    }

    private fun post(path: String, body: JSONObject) = send(BASE_URL + path, body)

    private fun send(url: String, body: JSONObject): Pair<Int, JSONObject> {
        val request = Request.Builder().url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                JSONObject()
            }
            return Pair(response.code, json)
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(text: String): String {
        val bytes = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_LENGTH))
        }
        return String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH))
    }
}
