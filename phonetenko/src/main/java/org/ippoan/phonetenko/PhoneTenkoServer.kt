package org.ippoan.phonetenko

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 登録と解除の通信。どちらも、だめならその理由、成功なら null を返す。メインスレッドの外で呼ぶ。
 * コード・鍵・会社と携帯の番号はログに出さない。
 */
internal object PhoneTenkoServer {
    private const val TAG = "PhoneTenkoServer"
    private const val BASE_URL = "https://alc.ippoan.org/api/employee-phones"
    private const val KEY_LENGTH = 32
    private const val TIMEOUT_MS = 10_000
    private const val NEW_QR = "管理者に QR を出し直してもらってください"
    private val UUID_FORMAT = Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

    /** コードを鍵に替えて保存する。 */
    fun claim(context: Context, code: String): String? {
        val (status, body) = try {
            post("claim", JSONObject().put("code", code).put("label", Build.MODEL))
        } catch (e: IOException) {
            Log.w(TAG, "登録で通信できない (${e.javaClass.simpleName})")
            // サーバーに届いた後で切れたなら、コードはもう使えない
            return "通信できませんでした。QR をもう一度読んでください。だめなときは、$NEW_QR"
        }
        Log.i(TAG, "登録: HTTP $status")
        when (status) {
            HttpURLConnection.HTTP_OK -> Unit
            HttpURLConnection.HTTP_NOT_FOUND -> return "この QR は使用済みか、期限が切れています。$NEW_QR"
            else -> return "登録できませんでした。QR をもう一度読んでください。だめなときは、$NEW_QR"
        }
        var key: ByteArray? = null
        return try {
            val json = JSONObject(body)
            val tenantId = json.getString("tenant_id").lowercase()
            val phoneId = json.getString("phone_id").lowercase()
            key = Base64.decode(json.getString("key"), Base64.DEFAULT)
            require(UUID_FORMAT.matches(tenantId) && UUID_FORMAT.matches(phoneId) && key.size == KEY_LENGTH)
            PhoneTenkoStore.save(context, tenantId, phoneId, key)
            null
        } catch (e: Exception) { // 応答の形が違う・Keystore の失敗。中身が混じるので message は出さない
            Log.w(TAG, "登録を保存できない (${e.javaClass.simpleName})")
            "登録を保存できませんでした。$NEW_QR"
        } finally {
            key?.fill(0)
        }
    }

    fun unregister(context: Context): String? {
        val registration = PhoneTenkoStore.load(context) ?: return "この携帯は登録されていません"
        return try {
            val mac = PhoneTenkoProtocol.unregisterMac(
                registration.tenantId, registration.phoneId, registration::hmac
            )
            val (status, _) = post(
                "unregister",
                JSONObject()
                    .put("tenant_id", registration.tenantId)
                    .put("phone_id", registration.phoneId)
                    .put("mac", Base64.encodeToString(mac, Base64.NO_WRAP))
            )
            Log.i(TAG, "登録の削除: HTTP $status")
            // 204 だけを成功とみる。口が無いときに画面の HTML が 200 で返っても、鍵を消さない
            if (status == HttpURLConnection.HTTP_NO_CONTENT) null
            else "登録を消せませんでした。あとでもう一度お試しください。続くときは管理者に消してもらってください"
        } catch (e: IOException) {
            Log.w(TAG, "登録の削除で通信できない (${e.javaClass.simpleName})")
            "通信できませんでした。あとでもう一度お試しください"
        } catch (e: Exception) { // Keystore の失敗
            Log.w(TAG, "登録の削除の署名ができない (${e.javaClass.simpleName})")
            "登録を消せませんでした。管理者に消してもらってください"
        }
    }

    /** 応答の番号と、200 のときだけその本文。 */
    private fun post(path: String, json: JSONObject): Pair<Int, String> {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val connection = URL("$BASE_URL/$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            // 長さを決めておくと、切れたときに HttpURLConnection が黙って送り直さない
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) return Pair(status, "")
            return Pair(status, connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }
}
