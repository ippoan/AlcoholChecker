package org.ippoan.phonetenko

import org.json.JSONException
import org.json.JSONObject

/**
 * 管理者の Chrome から届く登録の申し出 (Digital Credentials API、OpenID4VCI の credential offer)。
 * 出す側は alc-app の `web/app/utils/phone-credential.ts`。
 */
object PhoneTenkoOffer {
    const val PROTOCOL = "openid4vci-v1"
    const val ISSUER = "https://alc.ippoan.org"
    private const val PRE_AUTHORIZED = "urn:ietf:params:oauth:grant-type:pre-authorized_code"

    /** 32 バイトの乱数の base64url */
    private val CODE = Regex("^[A-Za-z0-9_-]{43}$")

    /** 自社の登録の申し出なら 1 回限りのコード。違えば null。 */
    fun parseCode(requestJson: String): String? {
        return try {
            val requests = JSONObject(requestJson).getJSONArray("requests")
            (0 until requests.length()).map(requests::getJSONObject)
                .filter { it.optString("protocol") == PROTOCOL }
                .firstNotNullOfOrNull { codeOf(it.getJSONObject("data")) }
        } catch (e: JSONException) {
            null
        }
    }

    private fun codeOf(offer: JSONObject): String? {
        if (offer.optString("credential_issuer") != ISSUER) return null
        return offer.optJSONObject("grants")?.optJSONObject(PRE_AUTHORIZED)
            ?.optString("pre-authorized_code")?.takeIf(CODE::matches)
    }
}
