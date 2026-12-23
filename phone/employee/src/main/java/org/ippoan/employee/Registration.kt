package org.ippoan.employee

import android.content.Context
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoOffer

/**
 * 登録・解除の進み具合。通信の間に画面が作り直されても結果を失わないよう、画面の外に置く。
 * メインスレッドだけで触る。
 */
object Registration {
    /** 最後の操作の結果など、画面に出す文。 */
    var notice: String? = null

    /** 登録が済み、これから Bluetooth の許可を求める。 */
    var askPermissions = false

    /** 出ている画面の描き直し。 */
    var onChange: (() -> Unit)? = null

    /** [onResult] には、だめならその理由、成功なら null を渡す */
    fun register(context: Context, offer: PhoneTenkoOffer.Offer, onResult: (error: String?) -> Unit) {
        notice = null
        PhoneTenko.register(context, offer) { error ->
            // 前の会社の連絡先を残さない
            if (error == null) Contacts.forget(context)
            askPermissions = error == null
            finish(error ?: "登録しました")
            onResult(error)
        }
        onChange?.invoke()
    }

    fun unregister(context: Context) {
        notice = null
        PhoneTenko.unregister(context) { error ->
            if (error == null) Contacts.forget(context)
            finish(error ?: "この携帯の登録を消しました")
        }
        onChange?.invoke()
    }

    private fun finish(message: String) {
        notice = message
        onChange?.invoke()
    }
}
