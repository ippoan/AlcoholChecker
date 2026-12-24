package org.ippoan.employee

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoOffer
import kotlin.concurrent.thread

/**
 * 登録・解除の進み具合。通信の間に画面が作り直されても結果を失わないよう、画面の外に置く。
 * メインスレッドだけで触る。
 */
object Registration {
    /** 最後の操作の結果など、画面に出す文。 */
    var notice: String? = null

    /** 登録した本人の名前 (社員証の欄に出す)。まだ分からなければ null */
    var ownerName: String? = null
        private set

    /** 登録が済み、これから Bluetooth の許可を求める。 */
    var askPermissions = false

    /** 出ている画面の描き直し。 */
    var onChange: (() -> Unit)? = null

    /** [onResult] には、だめならその理由、成功なら null を渡す */
    fun register(context: Context, offer: PhoneTenkoOffer.Offer, onResult: (error: String?) -> Unit) {
        notice = null
        PhoneTenko.register(context, offer) { error ->
            // 前の会社の連絡先を残さない
            if (error == null) {
                Contacts.forget(context)
                ownerName = null
                loadOwner(context)
            }
            askPermissions = error == null
            finish(error ?: "登録しました")
            onResult(error)
        }
        onChange?.invoke()
    }

    fun unregister(context: Context) {
        notice = null
        PhoneTenko.unregister(context) { error ->
            if (error == null) {
                Contacts.forget(context)
                ownerName = null
            }
            finish(error ?: "この携帯の登録を消しました")
        }
        onChange?.invoke()
    }

    /** 登録した本人の名前を裏で読む。連絡先の控えと同じ応答に入っている */
    fun loadOwner(context: Context) {
        val c = context.applicationContext
        val site = PhoneTenko.site(c) ?: return
        if (site.contacts == null) return
        thread {
            val name = Contacts.ownerName(c)
            Handler(Looper.getMainLooper()).post {
                // 読む間に登録を消した
                if (!PhoneTenko.isRegistered(c)) return@post
                ownerName = name
                onChange?.invoke()
            }
        }
    }

    private fun finish(message: String) {
        notice = message
        onChange?.invoke()
    }
}
