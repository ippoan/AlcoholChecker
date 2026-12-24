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
    private const val KEY_LENGTH = 32
    private const val TIMEOUT_MS = 10_000
    private const val RETRY = "管理者にもう一度登録を始めてもらってください"
    private val UUID_FORMAT = Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

    /** 会社のサーバーの案内を読む。通信できない・形が違うときは例外 */
    private fun site(issuer: String): PhoneTenkoSite {
        val (status, body) = request(issuer + PhoneTenkoSite.WELL_KNOWN, null)
        if (status != HttpURLConnection.HTTP_OK) throw IOException("HTTP $status")
        return PhoneTenkoSite.parse(issuer, JSONObject(body))
    }

    /** 登録した会社の行き先が変わっていたら入れ替える。読めなければ今のまま使う */
    fun refreshSite(context: Context) {
        val registration = PhoneTenkoStore.load(context) ?: return
        try {
            val site = site(registration.site.issuer)
            if (site != registration.site) PhoneTenkoStore.updateSite(context, registration, site)
        } catch (e: Exception) {
            Log.w(TAG, "サーバーの案内を読めない (${e.javaClass.simpleName})")
        }
    }

    /** コードを鍵に替えて保存する。 */
    fun claim(context: Context, offer: PhoneTenkoOffer.Offer): String? {
        // コードは 1 回しか使えないので、行き先が分かってから送る
        val site = try {
            site(offer.issuer)
        } catch (e: Exception) {
            Log.w(TAG, "サーバーの案内を読めない (${e.javaClass.simpleName})")
            return "会社のサーバーを確かめられませんでした。通信を確かめて、もう一度登録を始めてください"
        }
        val (status, body) = try {
            request(site.claim, JSONObject().put("code", offer.code).put("label", Build.MODEL))
        } catch (e: IOException) {
            Log.w(TAG, "登録で通信できない (${e.javaClass.simpleName})")
            // サーバーに届いた後で切れたなら、コードはもう使えない
            return "通信できませんでした。$RETRY"
        }
        Log.i(TAG, "登録: HTTP $status")
        when (status) {
            HttpURLConnection.HTTP_OK -> Unit
            HttpURLConnection.HTTP_NOT_FOUND -> return "この登録は使用済みか、期限が切れています。$RETRY"
            else -> return "登録できませんでした。$RETRY"
        }
        var key: ByteArray? = null
        return try {
            val json = JSONObject(body)
            val tenantId = json.getString("tenant_id").lowercase()
            val phoneId = json.getString("phone_id").lowercase()
            key = Base64.decode(json.getString("key"), Base64.DEFAULT)
            require(UUID_FORMAT.matches(tenantId) && UUID_FORMAT.matches(phoneId) && key.size == KEY_LENGTH)
            PhoneTenkoStore.save(context, tenantId, phoneId, key, site)
            null
        } catch (e: Exception) { // 応答の形が違う・Keystore の失敗。中身が混じるので message は出さない
            Log.w(TAG, "登録を保存できない (${e.javaClass.simpleName})")
            "登録を保存できませんでした。$RETRY"
        } finally {
            key?.fill(0)
        }
    }

    /** アプリの状態を知らせる。届かなければ、次に開いたときにまた送るだけ */
    fun report(context: Context, status: JSONObject) {
        val registration = PhoneTenkoStore.load(context) ?: return
        val url = registration.site.status ?: return
        try {
            val at = System.currentTimeMillis() / 1000
            val mac = PhoneTenkoProtocol.statusMac(registration.tenantId, registration.phoneId, at, registration::hmac)
            val (code, _) = request(
                url,
                JSONObject().put("tenant_id", registration.tenantId).put("phone_id", registration.phoneId)
                    .put("at", at).put("mac", Base64.encodeToString(mac, Base64.NO_WRAP)).put("status", status)
            )
            Log.i(TAG, "状態の知らせ: HTTP $code")
        } catch (e: Exception) { // 通信か Keystore の失敗
            Log.w(TAG, "状態を知らせられない (${e.javaClass.simpleName})")
        }
    }

    fun unregister(context: Context): String? {
        val registration = PhoneTenkoStore.load(context) ?: return "この携帯は登録されていません"
        return try {
            val mac = PhoneTenkoProtocol.unregisterMac(
                registration.tenantId, registration.phoneId, registration::hmac
            )
            val (status, _) = request(
                registration.site.unregister,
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

    /** [json] を送る (null なら読むだけ)。応答の番号と、200 のときだけその本文。 */
    private fun request(url: String, json: JSONObject?): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            if (json != null) {
                val body = json.toString().toByteArray(Charsets.UTF_8)
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                // 長さを決めておくと、切れたときに HttpURLConnection が黙って送り直さない
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) return Pair(status, "")
            return Pair(status, connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }
}
