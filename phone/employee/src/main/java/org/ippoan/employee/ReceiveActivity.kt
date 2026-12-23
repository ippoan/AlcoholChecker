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
        val request = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)?.callingRequest
        val code = (request as? CreateDigitalCredentialRequest)?.let { PhoneTenkoOffer.parseCode(it.requestJson) }
        when {
            code == null -> {
                Log.w(TAG, "登録の申し出ではない (${request?.javaClass?.simpleName})")
                fail("登録の申し出ではありません", CreateCredentialUnknownException())
            }
            PhoneTenko.busy -> fail("登録の途中です", CreateCredentialUnknownException())
            !PhoneTenko.isRegistered(this) -> register(code)
            // 1 台に 1 社だけ。コードは 1 回しか使えないので、送る前に確かめる
            else -> AlertDialog.Builder(this)
                .setTitle("いまの登録を消して入れ替えますか")
                .setMessage("この携帯は登録済みです")
                .setPositiveButton("入れ替える") { _, _ -> register(code) }
                .setNegativeButton("やめる") { _, _ -> fail(null, CreateCredentialCancellationException()) }
                .setOnCancelListener { fail(null, CreateCredentialCancellationException()) }
                .show()
        }
    }

    private fun register(code: String) = Registration.register(this, code) { error ->
        if (error != null) return@register fail(error, CreateCredentialUnknownException())
        val response = JSONObject().put("protocol", PhoneTenkoOffer.PROTOCOL).put("data", JSONObject())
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
