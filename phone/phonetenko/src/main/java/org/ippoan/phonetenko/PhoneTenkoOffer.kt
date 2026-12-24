package org.ippoan.phonetenko

import org.json.JSONException
import org.json.JSONObject

/**
 * 管理者の Chrome から届く登録の申し出 (Digital Credentials API、OpenID4VCI の credential offer)。
 * 出す側は alc-app の `web/app/utils/phone-credential.ts`。
 */
object PhoneTenkoOffer {
    const val PROTOCOL = "openid4vci-v1"
    private const val CONFIGURATION_ID = "org.ippoan.employee-phone"
    private const val PRE_AUTHORIZED = "urn:ietf:params:oauth:grant-type:pre-authorized_code"

    /** 32 バイトの乱数の base64url */
    private val CODE = Regex("^[A-Za-z0-9_-]{43}$")

    /** 会社のサーバーの住所と、そこで鍵に替える 1 回限りのコード */
    class Offer internal constructor(internal val issuer: String, internal val code: String) {
        /** 申し出を出したページの住所 ([origin]) が、会社のサーバーの住所と同じか。末尾の `/` 1 つだけは無視する */
        fun isFrom(origin: String?): Boolean = origin?.removeSuffix("/") == issuer
    }

    /** 社員アプリの登録の申し出なら、その中身。違えば null。どの会社のサーバーからでも受ける */
    fun parse(requestJson: String): Offer? {
        return try {
            val requests = JSONObject(requestJson).getJSONArray("requests")
            (0 until requests.length()).map(requests::getJSONObject)
                .filter { it.optString("protocol") == PROTOCOL }
                .firstNotNullOfOrNull { offerOf(it.getJSONObject("data")) }
        } catch (e: JSONException) {
            null
        }
    }

    private fun offerOf(offer: JSONObject): Offer? {
        val issuer = offer.optString("credential_issuer").takeIf(PhoneTenkoSite::isIssuer) ?: return null
        val ids = offer.optJSONArray("credential_configuration_ids") ?: return null
        if ((0 until ids.length()).none { ids.optString(it) == CONFIGURATION_ID }) return null
        return offer.optJSONObject("grants")?.optJSONObject(PRE_AUTHORIZED)
            ?.optString("pre-authorized_code")?.takeIf(CODE::matches)?.let { Offer(issuer, it) }
    }
}
