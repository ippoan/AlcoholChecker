package org.ippoan.phonetenko

import org.json.JSONArray
import org.json.JSONObject

/**
 * 登録した会社のサーバーの行き先。会社のサーバーの住所 ([issuer]) は Chrome から届く登録の申し出にあり、残りはその
 * サーバーの案内 ([WELL_KNOWN]) から読む (docs/protocol-v1.md の 3 章)。
 */
data class PhoneTenkoSite(
    val issuer: String,
    internal val claim: String,
    internal val unregister: String,
    /** 連絡先の口。無ければ、連絡先と着信の名前を使わない会社 */
    val contacts: String?,
    /** サポートの口。無ければ、サポートを受けられない会社 */
    val support: Support?,
    /** アプリの状態を知らせる口。無ければ知らせない */
    internal val status: String? = null
) {
    data class Support(val token: String, val signaling: String)

    /** 案内と同じ形。[parse] で読み戻せる */
    internal fun toJson(): JSONObject = JSONObject()
        .put("versions", JSONArray().put(VERSION))
        .put("issuer", issuer)
        .put("endpoints", JSONObject()
            .put("claim", claim)
            .put("unregister", unregister)
            .putOpt("contacts", contacts)
            .putOpt("status", status)
            .putOpt("support_token", support?.token)
            .putOpt("signaling", support?.signaling))

    companion object {
        const val WELL_KNOWN = "/.well-known/employee-phone.json"
        private const val VERSION = 1

        /** 案内を読むようになる前の登録と、登録の無い携帯がサポートの承認を受けるときの行き先 */
        val DEFAULT = PhoneTenkoSite(
            issuer = "https://alc.ippoan.org",
            claim = "https://alc.ippoan.org/api/employee-phones/claim",
            unregister = "https://alc.ippoan.org/api/employee-phones/unregister",
            contacts = "https://auth.ippoan.org/device/phone-contacts",
            support = Support("https://auth.ippoan.org/device/phone-support-token", "wss://alc-signaling.ippoan.org")
        )

        private const val HOST = "[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?"
        private val ISSUER = Regex("^https://$HOST$")
        private val HTTPS = Regex("^https://$HOST/[A-Za-z0-9._~/-]*$")
        private val WSS = Regex("^wss://$HOST$")

        /** `https://` + ホスト名 (+ ポート) だけか。末尾の `/`・パス・利用者名は受けない */
        internal fun isIssuer(text: String): Boolean = ISSUER.matches(text)

        /** [issuer] の案内。形が違う・話せる版が無い・別の住所を名乗っているときは例外 */
        internal fun parse(issuer: String, json: JSONObject): PhoneTenkoSite {
            val versions = json.getJSONArray("versions")
            require((0 until versions.length()).any { versions.optInt(it) == VERSION }) { "版" }
            require(isIssuer(issuer) && json.getString("issuer") == issuer) { "issuer" }
            val endpoints = json.getJSONObject("endpoints")
            fun optional(name: String, form: Regex): String? =
                if (endpoints.isNull(name)) null
                else endpoints.getString(name).also { require(form.matches(it)) { name } }
            fun required(name: String): String = requireNotNull(optional(name, HTTPS)) { name }
            val token = optional("support_token", HTTPS)
            val signaling = optional("signaling", WSS)
            return PhoneTenkoSite(
                issuer, required("claim"), required("unregister"), optional("contacts", HTTPS),
                if (token != null && signaling != null) Support(token, signaling) else null,
                optional("status", HTTPS)
            )
        }
    }
}
