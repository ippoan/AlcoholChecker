package org.ippoan.phonetenko

import java.net.URI
import java.net.URISyntaxException

/** 管理者が出す登録の QR: `https://alc.ippoan.org/phone-tenko-register?c=<1 回限りのコード>` */
object PhoneTenkoQr {
    private const val HOST = "alc.ippoan.org"
    private const val PATH = "/phone-tenko-register"

    /** 32 バイトの乱数の base64url */
    private val QUERY = Regex("^c=([A-Za-z0-9_-]{43})$")

    /** 登録の QR ならコード。違えば null。 */
    fun parseCode(text: String?): String? {
        val uri = try {
            URI(text ?: return null)
        } catch (e: URISyntaxException) {
            return null
        }
        if (uri.scheme != "https" || uri.rawAuthority != HOST || uri.rawPath != PATH) return null
        return QUERY.find(uri.rawQuery.orEmpty())?.groupValues?.get(1)
    }
}
