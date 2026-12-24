package org.ippoan.employee

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.credentials.CreateDigitalCredentialRequest
import androidx.credentials.CreateDigitalCredentialResponse
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.PendingIntentHandler
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoOffer
import org.json.JSONObject

/**
 * 管理者の Chrome から届いた登録を受け取る。本人が携帯で「社員アプリ」を選んだときに OS が開く。
 * 携帯が PC の近くにあることは Chrome と OS が確かめてある。結果は Chrome へ返す。
 */
@OptIn(ExperimentalDigitalCredentialApi::class)
class ReceiveActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 作り直されたとき: 通信は続いていて、結果は社員証の画面に出る
        if (savedInstanceState != null) return finish()
        val received = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
        val request = received?.callingRequest
        val origin = received?.callingAppInfo?.let(::originOf)
        val offer = (request as? CreateDigitalCredentialRequest)?.let { PhoneTenkoOffer.parse(it.requestJson) }
        when {
            offer == null -> {
                Log.w(TAG, "登録の申し出ではない (${request?.javaClass?.simpleName})")
                fail("登録の申し出ではありません", CreateCredentialUnknownException())
            }
            // よそのページが、別の会社になりすました申し出を出すのを防ぐ
            !offer.isFrom(origin) -> {
                Log.w(TAG, "ページと会社の住所が違う (住所 ${if (origin == null) "無し" else "有り"}、${received?.callingAppInfo?.packageName})")
                fail("登録のページと会社の住所が違うので、登録できません", CreateCredentialUnknownException())
            }
            PhoneTenko.busy -> fail("登録の途中です", CreateCredentialUnknownException())
            !PhoneTenko.isRegistered(this) -> register(offer)
            // 1 台に 1 社だけ。コードは 1 回しか使えないので、送る前に確かめる
            else -> AlertDialog.Builder(this)
                .setTitle("いまの登録を消して入れ替えますか")
                .setMessage("この携帯は登録済みです")
                .setPositiveButton("入れ替える") { _, _ -> register(offer) }
                .setNegativeButton("やめる") { _, _ -> fail(null, CreateCredentialCancellationException()) }
                .setOnCancelListener { fail(null, CreateCredentialCancellationException()) }
                .show()
        }
    }

    /**
     * 申し出を出したページの住所。届いていない・信頼する呼び出し元でないときは null。
     * 一覧は https://www.gstatic.com/gpm-passkeys-privileged-apps/apps.json (2026-12-24 取得) から Chrome と Play 開発者サービスの release の署名を抜いたもの
     */
    private fun originOf(caller: CallingAppInfo): String? = try {
        caller.getOrigin(resources.openRawResource(R.raw.trusted_callers).bufferedReader().use { it.readText() })
    } catch (e: IllegalStateException) {
        Log.w(TAG, "信頼する呼び出し元ではない (${caller.packageName})")
        null
    }

    private fun register(offer: PhoneTenkoOffer.Offer) = Registration.register(this, offer) { error ->
        if (error != null) return@register fail(error, CreateCredentialUnknownException())
        val response = JSONObject().put("protocol", PhoneTenkoOffer.PROTOCOL)
            .put("data", JSONObject())
        setResult(RESULT_OK, Intent().also {
            PendingIntentHandler.setCreateCredentialResponse(it, CreateDigitalCredentialResponse(response.toString()))
        })
        // ここで自分の画面を前に出さない。MainActivity は singleTask なので、「登録用カメラ起動」から来たときに上に重なっている
        // Google の画面まで閉じ、Chrome へ登録の結果が届かない (2026-12-23: 登録は済んだのに PC は「登録できませんでした」)。
        // 社員証は、本人が社員アプリに戻ったときに出る
        Toast.makeText(this, "登録しました", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun fail(message: String?, exception: CreateCredentialException) {
        message?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        setResult(RESULT_OK, Intent().also { PendingIntentHandler.setCreateCredentialException(it, exception) })
        finish()
    }

    private companion object {
        const val TAG = "ReceiveActivity"
    }
}
