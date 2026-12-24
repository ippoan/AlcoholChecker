package org.ippoan.phonetenko

/** 「携帯で点呼」の電波と署名の形 (ippoan/alc-app#1237)。点呼端末・サーバーと同じ並びにする。 */
internal object PhoneTenkoProtocol {
    const val VALUE_LENGTH = 8
    const val NONCE_LENGTH = 4
    private const val MAC_LENGTH = 12

    /** 点呼端末の呼びの先頭。後ろに 1 分ごとの値 [VALUE_LENGTH] バイトが続く。 */
    val CALL_MAGIC = "ALCT".toByteArray(Charsets.US_ASCII)
    private val ANSWER_MAGIC = "ALCR".toByteArray(Charsets.US_ASCII)

    private val ANSWER_PURPOSE = "alc-phone-tenko-v1".toByteArray(Charsets.US_ASCII)
    private const val UNREGISTER_PURPOSE = "alc-phone-unregister-v1"
    private const val SUPPORT_PURPOSE = "alc-phone-support-v1"
    private const val STATUS_PURPOSE = "alc-phone-status-v1"

    /** 呼びに載っている値。形が違えば null。 */
    fun parseCall(data: ByteArray?): ByteArray? {
        val length = CALL_MAGIC.size + VALUE_LENGTH
        if (data?.size != length || !data.copyOf(CALL_MAGIC.size).contentEquals(CALL_MAGIC)) return null
        return data.copyOfRange(CALL_MAGIC.size, length)
    }

    /** bit7 = 画面オン、bit0-6 = 電池 % */
    fun status(screenOn: Boolean, batteryPercent: Int): Byte =
        ((if (screenOn) 0x80 else 0) or batteryPercent.coerceIn(0, 100)).toByte()

    /** "ALCR" 4 + 状態 1 + 乱数 4 + 署名の先頭 12。[hmac] は携帯の鍵の HMAC-SHA256。 */
    fun answer(value: ByteArray, status: Byte, nonce: ByteArray, hmac: (ByteArray) -> ByteArray): ByteArray =
        ANSWER_MAGIC + status + nonce + answerMac(value, status, nonce, hmac)

    /** 答えの署名の先頭 12 バイト。電波と NFC ([PhoneTenkoApdu]) で同じ形。 */
    fun answerMac(value: ByteArray, status: Byte, nonce: ByteArray, hmac: (ByteArray) -> ByteArray): ByteArray =
        hmac(ANSWER_PURPOSE + value + status + nonce).copyOf(MAC_LENGTH)

    /** 本人の削除の署名 (全 32 バイト)。 */
    fun unregisterMac(tenantId: String, phoneId: String, hmac: (ByteArray) -> ByteArray): ByteArray =
        hmac((UNREGISTER_PURPOSE + tenantId + phoneId).toByteArray(Charsets.US_ASCII))

    /** サポートを受けるときの署名 (全 32 バイト)。[at] は unix 秒。 */
    fun supportMac(tenantId: String, phoneId: String, at: Long, hmac: (ByteArray) -> ByteArray): ByteArray =
        hmac((SUPPORT_PURPOSE + tenantId + phoneId + at).toByteArray(Charsets.US_ASCII))

    /** アプリの状態を知らせるときの署名 ([at] は unix 秒)。 */
    fun statusMac(tenantId: String, phoneId: String, at: Long, hmac: (ByteArray) -> ByteArray): ByteArray =
        hmac((STATUS_PURPOSE + tenantId + phoneId + at).toByteArray(Charsets.US_ASCII))
}
